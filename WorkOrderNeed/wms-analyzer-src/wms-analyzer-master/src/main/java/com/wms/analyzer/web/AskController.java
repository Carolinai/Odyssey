package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskRecord;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.ChatMessage;
import com.wms.analyzer.domain.ChatSession;
import com.wms.analyzer.dsh.DshAskContext;
import com.wms.analyzer.dsh.DshAskRegistry;
import com.wms.analyzer.repository.ChatMessageRepository;
import com.wms.analyzer.repository.ChatSessionRepository;
import com.wms.analyzer.service.AnalysisService;
import com.wms.analyzer.service.AskMarkService;
import com.wms.analyzer.service.AttachmentService;
import com.wms.analyzer.service.ExtractionWatch;
import com.wms.analyzer.util.AskId;
import com.wms.analyzer.util.TextUtil;
import com.wms.analyzer.web.dto.AskRequest;

/**
 * 提问与历史会话。
 */
@RestController
@RequestMapping("/api")
public class AskController {

    private static final Logger log = LoggerFactory.getLogger(AskController.class);

    private final AnalysisService analysisService;
    private final AskMarkService askMarkService;
    private final AttachmentService attachmentService;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final SessionSupport sessionSupport;
    private final java.util.concurrent.Executor executor;
    private final AppProperties props;
    private final ExtractionWatch extractionWatch;
    private final DshAskRegistry askRegistry;

    /** 打开会话时一次返回的消息条数（最近这么多条即可，更早的靠"加载更早"或重新提问）。 */
    private static final int HISTORY_PAGE = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 一次作答的规模上限。
     *
     * <p>作答是浏览器输入，形状与体量都得自己收着：问题条数、每条选中的选项数、单段文本长度
     * 都按"人回答一句澄清"的量截断 —— 否则一次超长粘贴会直接灌进模型的上下文。
     */
    private static final int ANSWER_MAX_QUESTIONS = 20;
    private static final int ANSWER_MAX_SELECTED = 20;
    private static final int ANSWER_TEXT_MAX = 2000;

    /** 每个账号最近一分钟内的提问时间戳，用于滑动窗口限流（防批量套取代码）。 */
    private final java.util.concurrent.ConcurrentMap<Long, java.util.ArrayDeque<Long>> askHistory =
            new java.util.concurrent.ConcurrentHashMap<Long, java.util.ArrayDeque<Long>>();

    /**
     * 正在跑的提问：{@code 用户id:项目id} → SSE 会话。
     *
     * <p>以前是按项目存"正在跑的那一次"，因为同一个项目同一时刻只允许一个人提问。现在同一项目
     * 可以多人并行（见 WorkspaceService 的锁说明），所以改成按"人 + 项目"记：停止按钮只会停
     * 自己那一次，不会误停同事的提问。
     */
    private final java.util.concurrent.ConcurrentMap<String, SseSession> runningAsks =
            new java.util.concurrent.ConcurrentHashMap<String, SseSession>();

    private static String askKey(Long userId, Long projectId) {
        return userId + ":" + projectId;
    }

    /**
     * 已结束的提问再留多久的续看缓冲（{@link SseSession#eventsSince}）。
     *
     * <p>够页面把最后几条补回去就行 —— 页面断了之后改走轮询，正常情况下几秒内就回来了；
     * 留太久只是白占内存（每条缓冲还带着答案正文）。
     */
    private static final long RECENT_ASK_RETENTION_MS = 10 * 60 * 1000L;

    /**
     * 最近跑过的提问：askId → SSE 会话（正在跑的那次与刚跑完不久的那次都在里面）。
     *
     * <p>为什么按 askId 而不是"人 + 项目"：续看要认的是**哪一次提问**（页面上那一轮），
     * 而不是"这个人在这个项目里最新那次"。归属另外校验（{@link SseSession#ownedBy}）。
     */
    private final java.util.concurrent.ConcurrentMap<String, SseSession> recentAsks =
            new java.util.concurrent.ConcurrentHashMap<String, SseSession>();

    public AskController(AnalysisService analysisService,
                         AskMarkService askMarkService,
                         AttachmentService attachmentService,
                         ChatSessionRepository sessionRepository,
                         ChatMessageRepository messageRepository,
                         SessionSupport sessionSupport,
                         @org.springframework.beans.factory.annotation.Qualifier("analysisExecutor")
                         java.util.concurrent.Executor executor,
                         AppProperties props,
                         ExtractionWatch extractionWatch,
                         DshAskRegistry askRegistry) {
        this.analysisService = analysisService;
        this.askMarkService = askMarkService;
        this.attachmentService = attachmentService;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.sessionSupport = sessionSupport;
        this.executor = executor;
        this.props = props;
        this.extractionWatch = extractionWatch;
        this.askRegistry = askRegistry;
    }

