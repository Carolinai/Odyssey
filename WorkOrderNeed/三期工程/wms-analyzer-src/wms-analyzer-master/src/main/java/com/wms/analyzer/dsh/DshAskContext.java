package com.wms.analyzer.dsh;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analyzer.service.ExtractionWatch;
import com.wms.analyzer.service.ToolContext;
import com.wms.analyzer.service.ToolService;
import com.wms.analyzer.web.SseSession;

/**
 * 一次提问在内核侧的全部上下文，以及<b>工具层准入</b>。
 *
 * <p><b>为什么准入落在这里。</b>内核不是我们写的：它明说自己<b>没有内置轮次预算</b>，ACP 也没有
 * "再给几轮"的旋钮。但它每一次工具调用都必须经过本服务暴露的 MCP 端点 —— 于是"轮次用完了"
 * "用户点了停止""工作副本被切走了"这三件事就从"循环条件"变成了"工具准入"：到点之后工具开始拒绝，
 * 并把原因当作工具结果交回给模型，模型据此收口。放在这个位置比在循环里判断更硬：
 * <ul>
 *   <li>轮次/时长：每个工具调用前都查一次，一轮里的多次调用也没有窗口。</li>
 *   <li>工作副本变动：同样没有窗口。</li>
 *   <li>收口：不需要额外补一轮"不带工具"的模型调用 —— 工具不可用本身就是收口信号。</li>
 * </ul>
 *
 * <p>另一个必须守住的边界：<b>工具结果原文绝不能进浏览器</b>。这里只往 SSE 发
 * {@code "返回 N 字符"} 这样的摘要。
 */
public class DshAskContext {

