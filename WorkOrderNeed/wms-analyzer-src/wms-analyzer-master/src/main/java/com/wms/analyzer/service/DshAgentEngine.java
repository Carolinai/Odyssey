package com.wms.analyzer.service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wms.analyzer.ai.AiMessage;
import com.wms.analyzer.ai.AiToolDef;
import com.wms.analyzer.ai.ToolCallMarkup;
import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AiModelConfig;
import com.wms.analyzer.domain.ThinkingLevel;
import com.wms.analyzer.dsh.DshAcpClient;
import com.wms.analyzer.dsh.DshAskContext;
import com.wms.analyzer.dsh.DshAskRegistry;
import com.wms.analyzer.dsh.DshException;
import com.wms.analyzer.dsh.DshProviderOverlay;
import com.wms.analyzer.util.AskId;
import com.wms.analyzer.web.SseSession;

/**
 * 用 DeepSeek Harness 内核跑一次提问。
 *
 * <p>这是迁移的落点：原先 {@code AnalysisService.agentLoop} 里那 400 多行"自己写 agent"的代码
 * （多轮循环、上下文瘦身、轮次与预算、工具注册表、流式切片）全部删掉了，换成了这里
 * "驱动一个 agent"的几十行。多轮工具循环、上下文压缩、
 * 工具注册表都由内核负责，我们只做三件事：把问题递进去、把 8 个只读工具经 MCP 递回去、
 * 把内核推来的更新翻译成浏览器认得的那 7 种 SSE 事件。
 *
 * <p><b>与原来自研循环的语义差异（都是刻意的，见 docs/adr/0006-dsh-agent-kernel.md）：</b>
 * <ul>
 *   <li><b>没有真实的对话轮次结构。</b>一次提问开一个内核会话，历史被压平成一段提示词
 *       （内核会话之间不共享上下文）。用户看到的行为不变，但内核那边看不到真正的多轮消息。</li>
 *   <li><b>看不到上游逐 token 增量。</b>ACP 只交付"已提交"的助手消息内容块，所以打字机效果是按块
 *       重新切片模拟的，粒度比上游的逐 token 增量粗。</li>
 *   <li><b>token 计数与模型耗时拿不到。</b>ACP 只给 {@code usage_update} 的 used/size，
 *       没有 prompt/completion token，也没有缓存命中数。{@code modelMs} 用
 *       "总耗时 - 工具耗时"折算，不是实测值。</li>
 *   <li><b>轮次与预算由工具层执行。</b>内核没有内置轮次预算，所以"到点就不给工具"这件事落在
 *       {@link DshAskContext#admission()} 上，而不是循环条件上。</li>
 * </ul>
 */
@Service
public class DshAgentEngine {

    private static final Logger log = LoggerFactory.getLogger(DshAgentEngine.class);

    /** 把一段完整回答切成多大的片再往浏览器发：只是让事件大小可控，不做人为延时。 */
    private static final int CHUNK_CHARS = 120;
    /** 看门线程的轮询间隔：用户停止、连接断开、时长到点都靠它第一时间发现。 */
    private static final long WATCH_INTERVAL_MS = 400L;
    /** 失败/中止时往日志里带几条工具轨迹（每条还会截断，见 {@link #tail}）。 */
    private static final int TAIL_TOOLS = 6;
    /** 工具轨迹在日志里的单条长度上限：describe 里带参数，太长的行没人读。 */
    private static final int TAIL_ITEM_MAX = 140;
    /** MCP 服务器在 ACP 会话里的名字（内核侧工具名会带这个前缀）。 */
    private static final String MCP_SERVER_NAME = "wms";

    /**
     * 内核原生的反问工具（决策见 docs/adr/0007-ask-user-over-acp.md）。
     *
     * <p>它不在 {@link ToolService} 的工具表里（那条表是 8 个经 MCP 回授的只读工具），
     * 所以放行判断要单独认一下这个名字。能力面为零：只能"问人"，答方是内核侧的 wms-ask-bridge。
     */
    private static final String ASK_USER_TOOL = "ask_user_question";

    private final AppProperties props;
    private final DshAcpClient acpClient;
    private final DshAskRegistry registry;
    private final DshProviderOverlay providerOverlay;
    private final ToolService toolService;
    private final ExtractionWatch extractionWatch;

    public DshAgentEngine(AppProperties props,
                          DshAcpClient acpClient,
                          DshAskRegistry registry,
                          DshProviderOverlay providerOverlay,
                          ToolService toolService,
                          ExtractionWatch extractionWatch) {
        this.props = props;
        this.acpClient = acpClient;
        this.registry = registry;
        this.providerOverlay = providerOverlay;
        this.toolService = toolService;
        this.extractionWatch = extractionWatch;
    }

