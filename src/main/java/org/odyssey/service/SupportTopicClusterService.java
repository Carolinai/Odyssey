package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 热门问题主题（AI 聚类）服务（spec-smart-support-m3 Task 5）：
 * 取近 N 天 support_ask 的 question 作语料，照 TicketReportService.clusterTickets
 * 既有模式分批聚类（每批一次 AI 调用）→ 簇间二次归并（一次调用）→ 宽松解析 + askId
 * 校验（幻觉号剔除）→ 落库 support_topic_cluster（每次重跑插新行，读取取最新一行）。
 *
 * 防御性约定（均照既有先例）：
 * - 语料上限 1500 行、取最近优先（id 降序 LIMIT，照聚类上限防御）；
 * - 聚类/归并调用带 ai.clusterModelBody() 聚类模型覆盖（glm/deepseek/kimi 对 JSON
 *   归并语料思考失控时切可用模型，照 TicketReportService.extraBodyFor 先例）；
 * - 单批 AI 调用失败记日志继续（不丢已解析批次），全部批次失败才上抛（由
 *   TaskExecutor 统一 markFailed，失败原因页面可见）；二次归并失败/解析为空时
 *   回退用原始簇（不丢已解析批次）。
 *
 * 手动触发 runNow（AI 未配置直接拒绝，不白起任务），任务状态查询照 ticket-reports
 * 前端轮询 TaskController 既有设施；latest() 供看板只读展示。
 */
@Service
public class SupportTopicClusterService {

    private static final Logger log = LoggerFactory.getLogger(SupportTopicClusterService.class);

    /** 参与聚类的语料行上限（防御性：约 15 批 × 100，AI 调用量可控），取最近优先 */
    private static final int CORPUS_MAX = 1500;
    /** 聚类分批大小：单批喂给模型的问答行数（问题截断后单批字数可控） */
    private static final int BATCH_SIZE = 100;
    /** 单条问题进语料的截断长度（照工单描述 DESC_MAX=200 先例） */
    private static final int QUESTION_MAX = 200;
    /** 送二次归并的簇数上限（按 askId 数降序取前 N，照 TicketReportService 先例） */
    private static final int MERGE_MAX_CLUSTERS = 30;
    /** 单次 AI 调用的 max_tokens（glm 会先消耗在 thinking 上，需给足） */
    private static final int CHAT_MAX_TOKENS = 4096;
    /** days 参数边界：缺省 30，范围 7-90 截断（过窄无样本、过宽语料与调用量失控） */
    static final int DAYS_DEFAULT = 30;
    static final int DAYS_MIN = 7;
    static final int DAYS_MAX = 90;

    /** 系统提示词：统一角色与输出约束（照 TicketReportService.SYSTEM_PROMPT 口径） */
    private static final String SYSTEM_PROMPT =
            "你是质量部门的工单数据分析专家。输出为简体中文 Markdown 正文："
                    + "直接输出内容本身，不要用代码块包裹，不要客套话和开场白，"
                    + "数据结论必须基于给出的统计，不要编造数据。";

    /** 任务类型（TaskExecutor.type，前端轮询 task 状态用） */
    static final String TASK_TYPE = "support_topic_cluster";

    private static final ObjectMapper mapper = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final AiGatewayClient ai;
    private final TaskExecutor taskExecutor;

