package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能支持 M3 统计看板聚合（spec-smart-support-m3 Task 3：流量 + 效果；Task 4：转化 + 分布 +
 * 消耗 + 筛选下拉。纯 SQL 聚合、无 AI 参与）。
 *
 * 口径约定（与控制器/前端契约对齐，Task 6 前端按此渲染）：
 * - 有结论率 = okAsks / totalAsks；失败行（ok=0）照常进分母——「有结论」指 agent 收口给出结论，成败不影响是否进分母
 * - 解决率 = resolvedCnt / (resolvedCnt + unresolvedCnt)；mark 为 NULL（未标记）或 not_issue（误报）不进分母
 * - ai_failed 语义：agent 外层 catch 进入处计一次——收口后收尾步骤（insertMessage/审计等）异常也计入，
 *   故 AI 调用成功率 = Σai_rounds / (Σai_rounds + Σai_failed)，理论上界 1
 * - 迁移前旧行的新列（ai_rounds/ai_failed/elapsed_ms 等）为 NULL：AVG 自动忽略 NULL 行，
 *   SUM 用 COALESCE 兜 0；比率分母为 0 时 Java 层置 null（JSON 输出「—」），AVG 结果判 null 后转 double 防 NaN 入 JSON
 * - 时间戳统一 Unix 毫秒，trend 分桶固定 UTC+8（created_at/1000 + 28800，与工单看板同口径；
 *   不用 localtime——容器时区不可控）；提问人数 = COUNT(DISTINCT a.user)；
 *   活跃用户 = 区间内提问 ≥3 次的用户数（流量 tiles 的「会话数」由 transform.totalSessions 提供，不在此聚合）
 */
@Component
public class SupportStatsStore {

    private final JdbcTemplate jdbc;

    public SupportStatsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- 筛选条件 ----------

    /** 统计筛选条件（均为可选；blank 视为不过滤），照 TicketStatsStore.Filter.trimToNull 模式 */
    public static class Filter {
        public Long from;       // 提问时间下界（毫秒，含）
        public Long to;         // 提问时间上界（毫秒，含）
        public String user;     // 提问人账号
        public String customer; // 客户名
        public String product;  // 产品线名（走 support_ask_product 子表 EXISTS）

        public static Filter of(Long from, Long to, String user, String customer, String product) {
            Filter f = new Filter();
            f.from = from;
            f.to = to;
            f.user = trimToNull(user);
            f.customer = trimToNull(customer);
            f.product = trimToNull(product);
            return f;
        }

        private static String trimToNull(String s) {
            if (s == null) return null;
            s = s.trim();
            return s.isEmpty() ? null : s;
        }

        /** 把筛选条件写进 where（以 a 为 support_ask 别名） */
        void apply(Where w) {
            if (from != null) w.add("a.created_at >= ?", from);
            if (to != null) w.add("a.created_at <= ?", to);
            applyAskFilters(w);
        }

        /**
         * 只加提问维度筛选（user/customer/product，不动时间）。
         * transform 端会话级筛选复用：时间按 cs.created_at（会话创建时间），
         * 其余三条件按「该会话存在满足条件的提问」的 EXISTS 口径命中（与分布/消耗
         * 的 ask 级筛选同语义），条件仍以 a 为 support_ask 别名生成。
         */
        void applyAskFilters(Where w) {
            if (user != null) w.add("a.user = ?", user);
            if (customer != null) w.add("a.customer = ?", customer);
            if (product != null) w.add("EXISTS (SELECT 1 FROM support_ask_product p"
                    + " WHERE p.ask_id = a.id AND p.product = ?)", product);
        }
    }

    /** WHERE 片段 + 按序参数的累积器（照 TicketStatsStore.Where 模式，避免手拼字符串与参数错位） */
    static class Where {
        final StringBuilder sql = new StringBuilder();
        final List<Object> args = new ArrayList<>();

        Where add(String cond, Object... a) {
            sql.append(" AND ").append(cond);
            for (Object o : a) args.add(o);
            return this;
        }
    }

    // ---------- 流量 + 效果总览 ----------