    /**
     * 连通性探测：真的走一次内核，让它用这份配置说一句话。
     *
     * <p>「模型配置」页上的"测试连接"就是它。之所以不自己发一次 HTTP 就完事：能被平台发出去、
     * 不等于内核能用同一个地址与模型名发出去 —— 真正需要验证的是**内核认不认这份配置**。
     *
     * <p>刻意不走 {@link #run}：那条路要解析提问、准备代码、登记审计与提额计数，
     * 测一次连接不该有那些副作用。这里挂一个空的工具表，问一句话，只收正文。
     */
    public String probe(AiModelConfig model, ThinkingLevel level) {
        long started = System.currentTimeMillis();
        // 「模型配置」页上的"测试连接"是排障时最先被点的地方，所以这里一定要留痕：
        // 用的是哪份配置、走了多久、失败原因是什么（不回显密钥）
        log.info("测试模型连通性：配置 {}（{}）、思考级别 {}",
                model.getName(), model.getModelName(), level.getLabel());
        try {
            String reply = probeOnce(model, level);
            log.info("测试模型连通性成功：配置 {}、耗时 {} ms、内核回话 {} 字",
                    model.getName(), System.currentTimeMillis() - started, reply.length());
            return reply;
        } catch (RuntimeException e) {
            log.warn("测试模型连通性失败：配置 {}、耗时 {} ms、原因 {}",
                    model.getName(), System.currentTimeMillis() - started, e.getMessage());
            throw e;
        }
    }

    private String probeOnce(AiModelConfig model, ThinkingLevel level) {
        DshProviderOverlay.Prepared providers = providerOverlay.prepare();
        acpClient.ensureStarted(new DshAcpClient.LaunchSpec(
                providers.getPatchFile(), providers.getEnv(), providers.getFingerprint()));
        // 工作目录用补丁自己所在的目录：prepare() 保证它存在，且内核在该目录下没有可用的文件工具
        String cwd = providers.getPatchFile().getParent().toString();

        final StringBuilder seen = new StringBuilder();
        DshAcpClient.SessionListener collector = new DshAcpClient.SessionListener() {
            @Override
            public void onSessionUpdate(JsonNode update) {
                if ("agent_message_chunk".equals(text(update, "sessionUpdate"))) {
                    String chunk = text(update.get("content"), "text");
                    if (chunk != null) {
                        seen.append(chunk);
                    }
                }
            }

            @Override
            public String choosePermissionOption(JsonNode params) {
                // 探测会话不挂任何工具，正常不会有人来问；真来了就拒绝
                return null;
            }
        };

        String sessionId = null;
        try {
            DshAcpClient.Session session = acpClient.newSession(cwd, new ArrayList<ObjectNode>(), collector);
            sessionId = session.getSessionId();
            applyModelSelection(session, model, level);
            acpClient.prompt(sessionId, "回复两个字：可用", probeTimeoutMs());
            acpClient.flushNotifications();
        } finally {
            if (sessionId != null) {
                acpClient.closeSession(sessionId);
            }
        }
        String reply = seen.toString().trim();
        return reply.isEmpty() ? "(内核已响应，但内容为空)" : reply;
    }

    private long probeTimeoutMs() {
        return Math.max(10, props.getDsh().getStartupTimeoutSeconds()) * 1000L;
    }

