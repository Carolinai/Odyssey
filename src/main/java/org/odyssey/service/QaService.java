package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.model.Environment;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.InsightStore;
import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.odyssey.util.MdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工单问答服务（spec-phase2 §4.2）：检索式喂料的多轮问答。
 *
 * 链路：问题 → 提取检索信号（工单号/客户名含别名/评论人/产品线/状态/语义/关键词，
 * 语义与关键词合并去重）
 * → 检索 ticket + ticket_comment + ticket_history + insight → 语料 + 多轮历史
 * → AI 回答 → user/assistant 消息落 chat_message（refs_json 记录引用工单）。
 *
 * 约束：命中不足或为空时提示词要求 AI 明确回答「未找到相关工单」，禁止编造。
 * 纯图工单懒加载：命中工单描述只有 [image] 占位时，经 issue 15 缓存链路
 * 下载描述截图做多模态（失败降级为无图继续，不阻断回答）。
 */
@Service
public class QaService {

    private static final Logger log = LoggerFactory.getLogger(QaService.class);

    /** 多轮历史窗口：带入上下文的历史消息条数（不含本次提问） */
    private static final int HISTORY_WINDOW = 10;
    /** 检索命中的工单上限（语料防爆炸） */
    private static final int MAX_HIT_TICKETS = 10;
    /** 单个命中工单进语料的描述截断长度 */
    private static final int DESC_MAX = 800;
    /** 单条评论进语料的截断长度 */
    private static final int COMMENT_MAX = 200;
    /** 单张工单的经验正文截断长度 */
    private static final int INSIGHT_MAX = 800;
    /** 懒加载分析的截图上限 */
    private static final int MAX_IMAGES = 4;
    /** 会话标题截断长度 */
    private static final int TITLE_MAX = 30;
    /** 回答 max_tokens */
    private static final int CHAT_MAX_TOKENS = 2048;
    /** 语义检索相似度阈值（1536 维嵌入；低于此视为不相关，防噪声） */
    private static final double SEMANTIC_MIN_SIMILARITY = 0.40;
    /** 语义检索取的相似工单上限 */
    private static final int SEMANTIC_TOP_K = 8;

    /** 工单号信号：#380933 或裸数字（4-7 位，避免误匹配年份等短数字） */
    private static final Pattern TICKET_NUMBER = Pattern.compile("#?(\\d{4,7})");

    /** 状态关键词 → status_category */
    private static final Map<String, String> STATUS_KEYWORDS = new LinkedHashMap<>();
    static {
        STATUS_KEYWORDS.put("待办", "to_do");
        STATUS_KEYWORDS.put("待处理", "to_do");
        STATUS_KEYWORDS.put("未解决", "to_do");
        STATUS_KEYWORDS.put("处理中", "in_progress");
        STATUS_KEYWORDS.put("进行中", "in_progress");
        STATUS_KEYWORDS.put("已解决", "done");
        STATUS_KEYWORDS.put("已完成", "done");
        STATUS_KEYWORDS.put("已关闭", "done");
    }

    private static final String SYSTEM_PROMPT =
            "你是质量部门工单助手的问答助手。输入包含用户问题、此前的多轮对话历史，"
                    + "以及从工单库检索到的语料（工单/评论/流转记录/解决经验）。\n"
                    + "规则：\n"
                    + "- 只依据检索语料回答；语料中没有相关信息或没有检索到任何工单时，"
                    + "明确回答「未找到相关工单信息」，不要编造工单号、客户、产品线或任何细节；\n"
                    + "- 引用工单时使用 #工单号 形式；\n"
                    + "- 语料中的 [image] 占位符与截图均为工单内的附件，不是用户发送的；"
                    + "不要说「您的截图/您发送的图片」，引用相关场景时注明来自哪张工单；\n"
                    + "- 回答为简体中文 Markdown，简洁直接，先给结论再给依据。";

    private final ChatStore chatStore;
    private final TicketStore ticketStore;
    private final EnvironmentStore environmentStore;
    private final InsightStore insightStore;
    private final AiGatewayClient ai;
    private final UserConfigStore userConfigStore;
    private final TicketImageStore imageStore;
    private final OnesClient onesClient;
    private final org.odyssey.store.EmbeddingStore embeddingStore;
    private final ObjectMapper mapper = new ObjectMapper();