    private static final Logger log = LoggerFactory.getLogger(DshAskContext.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 工具调用在日志里单条摘要的长度上限（describe 会带文件路径/关键字等参数）。 */
    private static final int TRACE_ITEM_MAX = 160;

    /**
     * 推给浏览器的卡片里，单段文字的截断上限。
     *
     * <p>问题与选项都是模型生成的文本，页面上要原样展示 —— 所以先按"一行能读完"的量截一下，
     * 免得一次反问把 SSE 与页面的布局一起撑爆（真正的长内容该由模型写进回答里）。
     */
    private static final int QUESTION_TEXT_MAX = 2000;
    private static final int QUESTION_LABEL_MAX = 200;
    private static final int QUESTION_DESC_MAX = 500;

    private final String token;
    private final ToolContext tools;
    private final ToolService toolService;
    private final SseSession sse;
    private final ExtractionWatch extractionWatch;
    private final Long userId;
    private final long deadlineMs;
    /**
     * 反问之后最多等用户多久（毫秒）；{@code <= 0} = 不设这条时限。
     *
     * <p>它**不在** {@link #admission()} 里：那条判的是"还要不要给工具"，而这里是"还要不要等人"。
     * 详见 {@link #fetchAnswer}。
     */
    private final long answerWaitMs;
    private final Supplier<String> driftCheck;

    private final AtomicLong toolMs = new AtomicLong();
    private final AtomicInteger rounds = new AtomicInteger();
    private final List<String> trace = Collections.synchronizedList(new ArrayList<String>());

    private volatile boolean stopped;
    private volatile boolean timeUp;
    private volatile String abortedReason;
    private volatile boolean budgetNoticeSent;
    /** 到的是哪个上限；本分支只剩"时长"（卡死兜底）这一种，没到点就是 null。 */
    private volatile String pausedReason;

    /** 正在等用户作答的那一组问题；同一时刻最多一组（内核一次只问一组）。 */
    private final AtomicReference<PendingQuestion> pending = new AtomicReference<PendingQuestion>();

    public DshAskContext(String token, ToolContext tools, ToolService toolService, SseSession sse,
                         ExtractionWatch extractionWatch, Long userId, long budgetMs, long answerWaitMs,
                         Supplier<String> driftCheck) {
        this.token = token;
        this.tools = tools;
        this.toolService = toolService;
        this.sse = sse;
        this.extractionWatch = extractionWatch;
        this.userId = userId;
        this.deadlineMs = System.currentTimeMillis() + Math.max(1000L, budgetMs);
        this.answerWaitMs = answerWaitMs;
        this.driftCheck = driftCheck;
    }

    public String getToken() {
        return token;
    }

    /**
     * 这次提问的关联 id（日志用）。
     *
     * <p>MCP 工具调用走的是 Tomcat 线程，不在分析线程上，MDC 里没有这个 id；
     * {@code McpToolController} 拿它补绑一次，工具层的日志才能落到对应那次提问上。
     */
    public String getAskId() {
        return sse.getAskId();
    }

    /**
     * 这次提问是哪个账号发的（只读）。
     *
     * <p>给「在线用户」页判断"谁正在提问"用：{@code DshAskRegistry} 只按一次性令牌与内核会话号
     * 索引上下文，要按人聚合就只能回到这里取。它不参与任何权限判断 —— 令牌那条路仍然是
     * "拿不到用户、角色、别的项目"。
     */
    public Long getUserId() {
        return userId;
    }

    // ------------------------------------------------------------------ 引擎回报的进度

    /**
     * 内核又产出了一条助手消息，也就是又花掉了一轮。
     *
     * <p>由 {@code DshAgentEngine} 在收到新的 {@code messageId} 时调用 —— 一轮里可能推很多个内容块，
     * 那些属于同一条消息、算同一轮，所以按 messageId 去重。
     */
    public void countRound() {
        rounds.incrementAndGet();
    }

    /**
     * 由看门线程标记"用户点了停止"。
     *
     * <p>为什么不由 {@link #admission()} 一个人负责：那个只在模型调用工具时才会跑到。
     * 用户在模型"正在思考、还没决定调什么工具"的时候点停止，就没人记这一笔了。
     */
    public void markStopped() {
        this.stopped = true;
    }

    /** 由看门线程标记"时长预算到点，已经请求取消"。 */
    public void markTimeUp() {
        this.timeUp = true;
        // 看门线程到的是总时长（模型正闷头思考、一直没调工具时只有它能发现），
        // 不补这一笔的话收尾文案会把原因说成别的，用户就没法判断该不该点「继续查」。
        if (this.pausedReason == null) {
            this.pausedReason = "时长";
        }
    }

    public int getRounds() {
        return rounds.get();
    }

    public long getToolMs() {
        return toolMs.get();
    }

    public List<String> getTrace() {
        return trace;
    }

    public boolean isStopped() {
        return stopped;
    }

    public boolean isTimeUp() {
        return timeUp;
    }

    public String getAbortedReason() {
        return abortedReason;
    }

    /** 到的是哪个上限（轮数 / 时长 / 检索次数）；没到点返回 null。 */
    public String getPausedReason() {
        return pausedReason;
    }

    // ------------------------------------------------------------------ 工具准入

    /**
     * 执行一次工具调用。
     *
     * <p>"别再检索了"这类拒绝（用户停止、轮次或时长的预算到点）以<b>工具结果</b>的形式返回，
     * 不抛异常：我们没法给内核一个"这一轮作废"的信号，但可以让它拿不到新证据，它自然会用已有证据作答。
     *
     * <p>两类情况例外，它们是致命的、直接抛出以中止整轮：页面连接已断开（答案没人看），
     * 以及工作副本已被切走（已读到的证据不再可信）。
     */
    public String execute(String toolName, String argumentsJson) {
        String refusal;
        try {
            refusal = admission();
        } catch (DshException e) {
            // 记下"是哪次工具调用踩到了中止条件"：异常本身只说中止原因（页面断了/工作副本被切走），
            // 不说明模型当时正要调什么 —— 而"读到哪一步被掐"往往才是排查的关键
            log.warn("工具 {} 被拒绝，本次分析中止：{}", toolName, e.getMessage());
            throw e;
        }
        if (refusal != null) {
            return refusal;
        }
        long started = System.currentTimeMillis();
        String result;
        try {
            result = toolService.execute(toolName, argumentsJson, tools);
        } catch (RuntimeException e) {
            // ToolService.execute 自己保证不抛；这里是双保险，绝不让异常冒到内核那边变成协议错误
            log.warn("工具 {} 执行时抛出异常：{}", toolName, e.toString());
            result = "错误：工具执行失败（" + e.getMessage() + "）";
        }
        long cost = System.currentTimeMillis() - started;

        toolMs.addAndGet(cost);
        if (result == null) {
            result = "";
        }

        String describe = toolService.describe(toolName, argumentsJson);
        // 格式固定为「工具名 + 两个空格 + (耗时ms)」：审计轨迹与统计的历史数据按它比对，不要改
        trace.add(describe + "  (" + cost + "ms)");

        String readTarget = toolService.readFileTarget(toolName, argumentsJson);
        if (readTarget != null) {
            try {
                extractionWatch.onReadFile(userId, readTarget);
            } catch (RuntimeException e) {
                log.warn("记读文件痕迹失败（已忽略）：{}", e.toString());
            }
        }

        // 只发摘要，工具结果原文永远不出这一层
        sse.tool(toolName, describe, Math.max(1, rounds.get()), cost, "返回 " + result.length() + " 字符");
        // 每次工具调用都在服务端留一行：正常提问里它是"模型读了什么"的现场，
        // 失败/中止的提问里它是唯一的工具轨迹 —— 审计里失败记录的工具次数与轨迹是空的
        // （那两个字段只在成功路径上赋值）。要看更细的参数就打 DEBUG。
        log.info("工具调用：{}（{} ms、返回 {} 字符）", brief(describe), cost, result.length());
        log.debug("工具调用参数：{} → {}", toolName, brief(argumentsJson));
        return result;
    }

    /** 日志里的一行摘要：把换行压掉并截断，别让一条工具轨迹把日志行撑成好几屏。 */
    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replace("\r", " ").replace("\n", " ").trim();
        return one.length() <= TRACE_ITEM_MAX ? one : one.substring(0, TRACE_ITEM_MAX) + "…";
    }

