package org.odyssey.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.annotation.PreDestroy;
import org.odyssey.service.tools.AskUserTool;
import org.odyssey.store.ChatStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.SupportAskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 智能支持 agent 循环（spec-smart-support-m1 核心任务）：
 *
 * - {@link #ask} 立即落一行 pending 的 support_ask 并返回 askId，循环丢到固定线程池（2 个
 *   daemon 线程 support-ask-N）异步执行，任何异常都兜底落库（ok=0），绝不抛回调用方；
 * - 循环算法（「预算到点工具层准入」）：ChatStore 最近 6 轮历史 + 本次提问拼首条 user 消息，
 *   每轮 {@link AiGatewayClient#chatRound}，无 tool_use 块即收口；有则发 status 事件并顺序执行
 *   工具，结果超 {@link #MAX_TOOL_OUTPUT_CHARS} 截断；剩余时间 &lt;60s 时进入准入——工具结果
 *   统一替换为收口提示（不再执行工具），连续 {@link #BUDGET_TOLERANCE_ROUNDS} 轮准入后强制收口；
 * - assistant（含 tool_use）与 tool_result user 消息按 Anthropic 多轮协议回填 messages
 *   （assistant 只回传 type 为 text/tool_use 的块，剔除 thinking）；
 * - 收口后：答案落 chat_message（refs/attachments 均为 null，带 askId 关联 support_ask，
 *   供 mark 按 askId 精确映射）、SupportAskStore.update 回填、
 *   chatStore.touch、审计记录；content 事件按 {@link #CONTENT_SLICE} 字符切片模拟流式；
 * - {@link ExtractionWatch} 触发的防套取告警只追加进 note 与审计描述，不拦截；
 * - 思考预算（GlobalConfig.aiThinkingBudget，现读热更新）：工具轮启用 thinking 封顶防失控，
 *   收口轮（带 thinking 直接收口时去掉重发一次）、续写轮与准入强制收口轮不启用（保持完整推理深度）；
 *   带 thinking 的轮网关报错时自动去掉 thinking 重试一次，功能不回退；
 * - 同轮多个工具并发执行（4 线程池，工具均为只读查询），tool_result 按 tool_use 顺序对齐回填；
 * - 反问卡片（m2 Task 5，{@link AskUserTool}）：ask_user_question 特判走专用路径
 *   {@link #askAndPublish}——先发 question 事件，再在循环线程上内联挂起等待用户作答
 *   （不占工具池线程，挂起只占用该 ask 自己的循环线程）；有效超时取 min(600s, 剩余预算)，
 *   挂起等待计入 MAX_ASK_DURATION_MS 总预算，到点按「未作答」文本返回、循环继续；
 *   挂起队列表 {@link #pendingAnswers} 由 {@link #answerAsk}（answer 端点）投递答案，
 *   循环结束（含异常）在 finally 摘除，防止挂起泄漏。
 */
@Service
public class SupportAgentService implements AnswerBridge {

    private static final Logger log = LoggerFactory.getLogger(SupportAgentService.class);

    /** 单个工具结果最大字符数，超出截断并追加截断提示 */
    public static final int MAX_TOOL_OUTPUT_CHARS = 40000;
    /** 单次提问时间预算（毫秒）；包级可变，测试注入负数即可模拟超时 */
    static volatile long maxAskDurationMs = 900_000L;
    /** 时间预算剩余低于该值即进入收口准入；包级可变（m2 Task 5 测试注入小值验证反问挂起计入预算） */
    static volatile long budgetNoticeThresholdMs = 60_000L;
    /** 准入后容忍的轮数，连续达到即强制收口 */
    static final int BUDGET_TOLERANCE_ROUNDS = 2;
    /** 单轮 max_tokens（glm 思考消耗大，需给足正文预算） */
    static final int MAX_TOKENS = 8192;
    /** 收口正文被 max_tokens 截断时的最大续写次数（防死循环） */
    static final int MAX_CONTINUATIONS = 4;
    /** 续写提示（与 AiGatewayClient.chat 的既有续写模式一致） */
    static final String CONTINUATION_PROMPT = "继续输出剩余内容，从中断处直接续写，不要重复已有内容。";
    /** 准入后替换全部工具结果的收口提示文本 */
    static final String BUDGET_NOTICE =
            "系统提示：排查时间预算已到，请立刻用已拿到的证据给出结论，并说明哪些部分没有查到。";
    /** 工具结果超长追加的截断提示 */
    static final String TRUNCATED_SUFFIX = "（输出被截断，请缩小查询范围）";
    /** 历史取最近消息条数 */
    static final int HISTORY_ROUNDS = 6;
    /** 历史 user 消息截断长度 */
    static final int USER_TEXT_LIMIT = 4000;
    /** 历史 assistant 消息截断长度 */
    static final int ASSISTANT_TEXT_LIMIT = 6000;
    /** content 事件切片长度（模拟流式） */
    static final int CONTENT_SLICE = 120;
    /** 占位系统提示词（正式组装由后续任务完成） */
    static final String SYSTEM_PROMPT = "你是智能运维支持助手，请基于工具返回的证据排查并回答。";

    private final Map<String, SupportTool> registry = new LinkedHashMap<>();
    private final AiGatewayClient ai;
    private final ChatStore chatStore;
    private final SupportAskStore askStore;
    private final SseHub sseHub;
    private final ExtractionWatch extractionWatch;
    private final AuditService auditService;
    private final GlobalConfigStore globalConfigStore;
    private final ObjectMapper mapper = new ObjectMapper();
    /** ask 循环线程池（2 daemon） */
    private final ExecutorService pool;
    /** 同轮多工具并发执行线程池（4 daemon；工具均为只读查询，并发安全） */
    private final ExecutorService toolPool;
    /** 反问挂起队列注册表（askId→容量 1 的答案队列）：挂起时注册、作答端点投递、finally 摘除 */
    private final ConcurrentHashMap<Long, ArrayBlockingQueue<String>> pendingAnswers =
            new ConcurrentHashMap<>();
    private final AtomicLong threadSeq = new AtomicLong();

    public SupportAgentService(List<SupportTool> tools, AiGatewayClient ai,
                               ChatStore chatStore, SupportAskStore askStore,
                               SseHub sseHub, ExtractionWatch extractionWatch,
                               AuditService auditService, GlobalConfigStore globalConfigStore) {
        // Spring 收集所有 SupportTool bean，按名字建注册表
        for (SupportTool tool : tools) {
            registry.put(tool.name(), tool);
        }
        this.ai = ai;
        this.chatStore = chatStore;
        this.askStore = askStore;
        this.sseHub = sseHub;
        this.extractionWatch = extractionWatch;
        this.auditService = auditService;
        this.globalConfigStore = globalConfigStore;
        this.pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "support-ask-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.toolPool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "support-tool-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** 应用关闭时停掉线程池（daemon 线程本身不阻碍退出，这里做的是干净关闭） */
    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
        toolPool.shutdownNow();
    }

    /**
     * 发起一次智能支持提问：立即插入 pending 行并返回 askId，agent 循环在后台执行，
     * 结束时回填 support_ask 并发出 SSE 事件（status/content/done/error）。
     *
     * @param credential          当前提问用户的 Jenkins 凭据（jenkins 类工具专用，可 null）
     * @param imageBlocks         已构造好的 Anthropic image 块（可 null/空）
     * @param attachmentsManifest 附件清单文本（拼进首条 user 消息，可 null）
     */
    public long ask(String user, String userName, String credential, long sessionId,
                    String question, List<Map<String, Object>> imageBlocks,
                    String attachmentsManifest) {
        // 旧签名默认用占位系统提示词（兼容既有调用方/测试）
        return ask(user, userName, credential, sessionId, question, imageBlocks,
                attachmentsManifest, SYSTEM_PROMPT);
    }

    /**
     * 发起一次智能支持提问（带自定义系统提示词）：立即插入 pending 行并返回 askId，
     * agent 循环在后台执行，结束时回填 support_ask 并发出 SSE 事件（status/content/done/error）。
     *
     * @param credential          当前提问用户的 Jenkins 凭据（jenkins 类工具专用，可 null）
     * @param imageBlocks         已构造好的 Anthropic image 块（可 null/空）
     * @param attachmentsManifest 附件清单文本（拼进首条 user 消息，可 null）
     * @param systemPrompt        系统提示词（控制器按客户/产品线组装，传 null 用占位提示词）
     */
    public long ask(String user, String userName, String credential, long sessionId,
                    String question, List<Map<String, Object>> imageBlocks,
                    String attachmentsManifest, String systemPrompt) {
        long askId = askStore.insert(sessionId, user, question);
        String prompt = systemPrompt == null || systemPrompt.trim().isEmpty()
                ? SYSTEM_PROMPT : systemPrompt;
        String askAlert = extractionWatch.recordAsk(user);
        pool.execute(() -> runLoop(askId, user, userName, credential, sessionId,
                question, imageBlocks, attachmentsManifest, askAlert, prompt));
        return askId;
    }

    /** agent 循环主体（后台线程执行；所有异常兜底落库，不外抛） */
    @SuppressWarnings("unchecked")
    private void runLoop(long askId, String user, String userName, String credential,
                         long sessionId, String question, List<Map<String, Object>> imageBlocks,
                         String attachmentsManifest, String askAlert, String systemPrompt) {
        long start = System.currentTimeMillis();
        String topic = String.valueOf(askId);
        List<String> alerts = new ArrayList<>();
        if (askAlert != null) {
            alerts.add(askAlert);
        }
        int toolCalls = 0;
        List<Map<String, Object>> trace = new ArrayList<>();
        try {
            // 工具定义（Anthropic tools 数组）
            List<Map<String, Object>> toolsDef = new ArrayList<>();
            for (SupportTool tool : registry.values()) {
                Map<String, Object> def = new LinkedHashMap<>();
                def.put("name", tool.name());
                def.put("description", tool.description());
                def.put("input_schema", tool.inputSchema());
                toolsDef.add(def);
            }

            // messages = 最近历史 + 本次提问首条 user 消息
            List<Map<String, Object>> messages = new ArrayList<>();
            appendHistory(messages, sessionId);
            messages.add(firstUserMessage(question, attachmentsManifest, imageBlocks));

            String answer = "";
            String reason;
            int budgetRounds = 0;
            int continuations = 0;
            boolean regenDone = false;        // thinking 收口重发只做一次
            boolean suppressThinking = false; // 下一轮不启用 thinking（续写轮/准入强制收口轮/收口重发轮）
            while (true) {
                Map<String, Object> extraBody = suppressThinking ? null : thinkingExtraBody();
                // 传防御性拷贝：调用后本方法还会向 messages 追加内容；
                // 带 thinking 的轮若网关报错，自动去掉 thinking 原样重试一次（功能不回退）
                JsonNode resp = chatRoundWithFallback(user, systemPrompt,
                        new ArrayList<>(messages), toolsDef, extraBody);
                String stopReason = resp.path("stop_reason").asText("");

                // assistant 消息回填：只保留 text/tool_use 块（剔除 thinking）
                Map<String, Object> assistant = assistantMessage(resp);
                List<Map<String, Object>> toolUses = toolUseBlocks(assistant);
                if (toolUses.isEmpty()) {
                    boolean truncated = "max_tokens".equals(stopReason);
                    if (extraBody != null && !regenDone && !truncated) {
                        // 该轮带着 thinking 却直接收口：按方案收口轮不启用 thinking（保持完整推理深度），
                        // 丢弃本轮正文，去掉 thinking 原样重发一次
                        regenDone = true;
                        suppressThinking = true;
                        log.info("智能支持 ask={} 收口轮带 thinking，去掉 thinking 重发取完整深度答案", askId);
                        continue;
                    }
                    // 收口：正文即答案（截断续写时按轮拼接）
                    answer = answer + joinTextBlocks(assistant);
                    if (truncated && continuations < MAX_CONTINUATIONS) {
                        // 正文被 max_tokens 硬截断：按既有续写模式把已生成文本带回，要求从中断处续写
                        continuations++;
                        suppressThinking = true; // 续写轮不启用 thinking
                        messages.add(assistant);
                        Map<String, Object> continuationMsg = new LinkedHashMap<>();
                        continuationMsg.put("role", "user");
                        continuationMsg.put("content", CONTINUATION_PROMPT);
                        messages.add(continuationMsg);
                        log.info("智能支持 ask={} 收口正文被 max_tokens 截断（已 {} 字），第 {} 次续写",
                                askId, answer.length(), continuations);
                        continue;
                    }
                    reason = answer.trim().isEmpty() ? "模型返回正文为空" : "正常收口";
                    break;
                }

                boolean budgetActive =
                        maxAskDurationMs - (System.currentTimeMillis() - start) < budgetNoticeThresholdMs;
                // 同轮多个工具并发执行（4 线程池），futures 与 toolUses 一一对应；
                // inlineFlags 与 futures 平行对齐：true=ask_user_question 特判（循环线程内联挂起）
                List<Future<ToolRun>> futures = new ArrayList<>();
                List<Boolean> inlineFlags = new ArrayList<>();
                for (Map<String, Object> toolUse : toolUses) {
                    if (budgetActive) {
                        futures.add(null); // 准入：预算到点不派发工具任务
                        inlineFlags.add(false);
                        continue;
                    }
                    String name = String.valueOf(toolUse.get("name"));
                    Map<String, Object> input = toolInput(toolUse);
                    if (AskUserTool.NAME.equals(name)) {
                        // 反问卡片特判：不走工具池，在循环线程上内联挂起等待用户作答
                        //（挂起只占用该 ask 自己的线程，不受工具池 4 线程容量约束）
                        futures.add(null);
                        inlineFlags.add(true);
                    } else {
                        futures.add(toolPool.submit(
                                () -> runOneTool(topic, user, credential, sessionId, name, input)));
                        inlineFlags.add(false);
                    }
                }
                // 按 tool_use 顺序对齐取结果、截断、记追踪（主线程串行做，保证回填顺序确定）
                List<Map<String, Object>> toolResults = new ArrayList<>();
                for (int i = 0; i < toolUses.size(); i++) {
                    Map<String, Object> toolUse = toolUses.get(i);
                    String name = String.valueOf(toolUse.get("name"));
                    Map<String, Object> input = toolInput(toolUse);
                    String result;
                    long elapsedMs;
                    if (budgetActive) {
                        // 准入：预算到点不执行工具，结果统一替换为收口提示
                        result = BUDGET_NOTICE;
                        elapsedMs = 0;
                    } else {
                        ToolRun run;
                        if (inlineFlags.get(i)) {
                            // 反问卡片：循环线程内联挂起等待作答（askAndPublish 含 question 事件发布）
                            long t0 = System.currentTimeMillis();
                            String r = askAndPublish(askId, topic, start, user, credential,
                                    sessionId, name, input);
                            run = new ToolRun(r, System.currentTimeMillis() - t0);
                        } else {
                            try {
                                run = futures.get(i).get();
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                run = new ToolRun("工具执行失败：等待被中断", 0);
                            } catch (ExecutionException ex) {
                                run = new ToolRun("工具执行失败：" + ex.getMessage(), 0);
                            }
                        }
                        result = run.result;
                        elapsedMs = run.elapsedMs;
                        if (result.length() > MAX_TOOL_OUTPUT_CHARS) {
                            result = result.substring(0, MAX_TOOL_OUTPUT_CHARS) + TRUNCATED_SUFFIX;
                        }
                        toolCalls++;
                        String alert = extractionWatch.recordToolCall(user);
                        if (alert != null) {
                            // 同一 ask 内同类告警只保留一条计数式记录（随最后一次触发更新），不重复堆叠
                            alerts.removeIf(a -> a.startsWith(ExtractionWatch.TOOL_CALL_ALERT_PREFIX));
                            alerts.add(alert);
                        }
                        Map<String, Object> tr = new LinkedHashMap<>();
                        tr.put("tool", name);
                        tr.put("input", input);
                        tr.put("chars", result.length());
                        tr.put("elapsedMs", elapsedMs);
                        trace.add(tr);
                    }
                    Map<String, Object> block = new LinkedHashMap<>();
                    block.put("type", "tool_result");
                    block.put("tool_use_id", String.valueOf(toolUse.get("id")));
                    block.put("content", result);
                    toolResults.add(block);
                }
                messages.add(assistant);
                Map<String, Object> toolResultMsg = new LinkedHashMap<>();
                toolResultMsg.put("role", "user");
                toolResultMsg.put("content", toolResults);
                messages.add(toolResultMsg);

                // 准入后的下一轮是强制收口轮，不启用 thinking（保持完整推理深度）
                suppressThinking = budgetActive;
                if (budgetActive) {
                    budgetRounds++;
                    if (budgetRounds >= BUDGET_TOLERANCE_ROUNDS) {
                        reason = "排查时间预算已到，强制收口";
                        break;
                    }
                } else {
                    budgetRounds = 0;
                }
            }

            // 收口/强制终止后落库与事件
            if (!answer.trim().isEmpty() && sessionId > 0) {
                // assistant 消息带 askId（m2）：messages 端点按它精确关联 mark，替代 M1 的按序映射
                chatStore.insertMessage(sessionId, "assistant", answer, null, null, askId);
            }
            boolean ok = !answer.trim().isEmpty();
            long elapsed = System.currentTimeMillis() - start;
            askStore.update(askId, answer, toolCalls, traceJson(trace), elapsed,
                    ok, note(reason, alerts));
            if (sessionId > 0) {
                chatStore.touch(sessionId);
            }
            auditService.record(user, userName, "智能支持", "提问", "#" + sessionId,
                    "支持会话", auditSummary(toolCalls, trace, alerts));
            // content 事件：收口答案按 120 字符切片模拟流式
            for (int i = 0; i * CONTENT_SLICE < answer.length(); i++) {
                String chunk = answer.substring(i * CONTENT_SLICE,
                        Math.min(answer.length(), (i + 1) * CONTENT_SLICE));
                sseHub.publish(topic, "content", chunk);
            }
            sseHub.publish(topic, "done", doneData(ok, reason));
        } catch (Exception e) {
            // 异常兜底落库（ok=0，note=异常消息），绝不把异常抛回 ask() 调用方
            log.warn("智能支持 ask={} 循环异常：{}", askId, e.getMessage(), e);
            String msg = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? e.getClass().getSimpleName() : e.getMessage();
            // 与正常收口对齐：会话 touch + 审计留痕（异常提问也要可追溯，告警不丢失）
            if (sessionId > 0) {
                try {
                    chatStore.touch(sessionId);
                } catch (Exception ex) {
                    log.error("智能支持 ask={} 异常路径 touch 失败", askId, ex);
                }
            }
            try {
                String desc = auditSummary(toolCalls, trace, alerts) + "；异常：" + msg;
                auditService.record(user, userName, "智能支持", "提问", "#" + sessionId,
                        "支持会话", desc.length() > 500 ? desc.substring(0, 500) : desc);
            } catch (Exception ex) {
                log.error("智能支持 ask={} 异常路径审计失败", askId, ex);
            }
            // update 放最后：answer 非 null 即代表 touch/审计等收尾已全部完成（测试以它为完成信号）
            try {
                askStore.update(askId, "", toolCalls, traceJson(trace),
                        System.currentTimeMillis() - start, false, msg);
            } catch (Exception ex) {
                log.error("智能支持 ask={} 异常兜底落库失败", askId, ex);
            }
            sseHub.publish(topic, "error", msg);
        } finally {
            // 防御性摘除：异常路径残留的反问挂起队列也清掉（正常路径 waitForAnswer 已自摘），
            // 保证循环结束后该 askId 的 answer 端点必得「当前没有等待中的反问」
            pendingAnswers.remove(askId);
        }
    }

    /** 追加 ChatStore 最近若干轮历史（user 截 4000 / assistant 截 6000 字；不含本次提问） */
    private void appendHistory(List<Map<String, Object>> messages, long sessionId) {
        if (sessionId <= 0) {
            return;
        }
        List<Map<String, Object>> rows = chatStore.messages(sessionId);
        // 排除刚插入的本次 user 消息（控制器先落库再调 ask，本次提问由 firstUserMessage 单独拼，
        // 与 QaService.appendHistory 的「排除末条 user 消息」语义对齐）
        int end = rows.size();
        if (end > 0 && "user".equals(String.valueOf(rows.get(end - 1).get("role")))) {
            end--;
        }
        int from = Math.max(0, end - HISTORY_ROUNDS);
        for (int i = from; i < end; i++) {
            Map<String, Object> row = rows.get(i);
            String role = String.valueOf(row.get("role"));
            String text = row.get("content_md") == null ? "" : String.valueOf(row.get("content_md"));
            if (text.isEmpty()) {
                continue;
            }
            int limit = "assistant".equals(role) ? ASSISTANT_TEXT_LIMIT : USER_TEXT_LIMIT;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", role);
            m.put("content", truncate(text, limit));
            messages.add(m);
        }
    }

    /** 本次提问的首条 user 消息：有 imageBlocks 时 content 为块数组（image 块在前） */
    private Map<String, Object> firstUserMessage(String question, String attachmentsManifest,
                                                 List<Map<String, Object>> imageBlocks) {
        StringBuilder text = new StringBuilder(question == null ? "" : question);
        if (attachmentsManifest != null && !attachmentsManifest.trim().isEmpty()) {
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append("[附件清单]\n").append(attachmentsManifest);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "user");
        if (imageBlocks == null || imageBlocks.isEmpty()) {
            m.put("content", text.toString());
        } else {
            List<Object> blocks = new ArrayList<>(imageBlocks);
            Map<String, Object> textBlock = new LinkedHashMap<>();
            textBlock.put("type", "text");
            textBlock.put("text", text.toString());
            blocks.add(textBlock);
            m.put("content", blocks);
        }
        return m;
    }

    /** 从响应构造 assistant 消息：content 只保留 type 为 text/tool_use 的块（剔除 thinking） */
    @SuppressWarnings("unchecked")
    private Map<String, Object> assistantMessage(JsonNode resp) {
        List<Object> kept = new ArrayList<>();
        JsonNode content = resp.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                String type = block.path("type").asText("");
                if ("text".equals(type) || "tool_use".equals(type)) {
                    kept.add(mapper.convertValue(block, Map.class));
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", kept);
        return m;
    }

    /** assistant 消息里的全部 tool_use 块 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> toolUseBlocks(Map<String, Object> assistant) {
        List<Map<String, Object>> result = new ArrayList<>();
        Object content = assistant.get("content");
        if (content instanceof List) {
            for (Object o : (List<Object>) content) {
                if (o instanceof Map && "tool_use".equals(((Map<String, Object>) o).get("type"))) {
                    result.add((Map<String, Object>) o);
                }
            }
        }
        return result;
    }

    /** 拼接 assistant 消息里的全部 text 块（收口答案） */
    private String joinTextBlocks(Map<String, Object> assistant) {
        StringBuilder sb = new StringBuilder();
        Object content = assistant.get("content");
        if (content instanceof List) {
            for (Object o : (List<?>) content) {
                if (o instanceof Map && "text".equals(((Map<?, ?>) o).get("type"))) {
                    Object text = ((Map<?, ?>) o).get("text");
                    if (text != null) {
                        sb.append(text);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 执行工具：未注册/执行异常统一返回失败文本，不向外抛出 */
    private String execTool(SupportTool tool, String name, String user, String credential,
                            long sessionId, Map<String, Object> input) {
        if (tool == null) {
            return "工具执行失败：未注册的工具 " + name;
        }
        try {
            return tool.execute(user, credential, sessionId, input);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("工具 {} 执行失败：{}", name, msg);
            return "工具执行失败：" + msg;
        }
    }

    /**
     * 反问卡片专用路径（m2 Task 5，仅 ask_user_question 走此路径，循环线程调用）：
     * 先向该 askId 的 SSE 总线发 question 事件（前端渲染反问卡片），再把 askId 与剩余
     * 预算经 AskUserTool.beginAsk 注入 ThreadLocal，内联执行工具挂起等待用户作答。
     * question 缺失/为空直接返回参数提示文本（不挂起、不发事件）。
     */
    private String askAndPublish(long askId, String topic, long start, String user, String credential,
                                 long sessionId, String name, Map<String, Object> input) {
        String question = strArg(input, "question");
        if (question == null) {
            return AskUserTool.ARG_HINT;
        }
        // 有效超时的预算上限：剩余预算秒（向下取整，保证挂起不越过 MAX_ASK_DURATION_MS）；
        // 剩余已耗尽（≤0）时传 0，AskUserTool 侧立即按未作答返回
        long remainingMs = maxAskDurationMs - (System.currentTimeMillis() - start);
        long remainingSec = remainingMs <= 0 ? 0 : remainingMs / 1000;
        // 队列预注册（终审 I-3）：先挂上答案队列再发 question 事件，消除
        // 「事件已到前端、作答时队列尚未注册」毫秒窗口内的 400 竞态
        pendingAnswers.computeIfAbsent(askId, k -> new ArrayBlockingQueue<>(1));
        sseHub.publish(topic, "question", question);
        AskUserTool.beginAsk(askId, remainingSec);
        try {
            return execTool(registry.get(name), name, user, credential, sessionId, input);
        } finally {
            AskUserTool.endAsk();
        }
    }

    /**
     * 用户作答挂起桥（AnswerBridge 实现）：取用 askId→容量 1 的答案队列（askAndPublish
     * 已在发 question 事件前预注册，这里 computeIfAbsent 兜底）并阻塞 poll。
     * 返回用户回答原文；null=超时/被中断。finally 摘除注册——摘除后 answer 端点
     * 必得「当前没有等待中的反问」，不会出现晚到答案串进下一次反问。
     */
    @Override
    public String waitForAnswer(long askId, long timeoutSec) {
        ArrayBlockingQueue<String> queue =
                pendingAnswers.computeIfAbsent(askId, k -> new ArrayBlockingQueue<>(1));
        try {
            return queue.poll(timeoutSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            pendingAnswers.remove(askId);
        }
    }

    /**
     * 用户作答入口（answer 端点调用）：向挂起中的队列投递答案。
     * 无挂起/投递失败（挂起已超时摘除）抛 IllegalStateException「当前没有等待中的反问」→ 端点 400。
     */
    public void answerAsk(long askId, String text) {
        ArrayBlockingQueue<String> queue = pendingAnswers.get(askId);
        if (queue == null || !queue.offer(text)) {
            throw new IllegalStateException("当前没有等待中的反问");
        }
    }

    /** 从工具入参取字符串（缺失/空返回 null，语义与 TicketSearchTool.strArg 一致） */
    private static String strArg(Map<String, Object> args, String key) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        String s = String.valueOf(args.get(key)).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private String traceJson(List<Map<String, Object>> trace) {
        try {
            return mapper.writeValueAsString(trace);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** note = 终止原因 + 防套取告警 */
    private static String note(String reason, List<String> alerts) {
        StringBuilder sb = new StringBuilder(reason);
        for (String alert : alerts) {
            sb.append('；').append(alert);
        }
        return sb.toString();
    }

    /** 审计描述：工具轨迹摘要 + 防套取告警（超 500 字截断） */
    private String auditSummary(int toolCalls, List<Map<String, Object>> trace,
                                List<String> alerts) {
        StringBuilder sb = new StringBuilder();
        if (toolCalls == 0) {
            sb.append("未调用工具");
        } else {
            sb.append("工具调用 ").append(toolCalls).append(" 次：");
            for (int i = 0; i < trace.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(trace.get(i).get("tool"));
            }
        }
        for (String alert : alerts) {
            sb.append('；').append(alert);
        }
        String s = sb.toString();
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    /** 单个工具的并发执行结果 */
    private static class ToolRun {
        final String result;
        final long elapsedMs;

        ToolRun(String result, long elapsedMs) {
            this.result = result;
            this.elapsedMs = elapsedMs;
        }
    }

    /**
     * 工具池任务：执行单个工具并发送 status 事件（工具完成后发，带工具名与耗时）。
     * 任何异常兜底为失败文本，不向 Future 外抛出。
     */
    private ToolRun runOneTool(String topic, String user, String credential, long sessionId,
                               String name, Map<String, Object> input) {
        long t0 = System.currentTimeMillis();
        String result;
        try {
            result = execTool(registry.get(name), name, user, credential, sessionId, input);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            result = "工具执行失败：" + msg;
        }
        long elapsed = System.currentTimeMillis() - t0;
        sseHub.publish(topic, "status", statusData(name, input, elapsed));
        return new ToolRun(result, elapsed);
    }

    /** 取 tool_use 块的 input（非 Map 时兜底空 map） */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolInput(Map<String, Object> toolUse) {
        Object inputObj = toolUse.get("input");
        return inputObj instanceof Map
                ? (Map<String, Object>) inputObj : new LinkedHashMap<String, Object>();
    }

    /**
     * 现读全局配置的思考预算（每轮现读，支持热更新）；
     * null 或小于 1024 不启用（照 AiGatewayClient.chat 重载里 thinkingBudget 的既有语义）。
     */
    private Map<String, Object> thinkingExtraBody() {
        Integer budget = globalConfigStore.get().getAiThinkingBudget();
        if (budget == null || budget < 1024) {
            return null;
        }
        Map<String, Object> thinking = new LinkedHashMap<>();
        thinking.put("type", "enabled");
        thinking.put("budget_tokens", budget);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("thinking", thinking);
        return extra;
    }

    /**
     * 单轮调用兜底：带 thinking 的轮若网关报错（部分模型/网关对 tool_use+thinking
     * 组合校验严格），去掉 thinking extraBody 原样重试一次，保证功能不回退。
     */
    private JsonNode chatRoundWithFallback(String user, String systemPrompt,
                                           List<Map<String, Object>> messages,
                                           List<Map<String, Object>> toolsDef,
                                           Map<String, Object> extraBody) {
        try {
            return extraBody == null
                    ? ai.chatRound(user, systemPrompt, messages, toolsDef, MAX_TOKENS)
                    : ai.chatRound(user, systemPrompt, messages, toolsDef, MAX_TOKENS, extraBody);
        } catch (Exception e) {
            if (extraBody == null) {
                throw e;
            }
            log.warn("智能支持带 thinking 的轮调用失败，去掉 thinking 重试一次：{}", e.getMessage());
            return ai.chatRound(user, systemPrompt, messages, toolsDef, MAX_TOKENS);
        }
    }

    private Map<String, Object> statusData(String name, Map<String, Object> input, long elapsedMs) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tool", name);
        d.put("input", input);
        d.put("elapsedMs", elapsedMs);
        return d;
    }

    private Map<String, Object> doneData(boolean ok, String reason) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("ok", ok);
        d.put("reason", reason);
        return d;
    }

    private static String truncate(String s, int limit) {
        return s.length() > limit ? s.substring(0, limit) + "…" : s;
    }
}
