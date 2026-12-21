package org.odyssey.service.tools;

import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.service.QaService;
import org.odyssey.service.SupportTool;
import org.odyssey.store.InsightStore;
import org.odyssey.store.TicketStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工单检索工具（spec-smart-support-m1，name=search_tickets）：
 * 复用问答的检索链路（工单号→客户→评论人→产品线→状态→语义→关键词，语义与关键词合并），
 * 把命中的工单格式化为模型可读语料：#号 标题｜客户｜产品线｜状态｜描述前300字｜解决经验前300字。
 */
@Service
public class TicketSearchTool implements SupportTool {

    /** 输出工单上限（检索本身已限 10，这里再兜底一次） */
    private static final int MAX_TICKETS = 10;
    /** 描述截断长度 */
    private static final int DESC_MAX = 300;
    /** 解决经验截断长度 */
    private static final int INSIGHT_MAX = 300;

    private final QaService qaService;
    private final TicketStore ticketStore;
    private final InsightStore insightStore;

    public TicketSearchTool(QaService qaService, TicketStore ticketStore, InsightStore insightStore) {
        this.qaService = qaService;
        this.ticketStore = ticketStore;
        this.insightStore = insightStore;
    }

    @Override
    public String name() {
        return "search_tickets";
    }

    @Override
    public String description() {
        return "检索历史工单库。支持按工单号（如 #380123）、客户名、产品线、状态（如“已解决”）"
                + "或关键词/语义模糊检索，返回命中工单的编号、标题、客户、产品线、状态、描述与解决经验。"
                + "排查工单问题前应先用本工具找相似工单作证据。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("type", "string");
        query.put("description", "检索内容：工单号（#380123）、客户名、产品线、状态词或自然语言问题描述");
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", singletonMap("query", query));
        schema.put("required", singletonList("query"));
        return schema;
    }

    @Override
    public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
        try {
            String query = strArg(args, "query");
            if (query == null) {
                return "参数错误：query 不能为空";
            }
            List<Map<String, Object>> hits = qaService.searchTickets(user, query);
            if (hits.isEmpty()) {
                return "未检索到相关工单";
            }
            StringBuilder sb = new StringBuilder();
            int limit = Math.min(hits.size(), MAX_TICKETS);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> t = hits.get(i);
                String uuid = String.valueOf(t.get("uuid"));
                sb.append('#').append(t.get("number")).append(' ').append(orDash(t.get("name")))
                        .append('｜').append(orDash(t.get("customer_name")))
                        .append('｜').append(orDash(ticketStore.products(uuid)))
                        .append('｜').append(orDash(t.get("status_name"))).append('\n');
                String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
                desc = oneLine(desc);
                sb.append("描述：").append(desc.isEmpty() ? "-" : truncate(desc, DESC_MAX)).append('\n');
                String insight = insightStore.contentByTicket(uuid);
                if (insight == null || insight.trim().isEmpty()) {
                    sb.append("经验：（无）\n");
                } else {
                    sb.append("经验：").append(truncate(oneLine(insight), INSIGHT_MAX)).append('\n');
                }
            }
            // 工具结果也进 AI（IT 整改）：工单描述/评论含客户明文凭据，返回前先脱敏
            return SensitiveDataSanitizer.redact(sb.toString().trim());
        } catch (Exception e) {
            // 工具异常不外抛，转文本交给模型处理
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ---- 入参与文本辅助 ----

    /** 从工具入参取字符串：AI 传 JSON 时值可能不是 String，统一 String.valueOf 并校验空 */
    static String strArg(Map<String, Object> args, String key) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        String s = String.valueOf(args.get(key)).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    /** 压成单行（换行/连续空白归一），避免破坏「一行一工单」的输出结构 */
    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }

    private static Map<String, Object> singletonMap(String k, Object v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k, v);
        return m;
    }

    private static List<String> singletonList(String v) {
        List<String> l = new ArrayList<>();
        l.add(v);
        return l;
    }
}
