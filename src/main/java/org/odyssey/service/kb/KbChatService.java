package org.odyssey.service.kb;

import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.store.kb.KbChatMessage;
import org.odyssey.store.kb.KbUsageLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 知识库问答编排服务（AI 知识库 B2 Task 12）：会话归属校验 → 检索 → 组装提示词
 * → AI 网关流式生成（逐 delta 透传）→ 引用回填 → usage_log 与消息落库。
 *
 * <p>口径（Task 12 继承契约，PRD 5.4/5.5）：
 * <ul>
 *   <li>会话归属：会话不存在或非本人会话直接抛异常（403 语义 {@link AccessDeniedException}），
 *       不发起任何 AI/检索调用；</li>
 *   <li>拒答：检索 hits 为空时<b>不调用生成模型</b>，onDelta 直接回调固定拒答文案
 *       {@link #REFUSE_TEXT}，citations 为空、result_type=refused；</li>
 *   <li>提示词硬约束（中文，防幻觉）：只允许依据给定片段回答；片段中没有的信息必须
 *       回答「资料中未提及」；禁止输出片段外的数值与条款编号；</li>
 *   <li>多轮历史裁剪：历史仅保留 user 问题与 assistant 答案正文（<b>不含片段原文</b>），
 *       最近 {@link #HISTORY_ROUNDS} 轮，防 token 爆炸；</li>
 *   <li>引用回填：citations 来自检索结果而非模型输出解析；结构 PRD 5.4
 *       {doc_id, file_name, locator, text_snippet, source_kind:"document"}（snake_case 键）；
 *       简单策略 = 全部 hits 作为 citations；</li>
 *   <li>usage_log：问答同链路落库（answered/refused/error），cited_doc_ids=hits 的 docId
 *       去重，duration_ms=端到端耗时，model_used=odyssey.kb.chat-model 配置值；</li>
 *   <li>消息落库：user 问题 + assistant 回答（citations JSON）在问答完成后一次性落库；</li>
 *   <li>异常路径：生成模型异常（{@link AiGatewayClient.AiCallException} 等）→ onDelta 回调
 *       {@link #ERROR_TEXT} + result_type=error 的 usage_log，不落消息（部分内容已流出，
 *       不留半截对话）。</li>
 * </ul>
 *
 * <p>依赖全部经打桩薄接口注入（Searcher/ChatStreamer/ConversationDao/MessageDao/UsageDao），
 * 生产构造包装真实 Bean，测试构造注入桩。
 */
@Service
public class KbChatService {

    private static final Logger log = LoggerFactory.getLogger(KbChatService.class);

    /** 固定拒答文案（检索无命中，不调用生成模型） */
    public static final String REFUSE_TEXT = "知识库中未找到相关内容，建议换个说法或确认资料是否已上传";
    /** 固定错误文案（生成模型异常等） */
    public static final String ERROR_TEXT = "模型服务暂不可用，请稍后重试";

    /** 答案生成 max_tokens（流式单轮上限） */
    static final int ANSWER_MAX_TOKENS = 2048;
    /** 多轮历史保留轮数（最近 6 轮） */
    static final int HISTORY_ROUNDS = 6;
    /** citation text_snippet 截取长度（字符） */
    static final int SNIPPET_MAX_CHARS = 120;

    /** 系统提示词：仅依据片段回答的硬约束（防幻觉，PRD 拒答边界） */
    static final String SYSTEM_PROMPT = "你是一名企业知识库问答助手，必须严格遵守以下规则：\n"
            + "1. 只允许依据用户消息中给出的知识库片段回答问题，禁止使用片段之外的任何知识；\n"
            + "2. 片段中没有的信息，必须回答「资料中未提及」，禁止编造；\n"
            + "3. 禁止输出片段之外的数值与条款编号；\n"
            + "4. 用中文简明作答，可直接引用片段中的原文表述。";

    // ========== 打桩薄接口 ==========

    /** 检索通道打桩接口：包装 {@link KbSearchService#search} */
    @FunctionalInterface
    public interface Searcher {
        KbSearchService.SearchResult search(String question, String scopeFolderId);
    }

    /** 流式生成通道打桩接口：包装 {@link AiGatewayClient#streamChat}
     *  （onDelta 参数为 deltaType 与正文片段，仅 text_delta 会回调） */
    @FunctionalInterface
    public interface ChatStreamer {
        String streamChat(String model, String system, String userText,
                          List<AiGatewayClient.AiImage> images, int maxTokens,
                          java.util.function.BiConsumer<String, String> onDelta);
    }

    /** 会话存储打桩接口：包装 {@link org.odyssey.store.kb.KbConversationStore}（get/touch） */
    public interface ConversationDao {
        Map<String, Object> get(String conversationId);

        void touch(String conversationId);
    }

    /** 消息存储打桩接口：包装 {@link org.odyssey.store.kb.KbMessageStore}
     *  （append 落库 / listByConversation 读多轮历史） */
    public interface MessageDao {
        void append(String conversationId, List<KbChatMessage> messages);

        List<Map<String, Object>> listByConversation(String conversationId);
    }

    /** 使用记录打桩接口：包装 {@link org.odyssey.store.kb.KbUsageLogStore#append} */
    @FunctionalInterface
    public interface UsageDao {
        boolean append(KbUsageLog logRow);
    }

    // ========== 值对象 ==========

    /** 非本人会话（403 语义）：归属校验失败时抛出，接口层转 HTTP 403 */
    public static class AccessDeniedException extends RuntimeException {
        public AccessDeniedException(String message) {
            super(message);
        }
    }

    /** 一次问答的入参上下文 */
    public static class ChatContext {
        /** 提问人账号 */
        public final String userId;
        /** 会话 id */
        public final String conversationId;
        /** 检索范围：固定标识 "ALL" = 全部知识库，其余为 folder_id */
        public final String scopeFolderId;
        /** 用户问题 */
        public final String question;

        public ChatContext(String userId, String conversationId, String scopeFolderId, String question) {
            this.userId = userId;
            this.conversationId = conversationId;
            this.scopeFolderId = scopeFolderId;
            this.question = question;
        }
    }

    /** 一次问答的出参：完整回答 + 引用 + 使用记录（result_type 见 {@link KbUsageLog} 常量） */
    public static class ChatResult {
        /** 完整回答正文（拒答/错误时为对应固定文案） */
        public final String answer;
        /** 引用出处集合（元素为 snake_case 键 Map；拒答/错误为空集合） */
        public final List<Object> citations;
        /** 已落库的使用记录 */
        public final KbUsageLog usageLog;
        /** answered / refused / error */
        public final String resultType;

        public ChatResult(String answer, List<Object> citations, KbUsageLog usageLog, String resultType) {
            this.answer = answer;
            this.citations = citations;
            this.usageLog = usageLog;
            this.resultType = resultType;
        }
    }

    // ========== 依赖 ==========

    private final Searcher searcher;
    private final ChatStreamer streamer;
    private final ConversationDao conversationDao;
    private final MessageDao messageDao;
    private final UsageDao usageDao;
    /** 问答生成模型（odyssey.kb.chat-model，默认 gpt-6.3-astra） */
    private final String chatModel;

    /** 生产构造：包装真实 Bean，模型名取 odyssey.kb.chat-model */
    @Autowired
    public KbChatService(KbSearchService searchService, AiGatewayClient aiGatewayClient,
                         org.odyssey.store.kb.KbConversationStore conversationStore,
                         org.odyssey.store.kb.KbMessageStore messageStore,
                         org.odyssey.store.kb.KbUsageLogStore usageLogStore,
                         OdysseyProperties properties) {
        this(searchService::search,
                aiGatewayClient::streamChat,
                new ConversationDao() {
                    @Override
                    public Map<String, Object> get(String conversationId) {
                        return conversationStore.get(conversationId);
                    }

                    @Override
                    public void touch(String conversationId) {
                        conversationStore.touch(conversationId);
                    }
                },
                new MessageDao() {
                    @Override
                    public void append(String conversationId, List<KbChatMessage> messages) {
                        messageStore.append(conversationId, messages);
                    }

                    @Override
                    public List<Map<String, Object>> listByConversation(String conversationId) {
                        return messageStore.listByConversation(conversationId);
                    }
                },
                usageLogStore::append,
                properties.getKb().getChatModel());
    }

    /** 打桩构造（包级私有）：测试注入桩与模型名 */
    KbChatService(Searcher searcher, ChatStreamer streamer, ConversationDao conversationDao,
                  MessageDao messageDao, UsageDao usageDao, String chatModel) {
        this.searcher = searcher;
        this.streamer = streamer;
        this.conversationDao = conversationDao;
        this.messageDao = messageDao;
        this.usageDao = usageDao;
        this.chatModel = chatModel;
    }

    // ========== 问答编排 ==========

    /**
     * 流式问答：见类注释流程 ①-⑦。
     *
     * @param ctx     问答上下文（提问人/会话/范围/问题）
     * @param onDelta 正文增量回调（仅回答正文，拒答/错误文案也经此回调；可为 null）
     * @return 回答正文 + 引用 + 已落库 usage_log
     * @throws IllegalArgumentException 会话不存在或入参缺失
     * @throws AccessDeniedException    非本人会话（403 语义，不发起任何 AI/检索调用）
     */
    public ChatResult chatStream(ChatContext ctx, Consumer<String> onDelta) {
        if (ctx == null || ctx.userId == null || ctx.userId.trim().isEmpty()) {
            throw new IllegalArgumentException("提问人不能为空");
        }
        if (ctx.conversationId == null || ctx.conversationId.trim().isEmpty()) {
            throw new IllegalArgumentException("会话 id 不能为空");
        }
        if (ctx.question == null || ctx.question.trim().isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        // ① 会话校验归属（403 语义）：任何 AI/检索调用之前
        Map<String, Object> conv = conversationDao.get(ctx.conversationId);
        if (conv == null) {
            throw new IllegalArgumentException("会话不存在：" + ctx.conversationId);
        }
        if (!ctx.userId.equals(conv.get("ownerId"))) {
            throw new AccessDeniedException("无权访问他人会话：" + ctx.conversationId);
        }
        long start = System.currentTimeMillis();
        conversationDao.touch(ctx.conversationId);
        // 多轮历史在 try 前初始化、try 内赋值：error 路径也能按真实历史判 is_new_conversation
        //（首条提问即失败时 usage 仍记「新会话」，PRD 5.5 会话次数不少计）
        List<Map<String, Object>> history = new ArrayList<>();
        try {
            // ② 检索（embed 重试耗尽/Qdrant 失败在此抛出，走 error 路径）
            history = messageDao.listByConversation(ctx.conversationId);
            KbSearchService.SearchResult result = searcher.search(ctx.question, ctx.scopeFolderId);
            // ③ hits 空 → 拒答：不调用生成模型，固定文案 + refused
            if (result.getHits().isEmpty()) {
                notifyDelta(onDelta, REFUSE_TEXT);
                KbUsageLog usage = buildUsageLog(ctx, KbUsageLog.RESULT_REFUSED,
                        new ArrayList<String>(), start, history.isEmpty());
                usageDao.append(usage);
                // ⑦ 消息落库（失败只记日志，不进入外层 catch——避免同问题双条 usage）
                saveMessagesQuietly(ctx, REFUSE_TEXT, new ArrayList<>());
                return new ChatResult(REFUSE_TEXT, new ArrayList<>(), usage, KbUsageLog.RESULT_REFUSED);
            }
            // ④ 组装提示词（system 硬约束 + 片段列表 + 最近 6 轮历史正文 + 问题）→ 流式生成
            String userPrompt = buildUserPrompt(result.getHits(), history, ctx.question);
            String answer = streamer.streamChat(chatModel, SYSTEM_PROMPT, userPrompt, null,
                    ANSWER_MAX_TOKENS, (deltaType, delta) -> {
                        // 仅正文片段透传给上层（thinking 增量已在网关客户端过滤，双保险）
                        if ("text".equals(deltaType)) {
                            notifyDelta(onDelta, delta);
                        }
                    });
            // ⑤ 引用回填：全部 hits 作为 citations（引用来自检索结果，而非模型输出解析）
            List<Object> citations = buildCitations(result.getHits());
            // ⑥ usage_log 落库（answered；cited_doc_ids=hits docId 去重）
            KbUsageLog usage = buildUsageLog(ctx, KbUsageLog.RESULT_ANSWERED,
                    dedupDocIds(result.getHits()), start, history.isEmpty());
            usageDao.append(usage);
            // ⑦ 消息落库（失败只记日志，回答与 usage 已成立，不补落 error usage）
            saveMessagesQuietly(ctx, answer, citations);
            return new ChatResult(answer, citations, usage, KbUsageLog.RESULT_ANSWERED);
        } catch (RuntimeException e) {
            // 异常路径（检索/生成阶段）：错误文案经 onDelta 通知 + usage_log 落 error
            //（消息落库已隔离在 saveMessagesQuietly，不会走到这里造成同问题双条 usage）
            return finishError(ctx, onDelta, start, history, e);
        }
    }

    /**
     * error 收尾（检索/生成阶段失败的统一出口）：错误文案经 onDelta 通知 +
     * usage_log 落 error（is_new_conversation 按真实历史判定），消息不落（避免半截对话）。
     */
    private ChatResult finishError(ChatContext ctx, Consumer<String> onDelta, long start,
                                   List<Map<String, Object>> history, RuntimeException e) {
        log.error("知识库问答失败：conversation={}，question={}", ctx.conversationId,
                ctx.question, e);
        notifyDelta(onDelta, ERROR_TEXT);
        KbUsageLog usage = buildUsageLog(ctx, KbUsageLog.RESULT_ERROR,
                new ArrayList<String>(), start, history.isEmpty());
        usageDao.append(usage);
        return new ChatResult(ERROR_TEXT, new ArrayList<>(), usage, KbUsageLog.RESULT_ERROR);
    }

    // ========== 内部 ==========

    /** 安全回调：onDelta 可为 null */
    private static void notifyDelta(Consumer<String> onDelta, String text) {
        if (onDelta != null && text != null) {
            onDelta.accept(text);
        }
    }

    /**
     * 组装用户提示词：片段列表（【片段k】正文 + 文档/位置）+ 最近 6 轮历史问答正文
     * （仅 user 问题与 assistant 答案，不含片段原文）+ 本次问题。
     */
    static String buildUserPrompt(List<KbSearchService.Hit> hits,
                                  List<Map<String, Object>> history, String question) {
        StringBuilder sb = new StringBuilder();
        sb.append("以下是检索到的知识库片段：\n");
        for (int i = 0; i < hits.size(); i++) {
            KbSearchService.Hit hit = hits.get(i);
            sb.append("【片段").append(i + 1).append("】");
            List<String> meta = new ArrayList<>();
            if (hit.fileName != null) {
                meta.add("文档：" + hit.fileName);
            }
            if (hit.locator != null && !hit.locator.isEmpty()) {
                meta.add("位置：" + hit.locator);
            }
            if (!meta.isEmpty()) {
                sb.append("（").append(String.join("，", meta)).append("）");
            }
            sb.append("\n").append(hit.text == null ? "" : hit.text).append("\n\n");
        }
        List<Map<String, Object>> trimmed = trimHistory(history);
        if (!trimmed.isEmpty()) {
            sb.append("—— 历史问答（仅上下文参考）——\n");
            for (Map<String, Object> m : trimmed) {
                boolean isUser = KbChatMessage.ROLE_USER.equals(m.get("role"));
                sb.append(isUser ? "用户：" : "助手：").append(m.get("content")).append("\n");
            }
            sb.append("\n");
        }
        sb.append("—— 本次问题 ——\n").append(question);
        return sb.toString();
    }

    /**
     * 多轮历史裁剪：仅保留 user 问题与 assistant 答案正文（片段原文在助手正文之外，
     * 不入库），按插入顺序取最近 {@link #HISTORY_ROUNDS} 轮（2*轮数 条）。
     */
    static List<Map<String, Object>> trimHistory(List<Map<String, Object>> history) {
        List<Map<String, Object>> dialog = new ArrayList<>();
        if (history != null) {
            for (Map<String, Object> m : history) {
                Object role = m.get("role");
                if (KbChatMessage.ROLE_USER.equals(role) || KbChatMessage.ROLE_ASSISTANT.equals(role)) {
                    dialog.add(m);
                }
            }
        }
        int keep = HISTORY_ROUNDS * 2;
        return dialog.size() <= keep ? dialog : dialog.subList(dialog.size() - keep, dialog.size());
    }

    /** 引用回填：全部 hits → PRD 5.4 snake_case 结构（source_kind 固定 document） */
    static List<Object> buildCitations(List<KbSearchService.Hit> hits) {
        List<Object> citations = new ArrayList<>();
        for (KbSearchService.Hit hit : hits) {
            Map<String, Object> citation = new LinkedHashMap<>();
            citation.put("doc_id", hit.docId);
            citation.put("file_name", hit.fileName);
            citation.put("locator", hit.locator);
            citation.put("text_snippet", snippet(hit.text));
            citation.put("source_kind", "document");
            citations.add(citation);
        }
        return citations;
    }

    /** 片段摘要：去首尾空白后按 SNIPPET_MAX_CHARS 截断 */
    static String snippet(String text) {
        String s = text == null ? "" : text.trim();
        return s.length() <= SNIPPET_MAX_CHARS ? s : s.substring(0, SNIPPET_MAX_CHARS) + "…";
    }

    /** hits 的 docId 去重（保持命中顺序；null 跳过） */
    static List<String> dedupDocIds(List<KbSearchService.Hit> hits) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (KbSearchService.Hit hit : hits) {
            if (hit.docId != null) {
                set.add(hit.docId);
            }
        }
        return new ArrayList<>(set);
    }

    /** usage_log 行组装（PRD 5.5）：log_id 调用方生成 UUID，幂等去重键 */
    private KbUsageLog buildUsageLog(ChatContext ctx, String resultType, List<String> citedDocIds,
                                     long start, boolean newConversation) {
        KbUsageLog usage = new KbUsageLog();
        usage.setLogId(java.util.UUID.randomUUID().toString());
        usage.setUserId(ctx.userId);
        LocalDateTime now = LocalDateTime.now();
        usage.setAskAt(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(now));
        usage.setStatDate(DateTimeFormatter.ofPattern("yyyy-MM-dd").format(now));
        usage.setConversationId(ctx.conversationId);
        usage.setNewConversation(newConversation);
        usage.setScopeFolderId(ctx.scopeFolderId);
        usage.setResultType(resultType);
        usage.setCitedDocIds(citedDocIds);
        usage.setModelUsed(chatModel);
        usage.setHasImage(false);
        usage.setSkillUsed(false);
        usage.setDurationMs(System.currentTimeMillis() - start);
        return usage;
    }

    /**
     * 消息落库：user 问题 + assistant 回答（citations 透传给 Store 序列化 JSON）。
     * 落库失败只记日志不抛出——此时回答已产生、usage 已落，若让异常进入外层 catch
     * 会再补落一条 error usage，同一次提问出现两条 usage 污染统计（审查 I2）。
     */
    private void saveMessagesQuietly(ChatContext ctx, String answer, List<Object> citations) {
        try {
            KbChatMessage user = new KbChatMessage(KbChatMessage.ROLE_USER, ctx.question);
            KbChatMessage assistant = new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, answer, citations);
            messageDao.append(ctx.conversationId, Arrays.asList(user, assistant));
        } catch (RuntimeException e) {
            log.error("问答消息落库失败（回答已返回，不补落 error 使用记录）：conversation={}",
                    ctx.conversationId, e);
        }
    }
}