    /** 跑一次提问。包内可见：入参 {@link AskRunContext} 也是包内类型，只有本包会调它。 */
    AgentResult run(AskRunContext ctx) {
        AgentResult result = new AgentResult();
        SseSession sse = ctx.getSse();
        long started = System.currentTimeMillis();
        long deadline = started + ctx.getBudgetMs();

        String token = UUID.randomUUID().toString().replace("-", "");
        DshAskContext ask = new DshAskContext(token, ctx.getTools(), toolService, sse,
                extractionWatch, ctx.getUserId(), ctx.getBudgetMs(),
                // 反问之后最多等用户这么久：卡死兜底（budgetMs）只管"还给不给工具"，
                // 反问期间没有工具在跑，没人回答就会一直挂着等（见 app.ai.answer-wait-seconds）
                props.getAi().getAnswerWaitSeconds() * 1000L,
                ctx.getDriftCheck());
        // 必须在 session/new 之前注册：内核在创建会话时就会连上 MCP 端点取工具表
        registry.register(ask);

        Rendering rendering = new Rendering(sse, ctx.getLimiter(), ask);
        String sessionId = null;
        Watcher watcher = null;
        try {
            String cwd = resolveCwd(ctx.getTools());
            List<ObjectNode> servers = new ArrayList<ObjectNode>();
            servers.add(DshAcpClient.httpMcpServer(MCP_SERVER_NAME, mcpUrlFor(token), null));

            // 把「模型配置」页里的东西变成内核的 provider 定义，并确保内核是按这份配置起着。
            // 密钥在这一步经环境变量交给内核（补丁里只有变量名）；配置指纹变了会在内核空闲时换进程。
            sse.status("正在准备模型配置…");
            DshProviderOverlay.Prepared providers = providerOverlay.prepare();
            acpClient.ensureStarted(new DshAcpClient.LaunchSpec(
                    providers.getPatchFile(), providers.getEnv(), providers.getFingerprint()));

            sse.status("正在连接分析内核…");
            DshAcpClient.Session session = acpClient.newSession(cwd, servers, rendering);
            sessionId = session.getSessionId();
            // 内核反问时只会报会话号，所以"会话号 → 这次提问"必须先绑上（问不问是模型的自由，
            // 我们不能等它问了才去建这张表）。解绑在下面的 finally 里，与关会话同一处。
            registry.bindSession(sessionId, ask);
            applyModelSelection(session, ctx.getModel(), ctx.getLevel());
            // 内核会话 id 与工作目录是排查时唯一能把"平台这次提问"和"内核那边的日志"对上的东西
            log.info("内核会话已建立：{}、工作目录 {}、模型 {}、思考级别 {}、只读工具 {} 个",
                    sessionId, cwd, ctx.getModel().getName(), ctx.getLevel().getLabel(),
                    toolService.definitions().size());

            watcher = startWatcher(sse, sessionId, ask, deadline, started);
            sse.status("分析内核已就绪，开始检索代码…");

            long timeoutMs = ctx.getBudgetMs() + Math.max(5, props.getDsh().getTurnGraceSeconds()) * 1000L;
            String stopReason;
            try {
                stopReason = acpClient.prompt(sessionId, flatten(ctx.getMessages()), timeoutMs);
            } catch (DshException e) {
                // 看门线程已经请求过取消时，内核把这一轮报成失败是预期内的，不算错误
                if (watcher.wasCancelled()) {
                    log.info("内核轮次因取消而结束：{}", e.getMessage());
                    stopReason = "cancelled";
                } else {
                    throw e;
                }
            }
            // 一轮结束的现场：内核报的停止原因、我们这边折算的轮次/工具次数、耗时拆成两段、
            // 以及三个收口信号有没有被触发。这一行 + AnalysisService 的"一次提问结束"
            // 基本就能回答"这次提问到底怎么了"，不用再去翻别的东西
            log.info("内核轮次结束：stopReason={}、轮次 {}、工具调用 {} 次、耗时 {} ms（其中工具 {} ms）"
                            + "、连接断开={}、用户停止={}、兜底到点={}",
                    stopReason, ask.getRounds(), ask.getTrace().size(),
                    System.currentTimeMillis() - started, ask.getToolMs(),
                    watcher.pageClosed(), watcher.stopped(), watcher.deadlineHit());
            acpClient.flushNotifications();
            rendering.flushLimiter();

            if (watcher.pageClosed()) {
                // 页面断了、宽限期也过了（宽限期内答案会照常跑完落库）：这一轮不再往下跑，按异常收尾。
                // 收尾时 AnalysisService 会把"没有结论 + 原因"落进会话，用户回来还看得到发生了什么
                throw new IllegalStateException("页面连接已关闭，分析中止");
            }
            if (watcher.stopped()) {
                ask.markStopped();
            }
            if (watcher.deadlineHit()) {
                ask.markTimeUp();
            }
        } catch (RuntimeException e) {
            // 失败/中止的那一轮也要留下"查到哪一步了"：审计里失败记录的工具次数与轨迹是空的
            // （那两个字段只在成功路径上赋值），所以现场只能记在这里。
            // 连接状态一并带出 SseSession 记下的真实原因 —— "页面连接已关闭"这句话
            // 既可能是浏览器真的走了，也可能是服务端自己收的流，只有这个原因能分清
            log.warn("本轮分析异常结束：{}（连接状态：{}）；已运行 {} ms、轮次 {}、工具调用 {} 次、最近工具：{}",
                    e.getMessage(),
                    sse.isClosed()
                            ? "已关闭 —— " + (sse.getCloseReason() == null ? "原因未记录" : sse.getCloseReason())
                            : "仍打开",
                    System.currentTimeMillis() - started, ask.getRounds(), ask.getTrace().size(),
                    tail(ask.getTrace()));
            throw e;
        } finally {
            if (watcher != null) {
                watcher.stop();
            }
            registry.unregister(token);
            if (sessionId != null) {
                registry.unbindSession(sessionId, ask);
                acpClient.closeSession(sessionId);
            }
            result.rounds = ask.getRounds();
            result.toolMs = ask.getToolMs();
            result.stopped = ask.isStopped();
            result.abortedReason = ask.getAbortedReason();
            // "被预算暂停"和"用户中止"是两回事：前者用户还能点「继续查」接着跑，后者是人的意思
            result.paused = ask.isTimeUp();
            result.pausedReason = ask.getPausedReason();
            result.trace.addAll(ask.getTrace());
            result.elapsedMs = System.currentTimeMillis() - started;
            // 模型耗时只能折算：ACP 不告诉我们哪段是模型、哪段是工具
            result.modelMs = Math.max(0L, result.elapsedMs - result.toolMs);
        }

        String raw = ToolCallMarkup.strip(rendering.rawContent());
        result.content = raw == null ? "" : raw;
        result.reasoning = rendering.rawReasoning();
        // 兜底文案是"没拿到结论"的说明，不是回答：有没有形成结论只认这一位，
        // 别拿下面补完的 content 去判断（它一定会非空）。
        result.emptyOutput = result.content.trim().isEmpty();
        // 被预算暂停时补的那句话，在两种收尾下都要出现（有正文 / 一个字都没收回来）：
        // 否则"这次没有拿到结论性内容"会把真正的原因（到点了，而且还能点「继续查」）盖掉。
        String pauseNote = ask.consumeBudgetNoticeSlot() ? pauseNotice(ask, ctx) : null;
        String suffix = pauseNote == null ? "" : "\n\n> " + pauseNote;
        if (result.emptyOutput) {
            result.content = fallbackAnswer(result) + suffix;
        } else {
            result.content = result.content + suffix;
        }
        if (!suffix.isEmpty()) {
            sse.content(suffix);
        }
        return result;
    }