    /** 滑动窗口限流：默认 10 次/分钟/账号，0 表示不限。 */
    private boolean allowAsk(Long userId) {
        int limit = props.getSecurity().getAskRateLimit();
        if (limit <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        java.util.ArrayDeque<Long> q = askHistory.computeIfAbsent(userId,
                new java.util.function.Function<Long, java.util.ArrayDeque<Long>>() {
                    @Override
                    public java.util.ArrayDeque<Long> apply(Long k) {
                        return new java.util.ArrayDeque<Long>();
                    }
                });
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60000L) {
                q.pollFirst();
            }
            if (q.size() >= limit) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }

    // ------------------------------------------------------------ 提问

    /**
     * 发起分析。返回 SSE 流，事件类型见 {@code SseSession}。
     *
     * <p>用 POST + fetch 流式读取，而不是 EventSource：问题描述可能很长，放 query string 不合适。
     */
    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@RequestBody AskRequest req, HttpServletRequest request, HttpServletResponse response) {
        final AppUser user = sessionSupport.require(request);
        final BizProject project = sessionSupport.requireProject(request);
        // 这次提问的关联 id：这一轮里所有线程（分析线程、看门线程、MCP 工具线程）的日志都带它
        final String askId = AskId.next();
        // 把 askId 交给页面：连接被重置之后它靠这个回来续看（GET /api/ask/events?askId=…）
        response.setHeader("X-Ask-Id", askId);
        final String question = req.getQuestion() == null ? "" : req.getQuestion();
        AskId.bind(askId);
        try {
            // 异常提取检测：短时间内大量提问/按目录精读文件，命中后临时停掉这个账号的提问
            if (extractionWatch.isBlocked(user.getId())) {
                String msg = "检测到短时间大量提取代码，提问已暂停 "
                        + extractionWatch.blockedMinutesLeft(user.getId())
                        + " 分钟。正常排查请找系统管理员在「用户与角色」页点「解除提问暂停」立即恢复。";
                log.warn("提问被挡下（账号 {}「{}」）：命中代码防套取的熔断，还需 {} 分钟",
                        user.getId(), user.getUsername(), extractionWatch.blockedMinutesLeft(user.getId()));
                throw new TooManyRequestsException(msg);
            }
            if (!allowAsk(user.getId())) {
                log.warn("提问被挡下（账号 {}「{}」）：触发每分钟 {} 次的提问频率限制",
                        user.getId(), user.getUsername(), props.getSecurity().getAskRateLimit());
                throw new TooManyRequestsException("提问太频繁，请稍等一分钟再试（每分钟最多 "
                        + props.getSecurity().getAskRateLimit() + " 次）。");
            }
            // 问题正文的长度闸门：贴整份日志进来会被内核以"超过上下文窗口"当场拒绝
            // （曾经有人贴了 651 万字符，这一轮白跑，而且失败记录回写会话时又超了列宽、
            // 连"这次没有结论"都没留下）。这里当场挡住，并明确告诉他该怎么问。
            final int maxQuestionChars = props.getAi().getMaxQuestionChars();
            if (maxQuestionChars > 0 && question.length() > maxQuestionChars) {
                log.warn("提问被挡下（账号 {}「{}」、项目 {}）：问题 {} 字，超过上限 {} 字",
                        user.getId(), user.getUsername(), project.getProjectKey(),
                        question.length(), maxQuestionChars);
                throw new IllegalArgumentException("问题太长了（" + question.length() + " 字，上限 "
                        + maxQuestionChars + " 字）。请把日志 / 代码用下面的「附件」上传，"
                        + "提问框里只写你想问的那几句 —— 整份贴进来会被模型侧的上下文窗口直接拒掉。");
            }
            // 本分支没有检索预算：这条 SSE 连接的兜底超时就等于"卡死兜底"那条时长。
            // 续查会叠加时间，所以这里必须用 AnalysisService 那套同一个算式，否则续查还没跑完连接就先超时了。
            long budgetSeconds = props.getAi().totalTimeoutSeconds(props.getAi().clampResumes(req.getResumeCount()));
            // 到点后还要留一次"不给工具的收口调用"的时间，所以连接超时比预算宽 2 分钟
            final long timeout = (budgetSeconds + 120L) * 1000L;
            final SseEmitter emitter = new SseEmitter(timeout);
            // 这条连接是谁的：断连时"是哪台机器掉的"是第一要问的问题（同一网段里 IP 还会变，
            // 端口能区分同一台机器上的多条连接），所以受理那一刻就记下来
            final String client = request.getRemoteAddr() + ":" + request.getRemotePort();
            final SseSession sse = new SseSession(emitter, askId, client,
                    props.getAi().getDisconnectGraceSeconds(), user.getId());
            // 续看表：页面断了之后能按 askId 找回这一次提问（已结束的也留一会儿，够它补最后几条）
            purgeRecentAsks();
            recentAsks.put(askId, sse);
            // 同一个项目现在可以多人并行提问，所以"正在跑的那次"按「人 + 项目」记
            final String runningKey = askKey(user.getId(), project.getId());
            SseSession previous = runningAsks.put(runningKey, sse);
            if (previous != null) {
                // 页面上问不出去第二次（state.asking 挡着），所以这只可能是多标签页/多设备：
                // 记下来，否则"我点了停止却没停住"会被误当成停止功能坏了
                log.warn("同一账号在同一个项目上已经有一次提问在跑，本次登记覆盖了它"
                        + "（停止按钮从此只作用于最新这次，旧那次会继续跑完）");
            }
            log.info("受理提问：账号 {}「{}」、项目 {}、模型配置 #{}、思考级别 {}、续查 {} 次、"
                            + "问题 {} 字「{}」、兜底预算 {} 秒（连接超时 {} 秒）、来源 {}",
                    user.getId(), user.getUsername(), project.getProjectKey(), req.getModelConfigId(),
                    req.getThinkingLevel(), props.getAi().clampResumes(req.getResumeCount()),
                    question.length(), oneLine(TextUtil.truncate(question, 120)), budgetSeconds,
                    timeout / 1000L, client);
            emitter.onTimeout(new Runnable() {
                @Override
                public void run() {
                    // 这个回调由容器线程执行（不是请求线程，也不是分析线程）：补绑一次 askId，
                    // 否则"连接兜底超时"这条最关键的收尾日志会不带关联 id
                    AskId.bind(askId);
                    try {
                        sse.error("分析超时（" + (timeout / 1000) + " 秒）。可以换更快的模型，或把思考级别调低一档再问。");
                        sse.complete("SSE 连接兜底超时（" + (timeout / 1000) + " 秒）");
                    } finally {
                        AskId.clear();
                    }
                }
            });
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        // 分析线程池的线程是复用的：进来先绑这次提问的 id，出去必须清掉
                        AskId.bind(askId);
                        try {
                            analysisService.run(req, user, project, sse);
                        } finally {
                            AskId.clear();
                            runningAsks.remove(runningKey, sse);
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // 线程池真的满了（core 8 + 队列 32 + 最多 32）：明确告诉页面"人太多"，别让它等到超时。
                // 这里不能用 CallerRunsPolicy 兜底 —— 那会用 Tomcat 请求线程同步跑完整个分析，SSE 流会坏掉。
                runningAsks.remove(runningKey, sse);
                log.warn("分析线程池已满，拒绝本次提问（账号 {}「{}」、项目 {}）",
                        user.getId(), user.getUsername(), project.getProjectKey());
                sse.error("现在同时提问的人太多，服务器忙不过来，请稍等几十秒再试一次。");
                sse.complete("分析线程池已满，未受理");
            }
            return emitter;
        } finally {
            AskId.clear();
        }
    }

    /** 把问题压成一行再进日志：换行会把一行日志拆成好几行，反而不好看。 */
    private static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\r", " ").replace("\n", " ").trim();
    }

    /**
     * 停止当前提问：不再调用工具，用已经拿到的证据收口作答（不是丢弃回答）。
     *
     * <p>只会停**自己**在这个项目里的那一次提问：同一个项目现在可以多人并行，
     * 以前按项目取"正在跑的那次"会把同事的提问停掉。
     */
    @PostMapping("/ask/stop")
    public Map<String, Object> stopAsk(HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        SseSession sse = runningAsks.get(askKey(user.getId(), project.getId()));
        boolean stopped = sse != null && sse.requestStop();
        // 这条日志落到被停的那次提问的 askId 上：这样"用户什么时候点的停止"和那次提问的
        // 其余日志排在一起，才好判断"停止到底有没有被转达"
        if (sse != null) {
            AskId.bind(sse.getAskId());
        }
        try {
            log.info("收到停止请求（账号 {}「{}」、项目 {}）：{}",
                    user.getId(), user.getUsername(), project.getProjectKey(),
                    stopped ? "已转达，本次将不再检索新内容、改用已获得的证据收口"
                            : "这次提问已经结束了，忽略（第一次点停止时才有效）");
        } finally {
            AskId.clear();
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("stopped", stopped);
        return m;
    }

    /**
     * 页面自己上报"这条连接是怎么断的"（前端 {@code reportDisconnect}）。
     *
     * <p>服务端只看得见"往这条连接写不进去了"，而下面这两件事的处置完全不同、光看服务端日志分不开：
     * 用户刷新 / 关页面（人的操作，不用查链路）与"页面开着、可见、网络也在线，连接却被重置了"
     * （要查中间设备或终端网络）。浏览器那一侧知道答案，所以让它说一句。
     *
     * <p>几个刻意的边界：<b>只记日志、不改任何状态</b>（不上库、不碰这次提问的收尾，也不影响审计与统计）；
     * 上报内容来自浏览器，所以按白名单取字段、压成一行、截断长度后再记（原样进日志等于给了
     * 伪造日志行的口子）；解析失败按"未知"记，并且无论怎样都返回 ok —— 这是排查用的旁路，
     * 不能让页面因为上报失败再弹一个错。
     */
    @PostMapping("/ask/disconnect")
    public Map<String, Object> reportDisconnect(@RequestBody(required = false) String body,
                                                HttpServletRequest request) {
        try {
            AppUser user = sessionSupport.require(request);
            // 项目上下文单独兜一层：万一取不到，这条上报还是该记下来（askId 记成"-"而已）
            Long projectId = null;
            try {
                BizProject project = sessionSupport.requireProject(request);
                projectId = project == null ? null : project.getId();
            } catch (Exception ignore) {
                projectId = null;
            }
            JsonNode root = null;
            if (body != null && !body.trim().isEmpty()) {
                try {
                    root = MAPPER.readTree(body);
                } catch (Exception ignore) {
                    root = null;
                }
            }
            // 这条上报通常比服务端发现断开要早（客户端是当场知道的，服务端要等下一次写），
            // 所以"当时登记的那次提问"就是刚断的那一次；已经收尾了就记"-"
            SseSession live = projectId == null ? null : runningAsks.get(askKey(user.getId(), projectId));
            String sessionKey = field(root, "sessionKey", 64);
            log.info("页面自报连接中断：原因={}、页面可见性={}、浏览器在线={}、距最后一条事件 {}、"
                            + "本次已跑 {}、会话 {}、当时登记的提问 {}",
                    reasonText(field(root, "reason", 32)),
                    visibilityText(field(root, "visibility", 16)),
                    onlineText(root),
                    secondsText(root, "lastEventAgoMs"),
                    secondsText(root, "elapsedMs"),
                    sessionKey.isEmpty() ? "-" : sessionKey,
                    live == null ? "-（已经收尾）" : live.getAskId());
        } catch (Exception e) {
            // 只影响这一条排查记录：页面那边什么都看不到才对
            log.debug("页面断连上报处理失败：{}", e.toString());
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    /** 上报字段：只取白名单里的键、压成一行、截断 —— 浏览器给的东西不许原样进日志。 */
    private static String field(JsonNode root, String key, int max) {
        if (root == null) {
            return "";
        }
        JsonNode v = root.get(key);
        if (v == null || !v.isValueNode()) {
            return "";
        }
        String s = v.asText("").replace("\r", " ").replace("\n", " ").replace("\t", " ").trim();
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 只认几个已知的原因词，其余记"未知"（避免上报内容把日志读成一锅粥）。 */
    private static String reasonText(String s) {
        if ("eof".equals(s)) { return "流无声结束（服务端没给收尾事件）"; }
        if ("pagehide".equals(s)) { return "页面正在卸载（刷新 / 关闭 / 跳转）"; }
        if ("hidden".equals(s)) { return "页面切到后台"; }
        if ("fetch-error".equals(s)) { return "浏览器读流时报错（网络层）"; }
        if ("abort".equals(s)) { return "页面主动断开（连点两次停止）"; }
        return s.isEmpty() ? "未知" : "未知（" + s + "）";
    }

    private static String visibilityText(String s) {
        if ("visible".equals(s)) { return "可见"; }
        if ("hidden".equals(s)) { return "后台"; }
        return s.isEmpty() ? "未知" : "未知（" + s + "）";
    }

    /** 只认明确的布尔值：没上报记"未知"，别把"不知道"当成"在线"。 */
    private static String onlineText(JsonNode root) {
        JsonNode v = root == null ? null : root.get("online");
        if (v == null || !v.isBoolean()) { return "未知"; }
        return v.asBoolean() ? "是" : "否";
    }

    /** 毫秒字段 → "N 秒"；缺失 / 负数记"未知"。 */
    private static String secondsText(JsonNode root, String key) {
        JsonNode v = root == null ? null : root.get(key);
        if (v == null || !v.isNumber() || v.asLong() < 0) { return "未知"; }
        return (v.asLong() / 1000L) + " 秒";
    }

    /**
     * 断线续看：把这一次提问**已经推过、但那条连接没收到**的事件按序号补回来。
     *
     * <p>为什么需要它：连接被中间设备 / 终端重置是网络层的事，平台改不了；但"一次重置就把几分钟的
     * 答案丢掉"是平台能避免的。页面断了之后改走轮询 —— 短连接，不受长连接被重置的影响 ——
     * 按 {@code since} 把漏掉的事件补齐，答案接着往下长；断在"内核反问、等作答"时，
     * 那张卡片也能靠它重新出现（见 docs/adr/0007-ask-user-over-acp.md）。
     *
     * <p>几道门，缺一不可：必须登录（{@code /api/**} 本来就要求）；只认**本人**这一次提问
     * （按 askId 找到会话，再校验归属，别人的一律按"已经结束"回，连内容都不给）；只往回交已推过的事件
     * （不碰模型、不推进任何状态、不上库）。它还会刷新续看租约 —— 有人在看就不算"页面断了"，
     * 这一轮不会被中止（判据只在 {@link SseSession#shouldAbortBecauseClosed()}）。
     */
    @GetMapping("/ask/events")
    public Map<String, Object> pollAskEvents(@RequestParam(value = "askId", required = false) String askId,
                                             @RequestParam(value = "since", defaultValue = "0") long since,
                                             HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        purgeRecentAsks();
        SseSession sse = askId == null || askId.trim().isEmpty() ? null : recentAsks.get(askId.trim());
        if (sse != null && !sse.ownedBy(user.getId())) {
            // 别人的提问：不给内容，也不给它续命（不刷租约），按"已经结束"回
            log.warn("拒绝续看：askId {} 不是账号 {}「{}」发起的那次提问", askId, user.getId(), user.getUsername());
            sse = null;
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        if (sse == null) {
            // 已经结束很久（缓冲清掉了）或压根没这次提问：页面据此收尾并去会话里看结果
            log.debug("续看请求：找不到这次提问（账号 {}、askId {}）", user.getId(), askId);
            m.put("running", Boolean.FALSE);
            m.put("gone", Boolean.TRUE);
            return m;
        }
        boolean firstAfterDrop = sse.notePoller();
        Map<String, Object> got = sse.eventsSince(Math.max(0L, since), SseSession.POLL_MAX_EVENTS);
        if (firstAfterDrop) {
            // 断线之后页面第一次回来：这一行就是"这次提问被救回来了"的证据（和断连那两行对得上）
            log.info("页面回来续看了（账号 {}「{}」、来源 {}、从第 {} 条之后补 {} 条、缓冲{}、这次提问{}）",
                    user.getId(), user.getUsername(), remote(request), Math.max(0L, since),
                    ((List<?>) got.get("events")).size(),
                    Boolean.TRUE.equals(got.get("truncated")) ? "有一段已被淘汰" : "完整",
                    sse.isFinished() ? "已经结束" : "还在跑");
        }
        m.put("askId", sse.getAskId());
        m.put("running", sse.isFinished() ? Boolean.FALSE : Boolean.TRUE);
        m.put("stopRequested", sse.isStopRequested());
        m.putAll(got);
        return m;
    }

    /** 清掉已经结束很久的提问（续看缓冲到期）；还在跑的一个都不动。 */
    private void purgeRecentAsks() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, SseSession> e : recentAsks.entrySet()) {
            SseSession s = e.getValue();
            if (s.isFinished() && now - s.getFinishedAt() > RECENT_ASK_RETENTION_MS) {
                recentAsks.remove(e.getKey(), s);
            }
        }
    }

    /** 请求方的 IP:端口（日志里定位"是哪台机器"用）。 */
    private static String remote(HttpServletRequest request) {
        return request.getRemoteAddr() + ":" + request.getRemotePort();
    }

    /**
     * 回答内核的反问（页面上那张追问卡片的提交口，决策见 docs/adr/0007-ask-user-over-acp.md）。
     *
     * <p><b>为什么按取件号找，而不是"当前用户 + 当前项目"</b>：一个人可能同时开着几个项目的提问，
     * 而点卡片的那一下只可能属于推这张卡片的那次提问。取件号是这个问题唯一的身份，
     * 页面除了它不需要知道任何别的（既不是内核会话号，也不是 MCP 的一次性令牌）。
     *
     * <p>提交上来的形状在这里重拼一遍：这是浏览器输入，只认"问题 id + 选项标签 + 自定义文本"，
     * 别的字段一律丢掉 —— 内核那边拿到的必须是我们确认过形状的东西。
     */
    @PostMapping("/ask/answer")
    public Map<String, Object> answerAsk(@RequestBody(required = false) String body, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        JsonNode frame;
        try {
            frame = body == null || body.trim().isEmpty() ? null : MAPPER.readTree(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("作答内容不是合法 JSON");
        }
        String questionId = frame == null ? null : TextUtil.trimToNull(frame.path("id").asText(null));
        if (questionId == null) {
            throw new IllegalArgumentException("作答缺少取件号");
        }
        String answersJson = canonicalAnswers(frame.get("answers"));
        DshAskContext ctx = askRegistry.findByQuestion(questionId);
        if (ctx == null) {
            // 卡片是上一轮留下的（提问已经结束），或这个取件号压根不属于在跑的提问
            throw new IllegalStateException("这次提问已经结束了，作答没有送达");
        }
        // 与这次提问的其余日志排在一起（线程是池化的，finally 必须清）
        AskId.bind(ctx.getAskId());
        boolean accepted;
        try {
            accepted = ctx.answerQuestion(questionId, user.getId(), answersJson);
        } finally {
            AskId.clear();
        }
        if (!accepted) {
            throw new IllegalStateException("这次反问已经结束了（或不是你这个提问上的问题），作答没有送达");
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("accepted", Boolean.TRUE);
        return m;
    }

    /**
     * 把页面提交的作答重拼成内核认得的那份形状（{@code {"answers":[{"id","selected","custom"}]}}）。
     *
     * <p>语义与内核侧的参考界面一致（{@code dsh-client-ui-user-questions}）：{@code selected} 里放的是
     * **选项标签**（不是序号、不是 id）；单选的"自定义文本"会顶掉选项，多选时两者并存；
     * 没作答的问题回空数组 —— 内核把这份东西直接当工具结果读给模型。
     */
    private static String canonicalAnswers(JsonNode answers) {
        if (answers == null || !answers.isArray()) {
            throw new IllegalArgumentException("作答缺少 answers");
        }
        ArrayNode out = MAPPER.createArrayNode();
        int count = 0;
        for (JsonNode a : answers) {
            if (count >= ANSWER_MAX_QUESTIONS) {
                break;
            }
            if (a == null || !a.isObject()) {
                continue;
            }
            String id = a.path("id").asText("").trim();
            if (id.isEmpty()) {
                continue;
            }
            ObjectNode item = out.addObject();
            item.put("id", cut(id, ANSWER_TEXT_MAX));
            ArrayNode selected = item.putArray("selected");
            JsonNode sel = a.get("selected");
            if (sel != null && sel.isArray()) {
                int picked = 0;
                for (JsonNode s : sel) {
                    String label = s == null || s.isNull() ? "" : s.asText("").trim();
                    if (!label.isEmpty() && picked < ANSWER_MAX_SELECTED) {
                        selected.add(cut(label, ANSWER_TEXT_MAX));
                        picked++;
                    }
                }
            }
            String custom = a.path("custom").asText("").trim();
            if (!custom.isEmpty()) {
                item.put("custom", cut(custom, ANSWER_TEXT_MAX));
            }
            count++;
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.set("answers", out);
        return root.toString();
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------ 会话

    /** 创建（或复用）一个会话，用于上传附件。会话归属「当前用户 + 当前项目」。 */
    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody(required = false) Map<String, String> body,
                                             HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        String key = body == null ? null : TextUtil.trimToNull(body.get("sessionKey"));
        ChatSession session = null;
        if (key != null) {
            session = sessionRepository.findBySessionKey(key).orElse(null);
            if (session != null && (!session.getUserId().equals(user.getId())
                    || !project.getId().equals(session.getProjectId()))) {
                session = null;
            }
        }
        if (session == null) {
            session = new ChatSession();
            session.setSessionKey(UUID.randomUUID().toString().replace("-", ""));
            session.setUserId(user.getId());
            session.setProjectId(project.getId());
            session.setCreatedAt(new Date());
            session.setUpdatedAt(new Date());
            // 标题留空：等第一次提问时用问题内容命名（见 AnalysisService.ensureSession）
            session = sessionRepository.save(session);
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("sessionKey", session.getSessionKey());
        m.put("id", session.getId());
        return m;
    }

    @GetMapping("/sessions")
    public List<Map<String, Object>> sessions(HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (ChatSession s : sessionRepository.findByUserIdAndProjectIdOrderByUpdatedAtDesc(
                user.getId(), project.getId())) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("sessionKey", s.getSessionKey());
            m.put("title", s.getTitle());
            m.put("branchSelection", s.getBranchSelection());
            m.put("updatedAt", s.getUpdatedAt());
            out.add(m);
        }
        return out;
    }

    /**
     * 会话消息列表（最近 {@value #HISTORY_PAGE} 条，正序）。
     *
     * <p>刻意<b>不返回</b> reasoning / toolTrace：这两列在库里各有 100 万字符上限，
     * 一个长会话全量返回时，绝大部分体积都花在用户根本不会展开的推理过程和工具轨迹上，
     * 打开会话会明显卡顿。列表只回"有没有"（{@code hasReasoning} / {@code hasToolTrace}），
     * 用户真去点开某一条时，前端再调 {@code /sessions/{key}/messages/{id}} 把那一条取回来。
     */
    @GetMapping("/sessions/{key}/messages")
    public List<Map<String, Object>> messages(@PathVariable String key, HttpServletRequest request) {
        ChatSession session = owned(key, request);
        List<ChatMessage> recent = new ArrayList<ChatMessage>(messageRepository.findBySessionIdOrderByIdDesc(
                session.getId(), PageRequest.of(0, HISTORY_PAGE)));
        java.util.Collections.reverse(recent);
        // 这一会话里每条**回答**属于哪一次提问、那次提问现在标成了什么（回答下面那排标注要用）：
        // 一次把用到的那几行查出来，别在循环里逐条查库；查不到的就是"标不了"（老数据 / 导入的历史）
        List<Long> answerIds = new ArrayList<Long>();
        for (ChatMessage m : recent) {
            if ("assistant".equals(m.getRole()) && m.getId() != null) {
                answerIds.add(m.getId());
            }
        }
        Map<Long, AskRecord> marks = askMarkService.byAnswerMessages(answerIds);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (ChatMessage m : recent) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", m.getId());
            item.put("role", m.getRole());
            item.put("content", m.getContent());
            // 干净回答的长度：列表里首屏只铺 content 的后 N 个字符（它一定是后缀），
            // 过程叙述折在下面。不回整段 answer —— 那等于把同一段正文在列表里发两遍。
            // 0 = 老消息（没有 answer 列）或没有回答，前端退回 content 整段显示。
            item.put("answerChars", m.getAnswer() == null ? 0 : m.getAnswer().length());
            item.put("cancelled", Boolean.TRUE.equals(m.getCancelled()));
            item.put("hasReasoning", !TextUtil.isBlank(m.getReasoning()));
            item.put("hasToolTrace", !TextUtil.isBlank(m.getToolTrace()));
            // 到预算上限被暂停的回答：前端据此在这条下面也渲染「继续查」（不然一刷新按钮就没了）
            item.put("pausedReason", m.getPausedReason());
            // 会话级配置，每条都带一份：重载路要按真值显示"还能续几次"，不在前端写死常量。
            // 本分支续查续的是时间、不是轮数，所以轮数一律 0（前端据此把按钮写成「继续查（再查一次）」）。
            item.put("continueRounds", 0);
            item.put("maxContinues", props.getAi().getMaxContinues());
            item.put("modelName", m.getModelName());
            item.put("thinkingLevel", m.getThinkingLevel());
            item.put("promptTokens", m.getPromptTokens());
            item.put("completionTokens", m.getCompletionTokens());
            item.put("elapsedMs", m.getElapsedMs());
            item.put("createdAt", m.getCreatedAt());
            // 有统计行的那条回答才是"一次提问的回答"：只有它能标注（markable），页面上也就只在那里挂按钮
            AskRecord ask = marks.get(m.getId());
            if (ask != null) {
                AskMarkService.putMarkFields(item, ask);
            }
            out.add(item);
        }
        return out;
    }

    /** 单条消息的完整内容（含推理过程与工具轨迹），按需加载。 */
    @GetMapping("/sessions/{key}/messages/{id}")
    public Map<String, Object> message(@PathVariable String key, @PathVariable Long id,
                                       HttpServletRequest request) {
        ChatSession session = owned(key, request);
        ChatMessage m = messageRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("消息不存在"));
        if (!session.getId().equals(m.getSessionId())) {
            throw new SessionSupport.ForbiddenException("该消息不属于这个会话");
        }
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("id", m.getId());
        item.put("role", m.getRole());
        item.put("content", m.getContent());
        item.put("answerChars", m.getAnswer() == null ? 0 : m.getAnswer().length());
        item.put("cancelled", Boolean.TRUE.equals(m.getCancelled()));
        item.put("reasoning", m.getReasoning());
        item.put("toolTrace", m.getToolTrace());
        item.put("pausedReason", m.getPausedReason());
        item.put("modelName", m.getModelName());
        item.put("thinkingLevel", m.getThinkingLevel());
        item.put("promptTokens", m.getPromptTokens());
        item.put("completionTokens", m.getCompletionTokens());
        item.put("elapsedMs", m.getElapsedMs());
        item.put("createdAt", m.getCreatedAt());
        return item;
    }

    /** 手动给会话改名（只能改自己的、且属于当前项目的会话）。 */
    @PostMapping("/sessions/{key}/rename")
    public Map<String, Object> renameSession(@PathVariable String key,
                                             @RequestBody(required = false) Map<String, String> body,
                                             HttpServletRequest request) {
        ChatSession session = owned(key, request);
        String title = TextUtil.oneLine(WebParams.str(body, "title"), 60).trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("会话名称不能为空");
        }
        session.setTitle(title);
        session.setUpdatedAt(new Date());
        sessionRepository.save(session);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("sessionKey", session.getSessionKey());
        m.put("title", session.getTitle());
        return m;
    }

    @DeleteMapping("/sessions/{key}")
    public Map<String, Object> deleteSession(@PathVariable String key, HttpServletRequest request) {
        ChatSession session = owned(key, request);
        deleteSessionCascade(session);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    /**
     * 清空「当前账号在当前项目」的全部会话（消息与附件一并删掉）。
     *
     * <p>会话按「人 + 项目」分开，{@link #sessions} 也只列自己的，所以清掉的只可能是自己的那些，
     * 同一个项目里同事的会话不受影响。路径写成 {@code DELETE /api/sessions}（不带 key），
     * 与单条删除同一条路径、不同形状。
     *
     * @return 删掉的会话条数（前端按它回显）
     */
    @DeleteMapping("/sessions")
    public Map<String, Object> clearSessions(HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        requireNoOwnRunningAsk(user.getId(), project.getId());
        List<ChatSession> list = sessionRepository.findByUserIdAndProjectIdOrderByUpdatedAtDesc(
                user.getId(), project.getId());
        for (ChatSession s : list) {
            deleteSessionCascade(s);
        }
        log.info("清空会话：账号 {}「{}」、项目 {}、共 {} 个",
                user.getId(), user.getUsername(), project.getProjectKey(), list.size());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("deleted", list.size());
        return m;
    }

    /** 删一个会话连带它的附件与消息：单条删除与「清空」共用这条路径，别各写一遍。 */
    private void deleteSessionCascade(ChatSession session) {
        attachmentService.deleteBySession(session.getId());
        messageRepository.deleteBySessionId(session.getId());
        sessionRepository.delete(session);
    }

    // ------------------------------------------------------------ 附件

    /**
     * 上传日志附件。
     *
     * <p>响应是「一批」而不是「一份」：传上来的可能是压缩包，解开后是一个到多个日志文件
     * （一个包也可能一个日志都没解出来，那时 {@link AttachmentService#upload} 直接抛错）。
     * 页面按 {@code items} 追加、按 {@code note} 提示这次解包跳过了什么。
     */
    @PostMapping("/sessions/{key}/attachments")
    public Map<String, Object> upload(@PathVariable String key,
                                      @RequestParam("file") MultipartFile file,
                                      HttpServletRequest request) throws Exception {
        AppUser user = sessionSupport.require(request);
        ChatSession session = owned(key, request);
        AttachmentService.UploadResult result = attachmentService.upload(session.getId(), user.getId(), file);
        session.setUpdatedAt(new Date());
        sessionRepository.save(session);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (Attachment a : result.getAttachments()) {
            items.add(describe(a));
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("success", Boolean.TRUE);
        out.put("items", items);
        out.put("count", items.size());
        out.put("note", result.getNote());
        return out;
    }

    @GetMapping("/sessions/{key}/attachments")
    public List<Map<String, Object>> attachments(@PathVariable String key, HttpServletRequest request) {
        ChatSession session = owned(key, request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Attachment a : attachmentService.listBySession(session.getId())) {
            out.add(describe(a));
        }
        return out;
    }

    @DeleteMapping("/sessions/{key}/attachments/{id}")
    public Map<String, Object> deleteAttachment(@PathVariable String key,
                                               @PathVariable Long id,
                                               HttpServletRequest request) {
        owned(key, request);
        attachmentService.deleteAttachment(id);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    // ------------------------------------------------------------ 工具方法

    /**
     * 这个账号在这个项目上还有一轮提问在跑时，不许清空会话。
     *
     * <p>消息要到那一轮结束才落库（{@code AnalysisService.persist}），会话先清掉的话，
     * 这一问一答与它的工具轨迹就挂在一个已经不存在的会话上 —— 页面上再也查不回来。
     * 前端在 `state.pending` 上也挡了一道（提示语一样），这里是不依赖前端的同一道闸。
     *
     * <p>口径故意是"**我**在这个项目上还有提问"而不是"精确到某个会话"：
     * {@link SseSession} 里没有会话号（它只认 askId），而且清空本来就会把在跑的那一轮的会话一起带走，
     * 所以这里宁可整体拒绝一次。判断与 {@code /api/ask/stop} 一致：只看自己的登记，不挡同事的提问。
     */
    private void requireNoOwnRunningAsk(Long userId, Long projectId) {
        if (projectId != null && runningAsks.containsKey(askKey(userId, projectId))) {
            throw new IllegalStateException("你在这个项目上还有一次提问在跑，先点「停止」或等它结束再清空");
        }
    }

    private ChatSession owned(String sessionKey, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        ChatSession session = sessionRepository.findBySessionKey(sessionKey)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在"));
        if (!session.getUserId().equals(user.getId())) {
            throw new SessionSupport.ForbiddenException("该会话不属于当前账号");
        }
        if (session.getProjectId() != null && !session.getProjectId().equals(project.getId())) {
            throw new SessionSupport.ForbiddenException("该会话属于另一个项目");
        }
        return session;
    }

    private Map<String, Object> describe(Attachment a) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", a.getId());
        m.put("fileName", a.getFileName());
        m.put("sizeBytes", a.getSizeBytes());
        m.put("sizeText", TextUtil.humanSize(a.getSizeBytes() == null ? 0L : a.getSizeBytes()));
        m.put("chars", a.getChars());
        // 已被审计记录引用：文件不会（也不该）再被删掉，页面据此收起那个「移除」的 ✕ 并说明原因
        m.put("pinned", attachmentService.isPinned(a));
        m.put("createdAt", a.getCreatedAt());
        return m;
    }
}