    public QaService(ChatStore chatStore, TicketStore ticketStore,
                     EnvironmentStore environmentStore, InsightStore insightStore,
                     AiGatewayClient ai, UserConfigStore userConfigStore,
                     TicketImageStore imageStore, OnesClient onesClient,
                     org.odyssey.store.EmbeddingStore embeddingStore) {
        this.chatStore = chatStore;
        this.ticketStore = ticketStore;
        this.environmentStore = environmentStore;
        this.insightStore = insightStore;
        this.ai = ai;
        this.userConfigStore = userConfigStore;
        this.imageStore = imageStore;
        this.onesClient = onesClient;
        this.embeddingStore = embeddingStore;
    }

    /**
     * 提问并生成回答（同步调用）：user 消息与 assistant 回答都落库；
     * AI 异常不抛出，转为失败文案的 assistant 消息（会话保持完整）。
     * 首条提问自动生成会话标题（截断 30 字）。
     *
     * @return assistant 消息（role/content_md/refs）
     */
    public Map<String, Object> ask(String user, long sessionId, String question) {
        Map<String, Object> session = chatStore.findSession(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在：" + sessionId);
        }
        if (chatStore.messageCount(sessionId) == 0 && question.trim().isEmpty()) {
            throw new IllegalArgumentException("提问内容不能为空");
        }
        // 首条提问生成标题
        if (chatStore.messageCount(sessionId) == 0) {
            chatStore.setTitle(sessionId, truncate(question.replaceAll("\\s+", " ").trim(), TITLE_MAX));
        }
        chatStore.insertMessage(sessionId, "user", question, null);

        // 1. 检索命中工单
        List<Map<String, Object>> hits = searchTickets(user, question);
        List<String> refs = new ArrayList<>();
        for (Map<String, Object> t : hits) {
            refs.add(String.valueOf(t.get("uuid")));
        }

        // 2. 组装语料（检索结果 + 多轮历史）
        StringBuilder userText = new StringBuilder();
        appendHistory(userText, sessionId);
        userText.append("\n【检索语料】\n");
        if (hits.isEmpty()) {
            userText.append("（未检索到相关工单）\n");
        } else {
            for (Map<String, Object> t : hits) {
                userText.append(ticketCorpus(t));
            }
        }
        userText.append("\n【本次问题】\n").append(question);

        // 3. 调 AI（纯图命中的工单懒加载截图做多模态）；异常兜底为失败文案
        List<AiGatewayClient.AiImage> images = loadHitImages(user, hits);
        String answer;
        try {
            // 密集语料下 glm 系主模型易思考失控（输出 token 全耗在思考上、正文为空），
            // 与预修复单生成一致：套摘要模型覆盖 + 空正文守卫，不落空回答
            // AI 语料脱敏（IT 整改）：检索语料（工单描述/评论）含客户明文凭据，进 AI 前先脱敏
            String md = ai.chat(user, SYSTEM_PROMPT, SensitiveDataSanitizer.redact(userText.toString()), images,
                    CHAT_MAX_TOKENS, ai.summaryModelBody());
            if (md == null || md.trim().isEmpty()) {
                answer = "AI 返回空正文（疑似模型思考失控）。"
                        + "请到「个人中心 → 工单助手配置」把摘要模型设为 doubao-seed-2.1-lite 后重试，或更换主模型";
            } else {
                answer = md;
            }
        } catch (Exception e) {
            log.warn("问答回答生成失败：session={} user={}：{}", sessionId, user, e.getMessage());
            answer = "回答生成失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }

        // 落库守卫：围栏平衡（渲染不塌方）+ 产物脱敏（回答正文不落凭据值）
        answer = MdUtil.balanceFences(SensitiveDataSanitizer.redact(answer));
        chatStore.insertMessage(sessionId, "assistant", answer, refs);
        chatStore.touch(sessionId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        result.put("content_md", answer);
        result.put("refs", refs);
        return result;
    }

    // ---- 检索 ----

    /**
     * 从问题提取信号并检索命中工单（去重合并，上限 {@link #MAX_HIT_TICKETS}）：
     * 工单号 → 客户名（环境主键/别名）→ 评论人（评论过的工单全部纳入候选）→ 产品线
     * → 状态 → 语义（用户个人 AI 配置嵌入）→ 关键词模糊（空格分词 AND）。
     * 语义与关键词不再互斥——两者结果合并去重后按上限截断（防语义凑满低相关工单时
     * 挤掉关键词命中的真正目标）。
     *
     * <p>public 供检索工具 {@link org.odyssey.service.tools.TicketSearchTool} 复用
     * （spec-smart-support-m1）；逻辑与原 private hitTickets 完全一致，仅改名与可见性调整。</p>
     */
    public List<Map<String, Object>> searchTickets(String user, String question) {
        Map<String, Map<String, Object>> hits = new LinkedHashMap<>();

        // 1) 工单号（#开头或裸数字）
        Matcher m = TICKET_NUMBER.matcher(question);
        while (m.find()) {
            Map<String, Object> t = ticketStore.findByNumber(Integer.parseInt(m.group(1)));
            if (t != null) {
                hits.put(String.valueOf(t.get("uuid")), t);
            }
        }

        // 2) 客户名：环境主键/别名出现在问题中 → 查该客户工单
        for (Environment env : environmentStore.list()) {
            if (env.getName() != null && question.contains(env.getName())) {
                putAll(hits, ticketStore.searchByCustomer(env.getName(), MAX_HIT_TICKETS));
            }
            if (env.getAlias() != null) {
                for (String alias : env.getAlias()) {
                    if (alias != null && !alias.trim().isEmpty()
                            && question.contains(alias.trim())) {
                        putAll(hits, ticketStore.searchByCustomer(env.getName(), MAX_HIT_TICKETS));
                        break;
                    }
                }
            }
        }

        // 3.5) 评论人：评论人姓名（ticket_comment 去重清单）出现在问题中 → 该人评论过的
        //      工单全部纳入候选（用户实测：#387074 的关键信息只在吴志林的评论里——
        //      描述不含「权限/迁移」，仅评论含「所有者不匹配…没权限查询」）。姓名长度
        //      <2 跳过（防超长问题误匹配短姓名）；清单每次提问实时查询不缓存——评论随
        //      工单同步持续变化，缓存会过期错检（表量级小、DISTINCT 毫秒级）
        for (String commenter : ticketStore.listCommenters()) {
            String name = commenter == null ? "" : commenter.trim();
            if (name.length() < 2 || !question.contains(name)) {
                continue;
            }
            putAll(hits, ticketStore.searchByCommenter(name, MAX_HIT_TICKETS));
        }

        // 3) 产品线：库中出现过的产品线名出现在问题中
        for (String product : ticketStore.listProductNames()) {
            if (product != null && !product.isEmpty() && question.contains(product)) {
                putAll(hits, ticketStore.searchByProduct(product, MAX_HIT_TICKETS));
            }
        }

        // 4) 状态：命中其他信号时只做过滤，没命中时按状态兜底查最近工单
        String category = statusCategory(question);
        if (category != null && !hits.isEmpty()) {
            hits.values().removeIf(t -> !category.equals(t.get("status_category")));
        } else if (category != null) {
            putAll(hits, ticketStore.searchByStatus(category, MAX_HIT_TICKETS));
        }

        // 5) 语义检索兜底（issue 27）：问题向量 vs 全库余弦，措辞不同也能按语义命中
        //    （如「飞书不能收到通知」命中「飞书收不到系统推送的通知」）；网关不可用/未配置时
        //    退回原关键词全文模糊。不再提前 return——语义凑满低相关工单时会把关键词
        //    能命中的真正目标挤掉，改为与第 6 步合并去重
        searchSemantic(user, question, hits);

        // 6) 关键词兜底：问题分词模糊匹配标题/描述/评论/经验——与语义结果合并去重
        //    （putAll 按 uuid 去重；语义不可用/无命中时本步仍是最后防线）
        String keyword = question.replaceAll("\\s+", " ").trim();
        if (keyword.length() >= 4 && keyword.length() <= 50) {
            putAll(hits, ticketStore.searchKeyword(keyword, MAX_HIT_TICKETS));
        }

        // 合并后按上限截断（LinkedHashMap 保序：信号优先级靠前的命中保留）
        truncateHits(hits);

        return new ArrayList<>(hits.values());
    }

    /**
     * 语义检索（issue 27）：问题文本嵌入后与全库向量算余弦相似度，取 top-K 且不低于阈值。
     * AI 未配置/网关失败/索引为空时返回 false（调用方退回关键词兜底）；命中追加进 hits。
     */
    private boolean searchSemantic(String user, String question, Map<String, Map<String, Object>> hits) {
        Map<String, float[]> vectors = embeddingStore.all();
        if (vectors.isEmpty()) {
            return false;
        }
        float[] query;
        try {
            query = ai.embedBatch(user, java.util.Collections.singletonList(
                    org.odyssey.security.SensitiveDataSanitizer.redact(
                            question.replaceAll("\\s+", " ").trim())))[0];
        } catch (Exception e) {
            log.info("语义检索不可用，退回关键词兜底：{}", e.getMessage());
            return false;
        }
        // uuid → 相似度，按相似度倒序取 top-K
        List<Map.Entry<String, Double>> scored = new ArrayList<>();
        for (Map.Entry<String, float[]> e : vectors.entrySet()) {
            double sim = cosine(query, e.getValue());
            if (sim >= SEMANTIC_MIN_SIMILARITY) {
                scored.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), sim));
            }
        }
        scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        for (int i = 0; i < Math.min(SEMANTIC_TOP_K, scored.size()); i++) {
            Map<String, Object> t = ticketStore.findByUuid(scored.get(i).getKey());
            if (t != null) {
                hits.put(String.valueOf(t.get("uuid")), t);
            }
        }
        return !hits.isEmpty();
    }

    /** 余弦相似度（维度不一致视为不相关，防模型混用）；包级可见供单测 */
    static double cosine(float[] a, float[] b) {
        if (a.length != b.length || a.length == 0) {
            return -1;
        }
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0 || normB == 0) {
            return -1;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private static String statusCategory(String question) {
        for (Map.Entry<String, String> e : STATUS_KEYWORDS.entrySet()) {
            if (question.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static void putAll(Map<String, Map<String, Object>> hits,
                               List<Map<String, Object>> tickets) {
        for (Map<String, Object> t : tickets) {
            hits.putIfAbsent(String.valueOf(t.get("uuid")), t);
        }
    }

    /** 合并结果按上限截断（LinkedHashMap 保序：保留信号优先级靠前的命中） */
    private static void truncateHits(Map<String, Map<String, Object>> hits) {
        if (hits.size() <= MAX_HIT_TICKETS) {
            return;
        }
        List<String> keys = new ArrayList<>(hits.keySet());
        for (int i = MAX_HIT_TICKETS; i < keys.size(); i++) {
            hits.remove(keys.get(i));
        }
    }

    // ---- 语料 ----

    /** 单张工单语料：主记录 + 评论 + 关键流转 + 解决经验 */
    private String ticketCorpus(Map<String, Object> t) {
        String uuid = String.valueOf(t.get("uuid"));
        StringBuilder sb = new StringBuilder("\n【工单】#").append(t.get("number"))
                .append(' ').append(t.get("name")).append('\n');
        sb.append("【客户】").append(orDash(t.get("customer_name")))
                .append("【产品线】").append(orDash(ticketStore.products(uuid)))
                .append("【状态】").append(orDash(t.get("status_name"))).append('\n');
        String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
        desc = desc.replaceAll("\\s+", " ").trim();
        sb.append("【描述】").append(desc.isEmpty() ? "（无文字）" : truncate(desc, DESC_MAX)).append('\n');

        List<Map<String, Object>> comments = ticketStore.comments(uuid);
        if (comments.isEmpty()) {
            sb.append("【评论】（无）\n");
        } else {
            sb.append("【评论】\n");
            for (Map<String, Object> c : comments) {
                String text = c.get("text") == null ? "" : String.valueOf(c.get("text"));
                sb.append("- ").append(orDash(c.get("from_name"))).append("：")
                        .append(truncate(text.replaceAll("\\s+", " ").trim(), COMMENT_MAX)).append('\n');
            }
        }

        List<Map<String, Object>> histories = ticketStore.history(uuid);
        if (!histories.isEmpty()) {
            sb.append("【流转记录】\n");
            int limit = Math.min(histories.size(), 10);
            for (int i = histories.size() - limit; i < histories.size(); i++) {
                Map<String, Object> h = histories.get(i);
                sb.append("- ").append(orDash(h.get("field_name"))).append("：")
                        .append(orDash(h.get("old_value"))).append(" → ")
                        .append(orDash(h.get("new_value"))).append('\n');
            }
        }

        String insight = insightStore.contentByTicket(uuid);
        if (insight != null && !insight.trim().isEmpty()) {
            sb.append("【解决经验】").append(truncate(insight.replaceAll("\\s+", " ").trim(), INSIGHT_MAX))
                    .append('\n');
        }
        return sb.toString();
    }

    /** 多轮历史窗口（不含刚插入的本次提问，它单独放在「本次问题」） */
    private void appendHistory(StringBuilder sb, long sessionId) {
        List<Map<String, Object>> messages = chatStore.messages(sessionId);
        int end = messages.size() - 1; // 排除刚插入的本次 user 消息
        int start = Math.max(0, end - HISTORY_WINDOW);
        if (end <= start) {
            return;
        }
        sb.append("【对话历史】\n");
        for (int i = start; i < end; i++) {
            Map<String, Object> msg = messages.get(i);
            sb.append("user".equals(msg.get("role")) ? "用户：" : "助手：")
                    .append(truncate(String.valueOf(msg.get("content_md")).replaceAll("\\s+", " ").trim(),
                            300))
                    .append('\n');
        }
    }

    // ---- 纯图工单懒加载多模态（spec §4.2 / §6） ----

    /**
     * 命中工单中描述只有 [image] 占位的，临时下载描述截图做多模态
     * （图片经 TicketImageStore 缓存链路）；总数上限 {@link #MAX_IMAGES}，
     * 附件列表/下载失败降级为无图继续。
     */
    private List<AiGatewayClient.AiImage> loadHitImages(String user, List<Map<String, Object>> hits) {
        List<Map<String, Object>> pureImage = new ArrayList<>();
        for (Map<String, Object> t : hits) {
            String desc = t.get("description_text") == null
                    ? "" : String.valueOf(t.get("description_text")).trim();
            if (!desc.isEmpty() && desc.replaceAll("\\[image\\]", "").replaceAll("\\s+", "").isEmpty()) {
                pureImage.add(t);
            }
        }
        if (pureImage.isEmpty()) {
            return Collections.emptyList();
        }
        String cookie = userConfigStore.get(user).getOnesCookie();
        if (cookie == null || cookie.trim().isEmpty()) {
            log.warn("命中纯图工单但提问者未配置 ONES Cookie，跳过图片分析：{} 张", pureImage.size());
            return Collections.emptyList();
        }
        List<AiGatewayClient.AiImage> result = new ArrayList<>();
        try {
            for (Map<String, Object> t : pureImage) {
                if (result.size() >= MAX_IMAGES) {
                    break;
                }
                String ticketUuid = String.valueOf(t.get("uuid"));
                List<OnesClient.OnesAttachment> atts;
                try {
                    atts = onesClient.fetchTaskAttachments(cookie, ticketUuid);
                } catch (Exception e) {
                    log.warn("工单附件列表获取失败，跳过图片分析：{}：{}", ticketUuid, e.getMessage());
                    continue;
                }
                for (OnesClient.OnesAttachment a : atts) {
                    if (result.size() >= MAX_IMAGES) {
                        break;
                    }
                    String name = a.getName() == null ? "" : a.getName().toLowerCase(java.util.Locale.ROOT);
                    if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg")
                            || name.endsWith(".gif") || name.endsWith(".webp") || name.endsWith(".bmp")) {
                        try {
                            byte[] bytes = imageStore.getImage(cookie, ticketUuid, a.getUuid());
                            result.add(new AiGatewayClient.AiImage(
                                    name.endsWith(".gif") ? "image/gif"
                                            : name.endsWith(".webp") ? "image/webp"
                                            : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                                            : "image/png",
                                    Base64.getEncoder().encodeToString(bytes)));
                        } catch (Exception e) {
                            log.warn("工单截图下载失败，跳过：{} {}：{}", ticketUuid, a.getUuid(), e.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("懒加载截图失败，降级为无图回答：{}", e.getMessage());
        }
        return result;
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }
}