    // ------------------------------------------------------------------ 提示词

    /**
     * 把消息列表压平成一段提示词。
     *
     * <p>ACP 的 {@code session/prompt} 只有"用户内容块"，没有系统消息这个角色，而我们的会话是
     * 一次提问一个（内核会话之间不共享上下文）。所以：系统提示词打头，历史当"之前聊过的内容"，
     * 最后是本次提问。{@link PromptFactory} 拼出来的东西一个字都不改，只是换了承载方式。
     */
    private String flatten(List<AiMessage> messages) {
        String system = null;
        List<AiMessage> rest = new ArrayList<AiMessage>();
        for (AiMessage m : messages) {
            if (AiMessage.ROLE_SYSTEM.equals(m.getRole())) {
                system = m.getContent();
            } else {
                rest.add(m);
            }
        }
        String question = rest.isEmpty() ? "" : rest.remove(rest.size() - 1).getContent();

        StringBuilder sb = new StringBuilder();
        if (system != null && !system.trim().isEmpty()) {
            sb.append(system).append("\n\n");
        }
        if (!rest.isEmpty()) {
            sb.append("## 这次对话之前已经聊过的内容（供你理解上下文，不要重复回答）\n\n");
            for (AiMessage m : rest) {
                sb.append(AiMessage.ROLE_USER.equals(m.getRole()) ? "【用户】" : "【你】").append('\n');
                sb.append(m.getContent() == null ? "" : m.getContent()).append("\n\n");
            }
        }
        sb.append(question == null ? "" : question);
        return sb.toString();
    }

    // ------------------------------------------------------------------ 会话配置

    /**
     * 把这次提问选中的模型路由与思考级别下发给会话。
     *
     * <p>模型路由**不用在内核目录里找**：那层目录就是平台自己按「模型配置」页生成的
     * （见 {@link DshProviderOverlay}），所以直接下发即可；协议不被内核支持会在生成时就明确报错。
     * {@code reasoning_effort} 是平铺的选项，值就是各档位 id，按"偏好顺序取第一个存在的"来匹配。
     *
     * <p><b>两次下发的顺序不能换，而且换完模型必须刷新选项表</b>：档位表是跟着当前模型走的
     * （内核默认模型公布 {@code off/low/high/max}，平台自己的路由公布 {@code low/medium/high} + 提供方默认）。
     * 曾经因为丢掉 {@code set_config_option} 的返回值、拿旧表挑档位，把 {@code off} 发给了一条不认它的路由，
     * 内核以 {@code unknown reasoning effort} 拒掉，整轮提问直接失败。
     */
    private void applyModelSelection(DshAcpClient.Session session, AiModelConfig model, ThinkingLevel level) {
        String routeValue = providerOverlay.routeValueFor(model);
        if (routeValue != null) {
            session.refreshOptions(acpClient.setConfigOption(session.getSessionId(), "model", routeValue));
        }
        String effort = reasoningValueFor(session.option("reasoning_effort"), level);
        if (effort != null) {
            acpClient.setConfigOption(session.getSessionId(), "reasoning_effort", effort);
        }
    }

