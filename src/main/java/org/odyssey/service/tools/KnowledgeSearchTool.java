package org.odyssey.service.tools;

import org.odyssey.service.SupportTool;
import org.odyssey.store.SupportKnowledgeStore;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答知识检索工具（智能支持 m2 补漏，name=search_knowledge）：
 * 按关键词模糊检索排查知识库（knowledge 表：问答终态 AI 提炼 + 手动增编）前 5 条，
 * 每条输出【知识】标题、正文前 600 字与来源标识（来自历史会话/手动录入）。
 *
 * 传 sessionId 时排除本会话自己刚沉淀的条目——避免 AI 引用本会话刚生成的知识
 * 造成循环自证；keyword 为必填。
 */
@Service
public class KnowledgeSearchTool implements SupportTool {

    /** 输出条数上限 */
    private static final int MAX_ROWS = 5;
    /** 正文截断长度 */
    private static final int CONTENT_MAX = 600;
    /** 来源标识：AI 从历史会话提炼 */
    private static final String SOURCE_SESSION = "session";

    private final SupportKnowledgeStore knowledgeStore;

    public KnowledgeSearchTool(SupportKnowledgeStore knowledgeStore) {
        this.knowledgeStore = knowledgeStore;
    }

    @Override
    public String name() {
        return "search_knowledge";
    }

    @Override
    public String description() {
        return "检索排查知识库（历史支持会话沉淀 + 人工增编的问答知识）。"
                + "按关键词模糊匹配知识标题与正文，返回前 5 条的标题、正文与来源。"
                + "排查问题时先用本工具找现成知识，命中即可直接引用其结论。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        // Java 8：手工组 JSON Schema map（照 TicketSearchTool 风格）
        Map<String, Object> keyword = new LinkedHashMap<>();
        keyword.put("type", "string");
        keyword.put("description", "检索关键词，如故障现象、组件名、报错信息片段");
        Map<String, Object> sessionId = new LinkedHashMap<>();
        sessionId.put("type", "number");
        sessionId.put("description",
                "可选：当前支持会话 id，传入则排除本会话自己沉淀的知识（默认不传）");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("keyword", keyword);
        properties.put("sessionId", sessionId);

        java.util.List<String> required = new java.util.ArrayList<>();
        required.add("keyword");

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    @Override
    public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
        try {
            String keyword = TicketSearchTool.strArg(args, "keyword");
            if (keyword == null) {
                return "参数错误：keyword 不能为空";
            }
            // sessionId 可选：传入则排除该会话自己沉淀的条目（防循环自证）；
            // 模型无从得知当前会话 id，未传/非法时兜底用 SupportTool.execute 注入的
            // 当前会话 id，保证「排除本会话」守卫始终生效（终审 I-1）
            Long excludeSessionId = parseSessionId(args == null ? null : args.get("sessionId"));
            if (excludeSessionId == null && sessionId > 0) {
                excludeSessionId = sessionId;
            }

            List<Map<String, Object>> hits = knowledgeStore.list(keyword);
            StringBuilder sb = new StringBuilder();
            int count = 0;
            for (Map<String, Object> row : hits) {
                // 排除本会话刚沉淀的条目（session_id 为 null 的手动条目天然不受影响）
                if (excludeSessionId != null && row.get("session_id") != null
                        && ((Number) row.get("session_id")).longValue() == excludeSessionId) {
                    continue;
                }
                sb.append("【知识】").append(orDash(row.get("title"))).append('\n');
                String content = row.get("content_md") == null
                        ? "" : String.valueOf(row.get("content_md")).trim();
                sb.append(content.isEmpty() ? "（正文为空）" : truncate(content, CONTENT_MAX)).append('\n');
                sb.append("来源：").append(SOURCE_SESSION.equals(row.get("source"))
                        ? "来自历史会话" : "手动录入").append('\n');
                count++;
                if (count >= MAX_ROWS) {
                    break;
                }
            }
            return count == 0 ? "未找到相关问答知识" : sb.toString().trim();
        } catch (Exception e) {
            // 工具异常不外抛，转文本交给模型处理（照 TicketSearchTool 口径）
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 工具入参 sessionId 解析：数字/数字字符串可解析且 > 0 才生效，其余视为未传 */
    private static Long parseSessionId(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            long v = Long.parseLong(String.valueOf(raw).trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ---- 文本辅助（照 TicketSearchTool） ----

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }
}