    /**
     * 流量 + 效果总览（一个筛选口径一次聚合）。granularity ∈ "day"/"week"（非法按 day）。
     * 返回键（Task 6 前端契约）：totalAsks, okAsks, conclusionRate, resolvedCnt, unresolvedCnt,
     * resolveRate, avgRounds, avgElapsedMs, aiRounds, aiFailed, aiCallSuccessRate,
     * askUsers, activeUsers, trend: [{bucket, asks, okAsks}]
     */
    public Map<String, Object> overview(Filter f, String granularity) {
        // 分桶表达式：day → 日期（YYYY-MM-DD）；week → 年+周号（%W 从周一起算）；其余取值一律按 day。
        // 与工单看板同口径（TicketStatsStore 先例 date(x/1000 + 28800,'unixepoch')），固定 UTC+8，
        // 不用 'localtime'——生产为 Docker 部署、容器时区不可控，localtime 会使北京时间 00:00–08:00 的提问落错日桶
        boolean week = "week".equalsIgnoreCase(granularity);
        String bucketExpr = week
                ? "strftime('%Y-%W', a.created_at/1000 + 28800, 'unixepoch')"
                : "date(a.created_at/1000 + 28800, 'unixepoch')";

        Where w = new Where();
        f.apply(w);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT COUNT(*) totalAsks,"
                        + " COALESCE(SUM(a.ok),0) okAsks,"
                        // 解决率分母只取 resolved/unresolved 两值：NULL（未标记）与 not_issue（误报）不进分母
                        + " SUM(CASE WHEN a.mark='resolved' THEN 1 ELSE 0 END) resolvedCnt,"
                        + " SUM(CASE WHEN a.mark='unresolved' THEN 1 ELSE 0 END) unresolvedCnt,"
                        // AVG 天然忽略 NULL 行（迁移前旧行不进均值），全 NULL 时结果为 NULL
                        + " AVG(a.ai_rounds) avgRounds,"
                        + " AVG(a.elapsed_ms) avgElapsedMs,"
                        + " COALESCE(SUM(a.ai_rounds),0) aiRounds,"
                        + " COALESCE(SUM(a.ai_failed),0) aiFailed"
                        + " FROM support_ask a WHERE 1=1" + w.sql, w.args.toArray());

        long totalAsks = asLong(row.get("totalAsks"));
        long okAsks = asLong(row.get("okAsks"));
        long resolvedCnt = asLong(row.get("resolvedCnt"));
        long unresolvedCnt = asLong(row.get("unresolvedCnt"));
        long aiRounds = asLong(row.get("aiRounds"));
        long aiFailed = asLong(row.get("aiFailed"));
        // 比率 Java 层算：分母 0 置 null（前端「—」）；ai_failed 含收尾步骤异常，成功率 ≤ 1
        Double conclusionRate = totalAsks == 0 ? null : okAsks * 1.0 / totalAsks;
        Double resolveRate = resolvedCnt + unresolvedCnt == 0
                ? null : resolvedCnt * 1.0 / (resolvedCnt + unresolvedCnt);
        Double aiCallSuccessRate = aiRounds + aiFailed == 0
                ? null : aiRounds * 1.0 / (aiRounds + aiFailed);