    /**
     * 放行返回 null，拒绝返回一段给模型看的话；两类致命情况直接抛出。
     *
     * <p>顺序是有讲究的：先看连接还在不在。注意"断线"不再等于立刻中止 —— 浏览器那一侧断了之后
     * 还有一段宽限期（{@code app.ai.disconnect-grace-seconds}，判据在
     * {@link com.wms.analyzer.web.SseSession#shouldAbortBecauseClosed()}）：这段时间里工具照常放行，
     * 让这一轮把答案跑完、落进会话，用户刷新还看得到；宽限期内只是不再往页面推东西。
     * 再看工作副本有没有被切走（这是"证据已经不可信"，比什么都严重），最后才看用户停止与卡死兜底。
     *
     * <p><b>本分支没有检索预算</b>：轮数交给模型自己判断，所以这里没有"轮数 / 检索次数"那两道闸。
     * 剩下那条时长是"卡死兜底"（{@code app.ai.safety-timeout-seconds}），不是产品判断 ——
     * 内核或上游卡住了，总得有人把这一轮掐掉，否则这次提问会一直挂着。
     */
    private synchronized String admission() {
        if (sse.shouldAbortBecauseClosed()) {
            throw new DshException("页面连接已关闭，分析中止");
        }
        if (driftCheck != null) {
            String drift = driftCheck.get();
            if (drift != null) {
                abortedReason = drift;
                // 工作副本已经不是这次分析读的那个了，后面的证据全部不可信，直接掐断这一轮
                throw new DshException(drift);
            }
        }
        if (sse.isStopRequested()) {
            stopped = true;
            return stopNotice();
        }
        if (deadlineMs - System.currentTimeMillis() <= 0) {
            timeUp = true;
            return budgetNotice("时长");
        }
        return null;
    }

    private String stopNotice() {
        return "（系统提示：用户已停止本次检索，不再提供新的工具调用。"
                + "请立刻用已经拿到的证据给出结论，并说明哪些部分没有查到。）";
    }