    public SupportTopicClusterService(JdbcTemplate jdbc, AiGatewayClient ai, TaskExecutor taskExecutor) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.taskExecutor = taskExecutor;
    }

    /** 一个热门问题主题簇（解析 AI 返回后，askId 已校验真实存在） */
    static class Cluster {
        final String topic;
        final List<Long> askIds = new ArrayList<>();

        Cluster(String topic) {
            this.topic = topic == null ? "" : topic.trim();
        }
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /**
     * 手动立即重聚类（控制器记审计，这里不重复记）：AI 未配置直接拒绝（可读异常，
     * 不白起任务）；days 缺省 30、范围 7-90 截断；返回任务 id 供页面轮询进度。
     */
    public long runNow(String user, int days) {
        requireConfigured();
        int d = clampDays(days);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("days", d);
        return taskExecutor.submit(TASK_TYPE, params, user, ctx -> run(ctx, user, d));
    }

    /** 测试入口：同步执行任务体（跳过异步队列；进度上报用无对应行 id，无落库副作用） */
    public void runForTest(String user, int days) {
        run(taskExecutor.new TaskContext(0), user, days);
    }

    /**
     * 任务体：语料 → 分批聚类 → 簇间归并 → 落库；异常上抛由 TaskExecutor 统一
     * markFailed（失败原因入库页面可见）。空语料也落一行空数组（有效结果，前端显示暂无数据）。
     */
    public void run(TaskExecutor.TaskContext ctx, String user, int days) {
        requireConfigured();
        int d = clampDays(days);
        long since = System.currentTimeMillis() - d * 24L * 3600_000L;

        ctx.progress(10, "收集近 " + d + " 天问答语料");
        // 取最近优先：id 降序 LIMIT（同窗口重跑时新行优先参与聚类）
        List<Map<String, Object>> asks = jdbc.queryForList(
                "SELECT id, user, customer, question FROM support_ask"
                        + " WHERE created_at >= ? ORDER BY id DESC LIMIT ?",
                since, CORPUS_MAX);
        if (asks.isEmpty()) {
            insertRow(d, 0, "[]", user);
            ctx.progress(100, "完成");
            log.info("主题聚类完成：窗口内无语料，落空结果（user={} days={}）", user, d);
            return;
        }

        Set<Long> knownIds = new HashSet<>();
        for (Map<String, Object> ask : asks) {
            knownIds.add(((Number) ask.get("id")).longValue());
        }

        // 分批聚类：单批失败记日志继续（不丢已解析批次），全部批次失败才上抛
        ctx.progress(30, "AI 分批聚类");
        List<Cluster> raw = new ArrayList<>();
        String lastError = null;
        int batches = (asks.size() + BATCH_SIZE - 1) / BATCH_SIZE;
        for (int i = 0; i < asks.size(); i += BATCH_SIZE) {
            List<Map<String, Object>> batch = asks.subList(i, Math.min(i + BATCH_SIZE, asks.size()));
            int batchNo = i / BATCH_SIZE + 1;
            ctx.progress(30 + 40 * (batchNo - 1) / batches, "AI 分批聚类 " + batchNo + "/" + batches + " 批");
            try {
                // 聚类调用带聚类模型覆盖（glm/deepseek/kimi 对 JSON 归并语料思考失控时切 doubao）
                // AI 语料脱敏（IT 整改）：历史提问可能含客户明文凭据（存量行），进 AI 前先脱敏
                String resp = ai.chat(user, SYSTEM_PROMPT, SensitiveDataSanitizer.redact(batchPrompt(batch)),
                        Collections.emptyList(), CHAT_MAX_TOKENS, ai.clusterModelBody());
                raw.addAll(parseClusters(resp, knownIds));
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                log.warn("主题聚类第 {} 批 AI 调用失败，跳过该批继续：{}", batchNo, lastError);
            }
        }
        if (raw.isEmpty() && lastError != null) {
            throw new IllegalStateException("主题聚类失败：" + lastError);
        }

        // 簇间二次归并（一次调用）：归并失败/解析为空时回退用原始簇（不丢已解析批次）
        List<Cluster> merged = raw;
        if (!raw.isEmpty()) {
            raw.sort((a, b) -> Integer.compare(b.askIds.size(), a.askIds.size()));
            List<Cluster> toMerge = new ArrayList<>(
                    raw.subList(0, Math.min(raw.size(), MERGE_MAX_CLUSTERS)));
            ctx.progress(80, "主题簇二次归并");
            try {
                String resp = ai.chat(user, SYSTEM_PROMPT, SensitiveDataSanitizer.redact(mergePrompt(toMerge)),
                        Collections.emptyList(), CHAT_MAX_TOKENS, ai.clusterModelBody());
                List<Cluster> parsed = parseClusters(resp, knownIds);
                if (!parsed.isEmpty()) {
                    merged = parsed;
                }
            } catch (Exception e) {
                log.warn("主题簇二次归并失败，使用原始簇：{}", e.getMessage());
            }
        }
        merged.sort((a, b) -> Integer.compare(b.askIds.size(), a.askIds.size()));

        ctx.progress(90, "聚类结果落库");
        insertRow(d, asks.size(), clustersJson(merged), user);
        ctx.progress(100, "完成");
        log.info("主题聚类完成：user={} days={} 语料 {} 行，{} 个簇", user, d, asks.size(), merged.size());
    }

    /** 最新一次聚类结果（无记录返回空 map，前端据此显示「尚未聚类」） */
    public Map<String, Object> latest() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, days, corpus_count, clusters_json, updated_by, updated_at"
                        + " FROM support_topic_cluster ORDER BY id DESC LIMIT 1");
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 全局 AI 配置预检查（runNow 快速失败 / 任务体 markFailed 语义共用）：信息可读定位配置入口 */
    private void requireConfigured() {
        if (!ai.isConfigured()) {
            throw new IllegalStateException("全局 AI 未配置：请先在「系统管理 → 全局配置」"
                    + "填写 AI Base URL、API Key 与模型名");
        }
    }

    /**
     * days 缺省 30，范围 7-90 截断。public：控制器触发重聚类记审计时也按此规则
     * 钳制文案（审计留痕须与实际执行口径一致，避免「记 5000 跑 90」的口径漂移）。
     */
    public static int clampDays(int days) {
        int d = days <= 0 ? DAYS_DEFAULT : days;
        return Math.max(DAYS_MIN, Math.min(DAYS_MAX, d));
    }

    /**
     * 聚类批次语料（照 TicketReportService.batchLines 行格式）：每行
     * 「#askId | user | customer | question 截 200 字」+ 归并指令（含「宁可少归并不要硬凑」）。
     */
    private static String batchPrompt(List<Map<String, Object>> batch) {
        StringBuilder sb = new StringBuilder("下面是智能支持的问答列表（每行：问答号 | 用户 | 客户 | 问题）：\n\n");
        for (Map<String, Object> ask : batch) {
            sb.append('#').append(ask.get("id"))
                    .append(" | ").append(orDash(ask.get("user")))
                    .append(" | ").append(orDash(ask.get("customer")))
                    .append(" | ").append(abbreviateQuestion(ask.get("question")));
            sb.append('\n');
        }
        sb.append("\n请把内容相似的问答归并成簇（主题相同的才归并，宁可少归并不要硬凑）。")
                .append("只输出 JSON 数组（不要代码块、不要解释），每个元素：")
                .append("{\"topic\":\"簇主题（15字内）\",\"askIds\":[问答号数组],\"common\":\"共性问题一句话\"}。")
                .append("没有相似簇时输出 []。");
        return sb.toString();
    }

    /** 单条问题截断：空白折叠 + 超 200 字截断加省略号（照 DESC_MAX 先例） */
    private static String abbreviateQuestion(Object question) {
        String q = question == null ? "" : String.valueOf(question).replaceAll("\\s+", " ").trim();
        if (q.length() > QUESTION_MAX) {
            q = q.substring(0, QUESTION_MAX) + "…";
        }
        return q;
    }

    private static String orDash(Object v) {
        String s = v == null ? "" : String.valueOf(v).trim();
        return s.isEmpty() ? "-" : s;
    }

    /** 二次归并输入：初步簇转回 Map 形式（与批次输出的 JSON 结构一致），归并指令照先例 */
    private static String mergePrompt(List<Cluster> toMerge) {
        List<Map<String, Object>> mergeInput = new ArrayList<>();
        for (Cluster c : toMerge) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", c.topic);
            m.put("askIds", c.askIds);
            mergeInput.add(m);
        }
        return "以下是初步归并的问答主题簇（JSON 数组，askIds 为问答号）：\n\n"
                + writeJson(mergeInput)
                + "\n\n请把主题相近的簇归并（合并 askIds 并去重、重写 topic），无相近簇的原样保留。"
                + "只输出 JSON 数组，格式与输入一致。";
    }

    /**
     * 宽松解析 AI 返回的簇 JSON（照 TicketReportService.parseClusters 容错口径）：
     * 剥掉代码块围栏、截取首个 [ 到最后一个 ]，topic 取文本，
     * askIds 只保留真实存在的问答号（其余丢弃），无有效 askId 的簇整簇丢弃。
     */
    private List<Cluster> parseClusters(String resp, Set<Long> knownIds) {
        List<Cluster> result = new ArrayList<>();
        String text = resp == null ? "" : resp.trim();
        int l = text.indexOf('[');
        int r = text.lastIndexOf(']');
        if (l < 0 || r <= l) {
            log.warn("AI 主题簇输出无 JSON 数组，忽略");
            return result;
        }
        try {
            JsonNode arr = mapper.readTree(text.substring(l, r + 1));
            if (!arr.isArray()) {
                return result;
            }
            for (JsonNode n : arr) {
                Cluster c = new Cluster(n.path("topic").asText("").trim());
                for (JsonNode id : n.path("askIds")) {
                    String s = id.asText("").replace("#", "").trim();
                    try {
                        long v = Long.parseLong(s);
                        if (knownIds.contains(v) && !c.askIds.contains(v)) {
                            c.askIds.add(v);
                        }
                    } catch (NumberFormatException ignored) {
                        // 非问答号的元素直接丢弃
                    }
                }
                if (!c.askIds.isEmpty()) {
                    result.add(c);
                }
            }
        } catch (Exception e) {
            log.warn("AI 主题簇输出解析失败，忽略：{}", e.getMessage());
        }
        return result;
    }

    /** 簇列表转落库 JSON：[{"topic","count","askIds"}]，count 按校验后 askIds 重算（AI 报数不可信） */
    private static String clustersJson(List<Cluster> clusters) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Cluster c : clusters) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", c.topic.isEmpty() ? "未命名簇" : c.topic);
            m.put("count", c.askIds.size());
            m.put("askIds", c.askIds);
            out.add(m);
        }
        return writeJson(out);
    }

    /** 每次重跑插新行（updated_at 供排序/展示，读取取最新一行） */
    private void insertRow(int days, int corpusCount, String clustersJson, String user) {
        jdbc.update("INSERT INTO support_topic_cluster"
                        + "(days, corpus_count, clusters_json, updated_by, updated_at) VALUES (?, ?, ?, ?, ?)",
                days, corpusCount, clustersJson, user, System.currentTimeMillis());
    }

    private static String writeJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return "[]";
        }
    }

}
