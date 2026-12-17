package org.odyssey.service.tools;

import org.odyssey.security.SensitiveDataSanitizer;
import org.odyssey.service.SupportTool;
import org.odyssey.store.InsightStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 解决经验检索工具（spec-smart-support-m1，name=search_insights）：
 * 按关键词（可选客户过滤）查经验库前 5 条，每条输出源工单号/标题/经验正文前 500 字，
 * 供智能支持 agent 引用历史解决经验作排查依据。
 */
@Service
public class InsightSearchTool implements SupportTool {

    /** 输出条数上限 */
    private static final int MAX_ROWS = 5;
    /** 经验正文截断长度 */
    private static final int CONTENT_MAX = 500;

    private final InsightStore insightStore;

    public InsightSearchTool(InsightStore insightStore) {
        this.insightStore = insightStore;
    }

    @Override
    public String name() {
        return "search_insights";
    }

    @Override
    public String description() {
        return "检索历史工单的解决经验库（AI 从已解决工单提炼的排查/处置总结）。"
                + "按关键词模糊匹配经验正文、源工单标题与描述，可再按客户名过滤，"
                + "返回前 5 条的源工单号、标题与经验正文。排查问题时先用本工具找现成经验。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        // Java 8：手工组 JSON Schema map
        Map<String, Object> keyword = new LinkedHashMap<>();
        keyword.put("type", "string");
        keyword.put("description", "检索关键词，如故障现象、组件名、报错信息片段");
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("type", "string");
        customer.put("description", "可选：客户名精确过滤，不确定客户时不要传");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("keyword", keyword);
        properties.put("customer", customer);

        List<String> required = new ArrayList<>();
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
            String customer = TicketSearchTool.strArg(args, "customer");

            // 只取第一页前 5 条；列表行不含正文，逐条取详情拿经验全文
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows =
                    (List<Map<String, Object>>) insightStore.list(customer, null, keyword, 1, MAX_ROWS).get("rows");
            if (rows == null || rows.isEmpty()) {
                return "未找到相关解决经验";
            }
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> row : rows) {
                Map<String, Object> detail = insightStore.get(((Number) row.get("id")).longValue());
                String content = detail == null || detail.get("content_md") == null
                        ? "" : String.valueOf(detail.get("content_md"));
                content = content.replaceAll("\\s+", " ").trim();
                sb.append('#').append(row.get("ticket_number"))
                        .append(' ').append(row.get("ticket_name")).append('\n');
                sb.append(content.isEmpty() ? "（正文为空）" : truncate(content, CONTENT_MAX)).append('\n');
            }
            // 工具结果也进 AI（IT 整改）：经验正文先脱敏再返回
            return SensitiveDataSanitizer.redact(sb.toString().trim());
        } catch (Exception e) {
            // 工具异常不外抛，转文本交给模型处理
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