    /**
     * 思考级别 → 内核认的推理强度。
     *
     * <p>各提供方的档位名字不一样（低/中/高、minimal、xhigh…），所以按"偏好顺序取第一个存在的"
     * 来匹配，而不是假定只有 low/medium/high。{@code AUTO} 是"交给服务端默认"，返回 null 表示不下发。
     */
    private String reasoningValueFor(JsonNode effortOption, ThinkingLevel level) {
        if (effortOption == null || ThinkingLevel.AUTO == level) {
            return null;
        }
        Set<String> available = new LinkedHashSet<String>();
        JsonNode options = effortOption.get("options");
        if (options != null && options.isArray()) {
            for (JsonNode o : options) {
                String v = text(o, "value");
                if (v != null && !v.isEmpty()) {
                    available.add(v);
                }
            }
        }
        if (available.isEmpty()) {
            return null;
        }
        String[] preference;
        switch (level) {
            case OFF:
                preference = new String[] { "none", "minimal", "off", "low", "medium" };
                break;
            case LOW:
                preference = new String[] { "low", "minimal", "medium" };
                break;
            case HIGH:
                preference = new String[] { "high", "xhigh", "max", "medium" };
                break;
            default:
                preference = new String[] { "medium", "low", "high" };
                break;
        }
        for (String want : preference) {
            if (available.contains(want)) {
                return want;
            }
        }
        // 一个都对不上：用内核给的当前值（它就出自这张表，所以一定合法），拿不到就不下发
        String current = text(effortOption, "currentValue");
        return current == null || current.isEmpty() ? null : current;
    }

    // ------------------------------------------------------------------ 看门

    /** 盯住"用户停止 / 页面断开（过了宽限期）/ 时长到点"，一有情况就请求内核取消这一轮。 */
    private Watcher startWatcher(final SseSession sse, final String sessionId,
                                 final DshAskContext ask, final long deadline, final long startedAt) {
        Watcher w = new Watcher(sse, sessionId, ask, deadline, startedAt);
        w.start();
        return w;
    }

    private final class Watcher {
        private final SseSession sse;
        private final String sessionId;
        private final DshAskContext ask;
        private final long deadline;
        private final long startedAt;
        private volatile boolean running = true;
        private volatile boolean cancelRequested;
        private volatile boolean stoppedSeen;
        private volatile boolean closedSeen;
        private volatile boolean deadlineSeen;

        Watcher(SseSession sse, String sessionId, DshAskContext ask, long deadline, long startedAt) {
            this.sse = sse;
            this.sessionId = sessionId;
            this.ask = ask;
            this.deadline = deadline;
            this.startedAt = startedAt;
        }