    private String budgetNotice(String what) {
        // 这里是"到此暂停"而不是"到此为止"：模型拿不到新工具了，但它说出来的"还差什么"
        // 正是用户点「继续查」之后最需要的那句话，所以文案明确要它写出来。
        // 本分支没有按档位给的预算，所以不提"哪一档"，只说兜底到点了。
        pausedReason = what;
        return "（系统提示：本次检索的" + what + "兜底上限已经到点，本次检索到此暂停，不再提供新的工具调用。"
                + "请立刻用已经拿到的证据给出结论，并说明哪些部分没有查到、还差什么。）";
    }

    /**
     * "等作答超时"时交回内核的答复。
     *
     * <p>形状与 {@link #stopNotice()} 一样，但得说清是"没人回答"而不是"用户叫停"：模型据此写出的
     * 结论里应当把"需要你自己确认的那部分"点出来，而不是以为用户说了"不用查了"。
     */
    private String answerWaitNotice() {
        return "（系统提示：向你提问之后等了很久都没有等到回答，本次反问作废、不再等待。"
                + "请立刻用已经拿到的证据给出结论，并把需要用户自己确认的那部分明确写出来。）";
    }

    /** 预算用尽后要不要往回答末尾补一句说明；只补一次。 */
    public boolean consumeBudgetNoticeSlot() {
        synchronized (this) {
            if (budgetNoticeSent) {
                return false;
            }
            budgetNoticeSent = true;
            return true;
        }
    }

    // ------------------------------------------------------------------ 反问用户

    /**
     * 一次"等着人回答"的挂起。
     *
     * <p>{@link #id} 是给前端用的取件号：作答端点按它找回这次提问 ——
     * 浏览器手上只有这个号，既不需要知道内核会话号，也拿不到 MCP 的一次性令牌。
     */
    private static final class PendingQuestion {

        private final String id;
        /** 挂起时那一次的请求原文：用来认出"这是同一个问题的又一次轮询"还是"模型又问了别的"。 */
        private final String payload;
        /** 卡片推出去的时刻：{@link #answerWaitMs} 那条"等作答"时限从这里算起。 */
        private final long askedAt = System.currentTimeMillis();
        private final List<String> questionIds = new ArrayList<String>();
        private final AtomicReference<String> answer = new AtomicReference<String>();

        PendingQuestion(String id, String payload) {
            this.id = id;
            this.payload = payload;
        }
    }