        // 提问人数：区间内有提问行为的 distinct user（NULL user 行不计入）
        Long askUsers = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT a.user) FROM support_ask a WHERE 1=1" + w.sql,
                Long.class, w.args.toArray());
        // 活跃用户口径：区间内提问 ≥3 次的用户数（与提问人数同筛选条件；
        // 内层排除 NULL user，与 askUsers 的 COUNT(DISTINCT a.user) 忽略 NULL 行为对称）
        Long activeUsers = jdbc.queryForObject(
                "SELECT COUNT(*) FROM (SELECT a.user FROM support_ask a WHERE 1=1" + w.sql
                        + " AND a.user IS NOT NULL GROUP BY a.user HAVING COUNT(*) >= 3)",
                Long.class, w.args.toArray());

        // 趋势分桶：GROUP BY/ORDER BY 复用同一表达式（bucket 无参数，重复展开安全）
        List<Map<String, Object>> trend = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT " + bucketExpr + " bucket, COUNT(*) asks,"
                        + " COALESCE(SUM(a.ok),0) okAsks"
                        + " FROM support_ask a WHERE 1=1" + w.sql
                        + " GROUP BY " + bucketExpr + " ORDER BY " + bucketExpr,
                w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bucket", r.get("bucket"));
            m.put("asks", asLong(r.get("asks")));
            m.put("okAsks", asLong(r.get("okAsks")));
            trend.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalAsks", totalAsks);
        out.put("okAsks", okAsks);
        out.put("conclusionRate", conclusionRate);
        out.put("resolvedCnt", resolvedCnt);
        out.put("unresolvedCnt", unresolvedCnt);
        out.put("resolveRate", resolveRate);
        out.put("avgRounds", asDouble(row.get("avgRounds")));
        out.put("avgElapsedMs", asDouble(row.get("avgElapsedMs")));
        out.put("aiRounds", aiRounds);
        out.put("aiFailed", aiFailed);
        out.put("aiCallSuccessRate", aiCallSuccessRate);
        out.put("askUsers", askUsers == null ? 0L : askUsers);
        out.put("activeUsers", activeUsers == null ? 0L : activeUsers);
        out.put("trend", trend);
        return out;
    }

    // ---------- 转化（spec-smart-support-m3 Task 4，M2.1 新状态机 open→forwarded→resolved） ----------

    /**
     * 转化聚合（口径引用 spec 统计纪律，与 brief/前端契约逐字对齐）：
     * - 会话 = chat_session cs WHERE kind='support' AND 有 chat_message（空会话不进分母，
     *   qa 会话按 kind 排除）；
     * - 转研发 = status='forwarded'（在途转发）OR（status='resolved' AND owner 非空且
     *   owner≠created_by）（转发后解决的历史会话；自始至终自己解决的不算）；
     * - 转工单 = ticket_number 非空；状态分布按新状态值 open/forwarded/resolved；
     * - 筛选：from/to 按 cs.created_at（会话创建时间）；user/customer/product 按
     *   「该会话存在满足条件的提问」的会话级 EXISTS 命中（Filter.applyAskFilters 复用）。
     * 一条 GROUP BY status 的 SQL 同时产出计数与状态分布，比率 Java 算（分母 0 → null）。
     * 返回键（Task 6 前端契约）：totalSessions, escalatedSessions, ticketSessions,
     * escalateRate, ticketRate, statusDist: [{status, n}]
     */
    public Map<String, Object> transform(Filter f) {
        // 会话级筛选组装：基础条件 + 时间（cs.created_at）+ 提问维度（EXISTS support_ask a）
        Where inner = new Where();
        f.applyAskFilters(inner);
        StringBuilder where = new StringBuilder(" AND cs.kind = 'support'"
                + " AND EXISTS (SELECT 1 FROM chat_message m WHERE m.session_id = cs.id)");
        List<Object> args = new ArrayList<>();
        if (f.from != null) {
            where.append(" AND cs.created_at >= ?");
            args.add(f.from);
        }
        if (f.to != null) {
            where.append(" AND cs.created_at <= ?");
            args.add(f.to);
        }
        if (inner.sql.length() > 0) {
            // 提问维度筛选包进会话级 EXISTS（inner.sql 以 " AND " 开头，直接拼接）
            where.append(" AND EXISTS (SELECT 1 FROM support_ask a"
                    + " WHERE a.session_id = cs.id").append(inner.sql).append(")");
            args.addAll(inner.args);
        }

        // 单条 SQL：按状态分组，每组算本组会话数 / 转研发数 / 转工单数，Java 汇总
        //（状态列旧行可能为 NULL，按 open 兜底；GROUP BY cs.status 使 NULL 行合为一组）
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT cs.status status, COUNT(*) n,"
                        + " SUM(CASE WHEN cs.status = 'forwarded' OR (cs.status = 'resolved'"
                        + "   AND cs.owner IS NOT NULL AND cs.owner != cs.created_by)"
                        + "  THEN 1 ELSE 0 END) esc,"
                        + " SUM(CASE WHEN cs.ticket_number IS NOT NULL THEN 1 ELSE 0 END) tkt"
                        + " FROM chat_session cs WHERE 1=1" + where
                        + " GROUP BY cs.status", args.toArray());

        long totalSessions = 0;
        long escalatedSessions = 0;
        long ticketSessions = 0;
        List<Map<String, Object>> statusDist = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long n = asLong(r.get("n"));
            totalSessions += n;
            escalatedSessions += asLong(r.get("esc"));
            ticketSessions += asLong(r.get("tkt"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", r.get("status") == null ? "open" : String.valueOf(r.get("status")));
            m.put("n", n);
            statusDist.add(m);
        }
        // 状态分布按新状态值固定排序（open → forwarded → resolved，其余取值排后）
        statusDist.sort((a, b) -> {
            int pa = statusOrder(String.valueOf(a.get("status")));
            int pb = statusOrder(String.valueOf(b.get("status")));
            return pa != pb ? Integer.compare(pa, pb)
                    : String.valueOf(a.get("status")).compareTo(String.valueOf(b.get("status")));
        });

        Double escalateRate = totalSessions == 0 ? null : escalatedSessions * 1.0 / totalSessions;
        Double ticketRate = totalSessions == 0 ? null : ticketSessions * 1.0 / totalSessions;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalSessions", totalSessions);
        out.put("escalatedSessions", escalatedSessions);
        out.put("ticketSessions", ticketSessions);
        out.put("escalateRate", escalateRate);
        out.put("ticketRate", ticketRate);
        out.put("statusDist", statusDist);
        return out;
    }

    /** 状态分布固定排序序号：open → forwarded → resolved → 其余 */
    private static int statusOrder(String status) {
        switch (status) {
            case "open": return 0;
            case "forwarded": return 1;
            case "resolved": return 2;
            default: return 3;
        }
    }

    // ---------- 分布（Task 4，三条 GROUP BY，与 overview 同一套筛选口径） ----------

    /**
     * 分布聚合（按提问人 / 按客户 / 按产品线，均以 support_ask 为行集）。
     * 返回键（Task 6 前端契约）：byUser: [{name, n}], byCustomer: [{name, n}], byProduct: [{name, n}]
     * - byUser：NULL user 旧行不进分布（与 overview.askUsers 的 COUNT(DISTINCT a.user)
     *   忽略 NULL 口径一致）；name 先为账号，控制器经 UserNameStore 换展示名；
     * - byCustomer：NULL/空白客户归「未识别」，不丢行（COALESCE(NULLIF(TRIM(a.customer),''),'未识别')）；
     * - byProduct：走 support_ask_product 子表聚合，一条提问命中多产品线在各线重复计入。
     * 全部按 n 倒序、同 n 按名称升序。
     */
    public Map<String, Object> distribution(Filter f) {
        Where w = new Where();
        f.apply(w);

        // COUNT/SUM 的 SQLite JDBC 返回类型不统一（Integer/Long），统一 asLong 归一化为 Long
        List<Map<String, Object>> byUser = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT a.user name, COUNT(*) n"
                        + " FROM support_ask a WHERE 1=1" + w.sql
                        + " AND a.user IS NOT NULL"
                        + " GROUP BY a.user ORDER BY n DESC, a.user", w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r.get("name"));
            m.put("n", asLong(r.get("n")));
            byUser.add(m);
        }

        String customerExpr = "COALESCE(NULLIF(TRIM(a.customer),''),'未识别')";
        List<Map<String, Object>> byCustomer = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT " + customerExpr + " name, COUNT(*) n"
                        + " FROM support_ask a WHERE 1=1" + w.sql
                        + " GROUP BY " + customerExpr + " ORDER BY n DESC, name", w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r.get("name"));
            m.put("n", asLong(r.get("n")));
            byCustomer.add(m);
        }

        List<Map<String, Object>> byProduct = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT p.product name, COUNT(*) n"
                        + " FROM support_ask a JOIN support_ask_product p ON p.ask_id = a.id"
                        + " WHERE 1=1" + w.sql
                        + " GROUP BY p.product ORDER BY n DESC, name", w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r.get("name"));
            m.put("n", asLong(r.get("n")));
            byProduct.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byUser", byUser);
        out.put("byCustomer", byCustomer);
        out.put("byProduct", byProduct);
        return out;
    }

    // ---------- 消耗（Task 4，按人 / 按模型两条 GROUP BY） ----------

    /**
     * 消耗聚合（token 消耗与 AI 轮次，均以 support_ask 为行集，与 overview 同一套筛选口径）。
     * 返回键（Task 6 前端契约）：byUserToken: [{name, inputTokens, outputTokens, aiRounds}],
     * byModel: [{model, inputTokens, outputTokens, aiRounds}]
     * - SUM 用 COALESCE 兜 0（迁移前旧行 NULL tokens 不丢行、计 0）；
     * - byUserToken 只取非 NULL user 行（消耗归属人不明的不进按人榜）；
     * - byModel 的 NULL model 归「未知」（COALESCE(a.model,'未知')）；
     * - name 先为账号，控制器经 UserNameStore 换展示名；均按 token 合计倒序。
     */
    public Map<String, Object> consumption(Filter f) {
        Where w = new Where();
        f.apply(w);

        String sumCols = "COALESCE(SUM(a.input_tokens),0) inputTokens,"
                + " COALESCE(SUM(a.output_tokens),0) outputTokens,"
                + " COALESCE(SUM(a.ai_rounds),0) aiRounds";
        String tokenSumDesc = " ORDER BY COALESCE(SUM(a.input_tokens),0)"
                + " + COALESCE(SUM(a.output_tokens),0) DESC, ";

        // COUNT/SUM 的 SQLite JDBC 返回类型不统一（Integer/Long），统一 asLong 归一化为 Long
        List<Map<String, Object>> byUserToken = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT a.user name," + sumCols
                        + " FROM support_ask a WHERE 1=1" + w.sql
                        + " AND a.user IS NOT NULL"
                        + " GROUP BY a.user" + tokenSumDesc + "a.user", w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", r.get("name"));
            m.put("inputTokens", asLong(r.get("inputTokens")));
            m.put("outputTokens", asLong(r.get("outputTokens")));
            m.put("aiRounds", asLong(r.get("aiRounds")));
            byUserToken.add(m);
        }

        String modelExpr = "COALESCE(a.model,'未知')";
        List<Map<String, Object>> byModel = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT " + modelExpr + " model," + sumCols
                        + " FROM support_ask a WHERE 1=1" + w.sql
                        + " GROUP BY " + modelExpr + tokenSumDesc + "model", w.args.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", r.get("model"));
            m.put("inputTokens", asLong(r.get("inputTokens")));
            m.put("outputTokens", asLong(r.get("outputTokens")));
            m.put("aiRounds", asLong(r.get("aiRounds")));
            byModel.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byUserToken", byUserToken);
        out.put("byModel", byModel);
        return out;
    }

    // ---------- 筛选下拉选项（Task 4，不受筛选影响） ----------

    /**
     * 筛选下拉数据源（三个 distinct 列表，不受筛选影响，照 TicketStatsStore.filterOptions 模式）：
     * users 取 a.user 账号（筛选值口径，前端可用 /api/support/users/names 换展示名渲染）；
     * customers 取非空白 a.customer（不含「未识别」兜底值——那是分布展示口径，
     * 拿它当筛选值 a.customer = '未识别' 会恒不命中）；products 取子表 distinct。
     * 返回键（Task 6 前端契约）：users, customers, products
     */
    public Map<String, Object> options() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", jdbc.queryForList(
                "SELECT DISTINCT a.user FROM support_ask a"
                        + " WHERE a.user IS NOT NULL AND TRIM(a.user) != ''"
                        + " ORDER BY a.user", String.class));
        out.put("customers", jdbc.queryForList(
                "SELECT DISTINCT a.customer FROM support_ask a"
                        + " WHERE a.customer IS NOT NULL AND TRIM(a.customer) != ''"
                        + " ORDER BY a.customer", String.class));
        out.put("products", jdbc.queryForList(
                "SELECT DISTINCT p.product FROM support_ask_product p"
                        + " WHERE p.product IS NOT NULL AND TRIM(p.product) != ''"
                        + " ORDER BY p.product", String.class));
        return out;
    }

    // ---------- 内部工具 ----------

    /** SQLite 数值列统一转 long（COUNT/SUM 可能返回 Integer 或 Long） */
    private static long asLong(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }

    /** AVG 结果转 double；NULL（无有效样本）原样返回 null，防 NaN 入 JSON */
    private static Double asDouble(Object o) {
        return o == null ? null : ((Number) o).doubleValue();
    }
}
