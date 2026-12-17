package org.odyssey.service;

import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.store.ChatStore;
import org.odyssey.store.SupportKnowledgeStore;
import org.odyssey.util.MdUtil;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答知识沉淀（智能支持 m2 T3）：
 * 会话 resolve 后把整段排查会话（user 提问 + assistant 结论）喂给 AI，
 * 浓缩为「问题现象 / 原因分析 / 解决方式」三段 Markdown 知识条目（source=session）落 knowledge 表；
 * 手动增编（source=manual）由 {@link org.odyssey.api.SupportKnowledgeController} 直接走 store。
 *
 * 防重复提炼：同一会话已有 source='session' 条目时直接返回既有条目，不再调 AI；
 * 空/空白正文守卫（glm 类模型思考失控）抛 IllegalStateException，由 resolve 联动方捕获后
 * 附 knowledgeError 响应——AI 失败不阻断 resolve 主流程。
 */
@Service
public class SupportKnowledgeService {

    /** AI 提炼用系统提示词（结构照 InsightService 三段式，但输入是排查会话而非工单） */
    public static final String SYSTEM_PROMPT_KNOWLEDGE =
            "你是质量部门的运维知识管理专家。输入是一段智能支持会话的排查记录"
                    + "（【提问】为用户的问题，【结论】为 AI 排查结论），"
                    + "请把它浓缩为一条可复用的知识条目，输出为简体中文 Markdown，固定三个小节："
                    + "「## 问题现象」「## 原因分析」「## 解决方式」。"
                    + "只依据会话内容提炼，不要编造；信息不足的小节写「记录中没有明确说明」。"
                    + "直接输出 Markdown 正文，不要代码块包裹，不要开场白。";

    /** 单条消息进语料的截断长度（防超长消息 token 爆炸） */
    private static final int CORPUS_MSG_MAX = 4000;
    /** 条目标题截断长度 */
    private static final int TITLE_MAX = 30;
    /** 单次 AI 调用 max_tokens */
    private static final int CHAT_MAX_TOKENS = 2048;
    /** 知识来源：AI 提炼（与会话关联） */
    private static final String SOURCE_SESSION = "session";

    private final AiGatewayClient ai;
    private final ChatStore chatStore;
    private final SupportKnowledgeStore knowledgeStore;

    public SupportKnowledgeService(AiGatewayClient ai, ChatStore chatStore,
                                   SupportKnowledgeStore knowledgeStore) {
        this.ai = ai;
        this.chatStore = chatStore;
        this.knowledgeStore = knowledgeStore;
    }

    /**
     * 对一个支持会话做知识提炼并落库（source=session）。
     *
     * @param user      触发用户（AI 调用归因与落库 created_by）
     * @param sessionId 支持会话 id
     * @return {id, title, contentMd}（防重复：已有条目时返回既有条目，不重复调 AI）
     * @throws IllegalStateException 语料为空或 AI 正文为空（疑似思考失控）——resolve 联动方捕获后不阻断主流程
     */
    public Map<String, Object> distill(String user, long sessionId) {
        // 防重复提炼：该会话已有 AI 提炼条目则直接返回既有（resolve 幂等重调不重复提炼）
        List<Map<String, Object>> existing = knowledgeStore.listBySession(sessionId, SOURCE_SESSION);
        if (!existing.isEmpty()) {
            return toResult(existing.get(0));
        }

        // 组语料：user 消息=提问，assistant 消息=结论，各截 4000 字
        List<Map<String, Object>> messages = chatStore.messages(sessionId);
        if (messages.isEmpty()) {
            throw new IllegalStateException("会话没有消息，无法提炼知识条目");
        }
        StringBuilder corpus = new StringBuilder();
        String firstQuestion = null;
        for (Map<String, Object> m : messages) {
            String role = String.valueOf(m.get("role"));
            String text = m.get("content_md") == null ? "" : String.valueOf(m.get("content_md")).trim();
            if (text.isEmpty()) {
                continue;
            }
            if ("user".equals(role)) {
                // 首问作标题素材（取首个非空 user 消息的首行，截 30 字）
                if (firstQuestion == null) {
                    firstQuestion = text;
                }
                corpus.append("【提问】").append(truncate(text, CORPUS_MSG_MAX)).append('\n');
            } else if ("assistant".equals(role)) {
                corpus.append("【结论】").append(truncate(text, CORPUS_MSG_MAX)).append('\n');
            }
        }

        // AI 提炼：走摘要模型兜底（密集语料防 glm 思考失控，见 summaryModelBody）
        // AI 语料脱敏（IT 整改）：会话消息可能含客户明文凭据，进 AI 前先脱敏
        String content = ai.chat(user, SYSTEM_PROMPT_KNOWLEDGE, SensitiveDataSanitizer.redact(corpus.toString()),
                Collections.<AiGatewayClient.AiImage>emptyList(), CHAT_MAX_TOKENS, ai.summaryModelBody());
        if (content == null || content.trim().isEmpty()) {
            throw new IllegalStateException("AI 提炼失败（疑似思考失控或返回为空），请手动编辑知识条目");
        }

        // 标题 = 首问截 30 字；会话没有 user 消息（异常数据）时退化为会话标题
        String title;
        if (firstQuestion != null) {
            title = truncate(firstLine(firstQuestion), TITLE_MAX);
        } else {
            Map<String, Object> session = chatStore.findSession(sessionId);
            title = truncate(firstLine(session == null || session.get("title") == null
                    ? "" : String.valueOf(session.get("title"))), TITLE_MAX);
        }
        // 落库守卫：围栏平衡（渲染不塌方）+ 产物脱敏（知识正文不落凭据值）
        content = MdUtil.balanceFences(SensitiveDataSanitizer.redact(content.trim()));
        long id = knowledgeStore.create(sessionId, title, content, SOURCE_SESSION, user);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("title", title);
        result.put("contentMd", content);
        return result;
    }

    /** 既有条目 → distill 返回形态（字段名与新建一致，调用方无感） */
    private static Map<String, Object> toResult(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", ((Number) row.get("id")).longValue());
        result.put("title", row.get("title"));
        result.put("contentMd", row.get("content_md"));
        return result;
    }

    /** 截断超长文本（超出补省略号）；null/空白归一为空串 */
    private static String truncate(String s, int max) {
        String t = s == null ? "" : s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 取文本首行（标题不换行） */
    private static String firstLine(String s) {
        String t = s == null ? "" : s.trim();
        int nl = t.indexOf('\n');
        return nl >= 0 ? t.substring(0, nl).trim() : t;
    }
}