    /**
     * 取一次反问的结果：没有在等作答就先把问题挂上、推到页面，然后<b>立刻返回</b>。
     *
     * <p><b>为什么不在这里阻塞等人</b>：等人的是内核那边那次工具调用（它本来就设计成"暂停等人回答"），
     * 平台这边没有必要也占一个线程 —— 内核侧桥插件会带着同一份请求反复来问，答复一到就取走。
     * 两个实际理由：一是 Tomcat 线程不该为"人去吃个饭"这种时长停在那里；
     * 二是 Node 的 {@code fetch} 默认有 300 秒的响应超时，平台真挂上几分钟，
     * 用户答了也会变成一次工具报错（这一条是踩得到的坑，不是理论风险）。
     *
     * <p>收口仍然走 {@link #admission()} 那一套（与工具准入同一个判断点）：页面断开 / 工作副本漂移
     * 直接抛错中止；用户停止 / 兜底到点则把那段"别再查了"原样当成答复交回内核，让它收口。
     *
     * @param questionsJson 内核侧桥插件转来的请求原文（{@code {"sessionId":…,"questions":[…]}}）
     * @return 已经能给出的答复 JSON；<b>还在等就返回 null</b>（调用方过一会儿再来取）
     */
    public String fetchAnswer(String questionsJson) {
        PendingQuestion question = pending.get();
        if (question != null && !question.payload.equals(questionsJson)) {
            // 同一个会话上又来了一组**不一样**的问题：上一次还没人答。
            // 不能让它共用上一次的答复（那会把 A 的答案当成 B 的），也不能把后问的丢掉不说
            log.warn("上一次反问还没有作答，内核又问了另一组问题（{} 条），已让它先继续",
                    parseQuestions(questionsJson).size());
            return unanswered(questionIdsOf(questionsJson),
                    "（系统提示：上一个问题还没有作答，请不要重复提问，直接用已有信息继续。）");
        }
        if (question == null) {
            // 挂之前先判一次收口：这里可能抛（页面断开 / 工作副本漂移），也可能已经有结论
            // （用户停止 / 兜底到点）—— 两种都早于"要不要给人看这张卡片"，
            // 别推一张马上就作废的卡片出去
            String refusal = admission();
            if (refusal != null) {
                return unanswered(questionIdsOf(questionsJson), refusal);
            }
            List<JsonNode> questions = parseQuestions(questionsJson);
            if (questions.isEmpty()) {
                // 内核不该问一个空问题（seam 自己也会用 EMPTY_QUESTIONS 拒掉）。
                // 这里必须给答复而不是"继续等"：等下去就是挂到插件时限为止
                return unanswered(Collections.<String>emptyList(),
                        "（系统提示：这次反问没有可作答的问题，请直接继续。）");
            }
            if (register(questionsJson, questions) == null) {
                return null;   // 极小的竞态：别的线程刚挂上一组，下一轮再来
            }
            return null;       // 卡片刚推出去，当然还没人答
        }

        String answer = question.answer.get();
        if (answer != null) {
            // 交付即摘牌：插件拿走答复就不再来了；这也让"模型接着又问一个"能重新挂一组
            pending.compareAndSet(question, null);
            log.info("用户已作答，本次反问结束（取件号 {}）", question.id);
            return answer;
        }
        // 每轮取件都判一次：这就是"等作答"期间唯一的收口点。
        // 抛：页面连接已关闭且宽限期已过 / 工作副本已被切走（与工具准入同一优先级）
        String refusal = admission();
        if (refusal != null) {
            pending.compareAndSet(question, null);
            log.info("等作答期间被收口（取件号 {}），按未作答答复内核", question.id);
            return unanswered(question.questionIds, refusal);
        }
        // "等作答"自己还有一条时限：反问期间没有工具在跑，admission() 只管"还给不给工具"、
        // 管不到"还等不等得到人" —— 实测有过一次没人回答的反问把整轮干等了 32 分钟，
        // 直到页面那侧连接断开、宽限期过完才被看门线程中止，白占着一个内核会话。
        // 到点不是失败：把"问不到人"当成答复交回内核，让它用已经读到的证据收口（答案照常落库、照常可续查）。
        if (answerWaitMs > 0 && System.currentTimeMillis() - question.askedAt >= answerWaitMs) {
            pending.compareAndSet(question, null);
            log.info("等作答超过 {} 秒（取件号 {}），按未作答答复内核",
                    answerWaitMs / 1000, question.id);
            sse.status("等你回答已经超过 " + (answerWaitMs / 60000) + " 分钟，先按现有信息收口了");
            return unanswered(question.questionIds, answerWaitNotice());
        }
        return null;
    }

    /** 把一组问题挂上并推到页面；已经有别的挂着（极小竞态）就返回 null。 */
    private PendingQuestion register(String questionsJson, List<JsonNode> questions) {
        PendingQuestion created = new PendingQuestion(
                UUID.randomUUID().toString().replace("-", ""), questionsJson);
        for (JsonNode q : questions) {
            created.questionIds.add(text(q, "id"));
        }
        if (!pending.compareAndSet(null, created)) {
            return null;
        }
        sse.question(questionEvent(created.id, questions));
        log.info("内核反问用户：{} 条问题，已推到页面等作答（取件号 {}）", questions.size(), created.id);
        return created;
    }

    /**
     * 收下一次作答（由 {@code AskController} 的作答端点调用）。
     *
     * @param fromUserId 提交作答的账号；与这次提问的账号不一致时不收（只有本人能回答自己的提问）
     * @return true 表示这次作答被收下了；false 说明取件号不对、已经过期，或不是本人的提问
     */
    public boolean answerQuestion(String questionId, Long fromUserId, String answersJson) {
        PendingQuestion question = pending.get();
        if (question == null || !question.id.equals(questionId)) {
            return false;
        }
        if (fromUserId != null && userId != null && !userId.equals(fromUserId)) {
            log.warn("账号 {} 试图回答账号 {} 的提问（取件号 {}），已拒绝",
                    fromUserId, userId, questionId);
            return false;
        }
        return question.answer.compareAndSet(null, answersJson);
    }