        void start() {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    // 看门线程不是分析线程：MDC 不会跟过来，这里补绑一次，否则它打的三条日志
                    // （谁取消了这一轮）会没有 askId，混在别人的提问里没法认
                    AskId.bind(sse.getAskId());
                    try {
                        loop();
                    } finally {
                        AskId.clear();
                    }
                }
            }, "dsh-watch");
            t.setDaemon(true);
            t.start();
        }

        private void loop() {
            while (running) {
                try {
                    if (sse.shouldAbortBecauseClosed()) {
                        closedSeen = true;
                        // 断线之后还有一段宽限期（app.ai.disconnect-grace-seconds）：宽限期内这里不会进来，
                        // 免得刚断就把这一轮掐掉 —— 让它把答案跑完、落进会话，用户刷新还看得到
                        cancel("页面连接已关闭且宽限期已过（"
                                + (sse.getCloseReason() == null ? "原因未记录" : sse.getCloseReason()) + "）");
                        return;
                    }
                    if (sse.isStopRequested()) {
                        stoppedSeen = true;
                        cancel("用户点了停止");
                        return;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        deadlineSeen = true;
                        ask.markTimeUp();
                        cancel("卡死兜底到点");
                        return;
                    }
                    Thread.sleep(WATCH_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    log.debug("看门线程异常（已忽略）：{}", e.toString());
                    return;
                }
            }
        }

        /**
         * 请求内核取消这一轮。
         *
         * <p>三种情况（连接断开 / 用户停止 / 兜底到点）都会走到这里，但它们对用户的意义完全不同：
         * 断开是这次回答根本没人要了，停止是用户要求收口，到点是兜底掐断。所以取消时先把
         * "为什么取消"记一行 —— 收尾那句"分析中止"本身看不出是哪一种。
         */
        private void cancel(String why) {
            if (cancelRequested) {
                return;
            }
            cancelRequested = true;
            log.info("看门线程请求取消这一轮：{}（已运行 {} ms、轮次 {}、工具调用 {} 次）",
                    why, System.currentTimeMillis() - startedAt, ask.getRounds(), ask.getTrace().size());
            acpClient.cancel(sessionId);
        }

        void stop() {
            running = false;
        }

        boolean wasCancelled() {
            return cancelRequested;
        }

        boolean stopped() {
            return stoppedSeen;
        }

        boolean pageClosed() {
            return closedSeen;
        }

        boolean deadlineHit() {
            return deadlineSeen;
        }
    }

    // ------------------------------------------------------------------ 会话监听

    /**
     * 把内核推来的 {@code session/update} 翻译成 SSE。
     *
     * <p>关键的一条纪律：<b>工具事件的唯一来源是 MCP 端点</b>（{@link DshAskContext#execute}）。
     * 内核也会推 {@code tool_call} / {@code tool_call_update}，但那里带的是工具结果原文 ——
     * 既不能进浏览器（DevTools 会漏），也没必要（我们在 MCP 端点已经发过带真实耗时的摘要了）。
     * 所以这里对它们只字不提。
     */
    private final class Rendering implements DshAcpClient.SessionListener {

        private final SseSession sse;
        private final AnswerCodeLimiter limiter;
        private final DshAskContext ask;
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final Set<String> toolNames = new LinkedHashSet<String>();

        private String lastMessageId;
        private String lastCountedKind;

        Rendering(SseSession sse, AnswerCodeLimiter limiter, DshAskContext ask) {
            this.sse = sse;
            this.limiter = limiter;
            this.ask = ask;
            for (AiToolDef def : toolService.definitions()) {
                toolNames.add(def.getName());
            }
        }

        String rawContent() {
            return content.toString();
        }

        String rawReasoning() {
            return reasoning.toString();
        }

        /** 把限制器里压着的尾巴放出来（不这么做，结尾那截被压住的代码就丢了）。 */
        void flushLimiter() {
            String tail = limiter.finish();
            if (tail != null && !tail.isEmpty()) {
                sse.content(tail);
            }
        }

        @Override
        public void onSessionUpdate(JsonNode update) {
            // 内核通知是在 dsh-read 线程上分发过来的：那条线程不继承 MDC，所以这里补绑一次，
            // 让内核侧的告警（上下文用量、越权放行…）落到同一次提问的 askId 上
            AskId.bind(sse.getAskId());
            try {
                handleUpdate(update);
            } finally {
                AskId.clear();
            }
        }

        private void handleUpdate(JsonNode update) {
            String kind = text(update, "sessionUpdate");
            if (kind == null) {
                return;
            }
            if ("agent_message_chunk".equals(kind)) {
                noteRound("agent_message_chunk", text(update, "messageId"));
                append(content, text(update.get("content"), "text"), false);
            } else if ("agent_thought_chunk".equals(kind)) {
                append(reasoning, text(update.get("content"), "text"), true);
            } else if ("tool_call".equals(kind)) {
                noteRound("tool_call", null);
            } else if ("usage_update".equals(kind)) {
                // 只记日志：ACP 给的是"上下文用了多少"，不是 prompt/completion token，
                // 拿它冒充审计里的 token 数会是假数据
                log.debug("内核上下文用量：used={} size={}", text(update, "used"), text(update, "size"));
            }
            // tool_call_update / config_option_update 刻意不处理，见类注释
        }

        /**
         * 折算"轮次"。
         *
         * <p>内核不告诉我们它花了几轮，ACP 也没有"轮"这个概念，所以只能从事件形状推：
         * <b>连续的一串 {@code tool_call} 算一轮</b>（那是同一条助手消息里请求的工具），
         * <b>一条助手消息（按 messageId 区分）也算一轮</b>。刻意不数 {@code agent_thought_chunk} ——
         * 思考和正式回答属于同一条消息，数两遍会让轮数预算缩水一半。
         *
         * <p>这是个近似值，只用来当"检索预算"的阈值，不参与审计口径（审计只关心工具调用次数）。
         */
        private void noteRound(String kind, String messageId) {
            boolean newRound;
            if ("tool_call".equals(kind)) {
                newRound = !"tool_call".equals(lastCountedKind);
            } else {
                newRound = !kind.equals(lastCountedKind)
                        || (messageId != null && !messageId.equals(lastMessageId));
            }
            if (messageId != null) {
                lastMessageId = messageId;
            }
            lastCountedKind = kind;
            if (newRound) {
                ask.countRound();
            }
        }

        /** 累加原文，并按片放宽给限制器 → SSE。限制器可能把跨片的内容先扣住，返回多少发多少。 */
        private void append(StringBuilder sink, String chunk, boolean isReasoning) {
            if (chunk == null || chunk.isEmpty()) {
                return;
            }
            sink.append(chunk);
            for (int i = 0; i < chunk.length(); i += CHUNK_CHARS) {
                String slice = chunk.substring(i, Math.min(chunk.length(), i + CHUNK_CHARS));
                String allowed = limiter.accept(slice);
                if (allowed == null || allowed.isEmpty()) {
                    continue;
                }
                if (isReasoning) {
                    sse.reasoning(allowed);
                } else {
                    sse.content(allowed);
                }
            }
        }

        /**
         * 内核在问"这次工具调用要不要放行"。
         *
         * <p>回答是确定性的：<b>只允许经 MCP 回授的那 8 个只读工具与内核原生的 {@code ask_user_question}
         * （只能问人，见 ADR 0007），其余一律拒绝</b>。
         * 只读覆盖层已经把别的工具都关了，所以正常情况下这里根本不会被问到；
         * 留着这条是为了"万一覆盖层失效"时还有一道拒绝，而不是默默放行。
         */
        @Override
        public String choosePermissionOption(JsonNode params) {
            // 同上：这条回调也在 dsh-read 线程上，日志要带上这次提问的 askId
            AskId.bind(sse.getAskId());
            try {
                return pickPermission(params);
            } finally {
                AskId.clear();
            }
        }

        private String pickPermission(JsonNode params) {
            JsonNode toolCall = params == null ? null : params.get("toolCall");
            String title = toolCall == null ? null : text(toolCall, "title");
            String rawName = toolCall == null ? null : text(toolCall, "name");
            boolean ours = isOurTool(title) || isOurTool(rawName);
            JsonNode options = params == null ? null : params.get("options");
            String allow = null;
            String reject = null;
            if (options != null && options.isArray()) {
                for (JsonNode o : options) {
                    String kind = text(o, "kind");
                    String optionId = text(o, "optionId");
                    if (kind == null || optionId == null) {
                        continue;
                    }
                    if (kind.startsWith("allow")) {
                        if (allow == null || "allow_once".equals(kind)) {
                            allow = optionId;
                        }
                    } else if (kind.startsWith("reject")) {
                        if (reject == null || "reject_once".equals(kind)) {
                            reject = optionId;
                        }
                    }
                }
            }
            if (ours && allow != null) {
                return allow;
            }
            if (!ours) {
                // 正常不该发生（只读覆盖层已经把别的工具关了）：记全名字，便于对着内核的工具表查
                log.warn("内核请求放行一个不属于只读工具集的调用（title={}、name={}），已拒绝", title, rawName);
            }
            return reject;
        }

        private boolean isOurTool(String name) {
            if (name == null || name.isEmpty()) {
                return false;
            }
            // 内核原生的反问工具：不属于工具表，但归我们（答方在 wms-ask-bridge）
            if (ASK_USER_TOOL.equals(name)) {
                return true;
            }
            if (toolNames.contains(name)) {
                return true;
            }
            String prefix = "mcp__" + MCP_SERVER_NAME + "__";
            if (name.startsWith(prefix) && toolNames.contains(name.substring(prefix.length()))) {
                return true;
            }
            int cut = name.lastIndexOf("__");
            return cut > 0 && toolNames.contains(name.substring(cut + 2));
        }
    }

    // ------------------------------------------------------------------ 位置与地址

    /**
     * 会话的工作目录：本次提问涉及的各个工作副本的最近公共祖先。
     *
     * <p>一次提问可能绑了多个仓库（多项目视图），而 ACP 的 {@code session/new} 只收一个 cwd。
     * 取公共祖先而不是某一个仓库的根，是因为我们的工具并不走内核的文件沙箱（工具经 MCP 回到 Java，
     * 项目边界由 ToolService 管），cwd 只是给内核一个合法的落脚点。
     */
    private String resolveCwd(ToolContext tools) {
        List<ToolContext.ProjectView> views = tools.all();
        if (views.isEmpty()) {
            throw new DshException("这次提问没有任何可分析的工作副本，内核起不了");
        }
        Path common = views.get(0).getRoot();
        for (ToolContext.ProjectView v : views) {
            common = commonAncestor(common, v.getRoot());
        }
        if (common == null) {
            throw new DshException("算不出这次提问的工作目录");
        }
        return common.toAbsolutePath().toString();
    }

    private Path commonAncestor(Path a, Path b) {
        if (a == null || b == null) {
            return null;
        }
        Path x = a.toAbsolutePath().normalize();
        Path y = b.toAbsolutePath().normalize();
        while (x != null && !y.startsWith(x)) {
            x = x.getParent();
        }
        return x;
    }

    /**
     * 内核回调本服务的 MCP 地址。
     *
     * <p>基地址那一份推导搬到了 {@link DshAcpClient#localBaseUrl()} —— 反问端点（{@code /kernel/ask}）
     * 用的是同一个基地址，两处各算一遍就会在"端口/上下文路径配错"时给出两种表现。
     */
    private String mcpUrlFor(String token) {
        return acpClient.localBaseUrl() + "/mcp/ask/" + token;
    }

    // ------------------------------------------------------------------ 收尾文案

    private String fallbackAnswer(AgentResult result) {
        if (result.abortedReason != null) {
            return "本次分析已中止：" + result.abortedReason;
        }
        if (result.stopped) {
            return "已按你的要求停止检索。这次没有读到结论性内容，可以缩小问题范围或指定文件后再问一次。";
        }
        return "这次没有拿到结论性内容，可以换个问法或指定文件/类名后再问一次。";
    }

    /**
     * 被卡死兜底掐掉时，补在回答末尾的那句话。
     *
     * <p>措辞是"到此暂停"而不是"到此为止"：模型是在到点时收的口，读到的东西可能不够，
     * 所以这句话要让用户知道两件事 —— 结论可能不完整，以及点一下「继续查」就能接着往下查。
     *
     * <p>本分支没有按档位给的检索预算，所以到点只可能是"卡死兜底"这一种，文案里不提"哪一档"：
     * 说清到的是兜底时长，并且说清这条兜底正常不该撞上（撞上通常意味着内核或上游卡住了）。
     */
    private String pauseNotice(DshAskContext ask, AskRunContext ctx) {
        if (ask.getAbortedReason() != null || ask.isStopped() || !ask.isTimeUp()) {
            return null;
        }
        int left = props.getAi().getMaxContinues() - ctx.getResumeCount();
        String tail = left > 0
                ? "点下面的「继续查」可以再要 " + (props.getAi().getContinueTimeoutSeconds() / 60) + " 分钟接着查。）"
                : "已经连着续查 " + ctx.getResumeCount() + " 次、到上限了，建议换个更具体的问法。）";
        return "（本次检索到了兜底时长上限（" + (ctx.getBudgetMs() / 60000L) + " 分钟），已到此暂停 —— "
                + "这条兜底是防「卡住不返回」的，正常提问不该撞上。"
                + "以上结论基于已经读到的代码，可能不完整 —— " + tail;
    }

    // ------------------------------------------------------------------ 杂项

    /**
     * 工具轨迹的最后几条，用于"这一轮失败/中止时它已经读到哪了"。
     *
     * <p>失败的提问在审计里看不到工具轨迹（那两个字段只在成功路径上赋值），所以这一行
     * 往往是唯一的现场。只取尾巴：一次提问可能几十次调用，全打出来反而没人看。
     */
    private static String tail(List<String> trace) {
        if (trace == null || trace.isEmpty()) {
            return "(还没调用过工具)";
        }
        int from = Math.max(0, trace.size() - TAIL_TOOLS);
        StringBuilder sb = new StringBuilder();
        // 快照：trace 是同步列表，别的线程可能正在往里加，遍历时要拿一份稳定的副本
        List<String> snapshot = new ArrayList<String>(trace.subList(from, trace.size()));
        for (int i = 0; i < snapshot.size(); i++) {
            if (i > 0) {
                sb.append("；");
            }
            String item = snapshot.get(i);
            sb.append(item.length() <= TAIL_ITEM_MAX ? item : item.substring(0, TAIL_ITEM_MAX) + "…");
        }
        if (from > 0) {
            sb.insert(0, "（共 " + trace.size() + " 次，最后 " + snapshot.size() + " 次）");
        }
        return sb.toString();
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