    /** 正在等作答的那个取件号；没有在等就返回 null。 */
    public String getPendingQuestionId() {
        PendingQuestion question = pending.get();
        return question == null ? null : question.id;
    }

    private static List<JsonNode> parseQuestions(String questionsJson) {
        List<JsonNode> questions = new ArrayList<JsonNode>();
        if (questionsJson == null || questionsJson.trim().isEmpty()) {
            return questions;
        }
        try {
            JsonNode root = MAPPER.readTree(questionsJson);
            JsonNode array = root == null ? null : root.get("questions");
            if (array != null && array.isArray()) {
                for (JsonNode q : array) {
                    if (q != null && q.isObject()) {
                        questions.add(q);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("反问的问题原文不是合法 JSON（{}），按没有可作答的问题处理", e.getMessage());
        }
        return questions;
    }

    private static List<String> questionIdsOf(String questionsJson) {
        List<String> ids = new ArrayList<String>();
        for (JsonNode q : parseQuestions(questionsJson)) {
            ids.add(text(q, "id"));
        }
        return ids;
    }

    /**
     * 推给浏览器的那一个 SSE 事件的内容。
     *
     * <p>只挑出页面真正要用的字段（问题、标题、选项标签与说明、是否多选），<b>不透传模型给的整个对象</b>：
     * 那是个 additionalProperties 自由的 schema，模型可以往里塞任意东西，而这一份是要进浏览器的。
     */
    private static Map<String, Object> questionEvent(String questionId, List<JsonNode> questions) {
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (JsonNode q : questions) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", text(q, "id"));
            item.put("question", cut(text(q, "question"), QUESTION_TEXT_MAX));
            String header = text(q, "header");
            if (header != null) {
                item.put("header", cut(header, QUESTION_LABEL_MAX));
            }
            JsonNode options = q.get("options");
            if (options != null && options.isArray()) {
                List<Map<String, Object>> opts = new ArrayList<Map<String, Object>>();
                for (JsonNode o : options) {
                    if (o == null || !o.isObject()) {
                        continue;
                    }
                    String label = text(o, "label");
                    if (label == null || label.isEmpty()) {
                        continue;
                    }
                    Map<String, Object> opt = new LinkedHashMap<String, Object>();
                    opt.put("label", cut(label, QUESTION_LABEL_MAX));
                    String description = text(o, "description");
                    if (description != null) {
                        opt.put("description", cut(description, QUESTION_DESC_MAX));
                    }
                    opts.add(opt);
                }
                if (!opts.isEmpty()) {
                    item.put("options", opts);
                }
            }
            item.put("multiSelect", q.path("multiSelect").asBoolean(false));
            items.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("id", questionId);
        data.put("questions", items);
        return data;
    }

    /**
     * "没人回答"时交回内核的答复。
     *
     * <p>和工具准入一样：这类结论以<b>答复</b>的形式回去，不抛异常 —— 内核拿到它就知道
     * "问不到人，用已有信息继续"，而不是把整轮提问当成失败。
     */
    private static String unanswered(List<String> questionIds, String notice) {
        List<Map<String, Object>> answers = new ArrayList<Map<String, Object>>();
        for (String id : questionIds) {
            Map<String, Object> answer = new LinkedHashMap<String, Object>();
            answer.put("id", id == null ? "" : id);
            answer.put("selected", new ArrayList<String>());
            answer.put("custom", notice);
            answers.add(answer);
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("answers", answers);
        try {
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            // 走到这里说明上面那份结构序列化不了，属于代码问题；给一个合法的最小答复兜底
            log.warn("拼答复 JSON 失败：{}", e.getMessage());
            return "{\"answers\":[]}";
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
