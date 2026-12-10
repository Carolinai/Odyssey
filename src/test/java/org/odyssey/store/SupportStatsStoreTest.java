package org.odyssey.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能支持 M3 统计聚合层测试（spec-smart-support-m3 Task 3）：
 * - 有结论率 / 解决率分母口径（失败行进结论分母；mark 为 NULL/not_issue 不进解决分母）
 * - AVG 忽略旧行 NULL、SUM 用 COALESCE，AI 调用成功率 = Σai_rounds/(Σai_rounds+Σai_failed)
 * - 提问人数 distinct user、活跃用户 = 提问 ≥3 次；day/week 趋势分桶与筛选条件
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表迁移。
 */
@SpringBootTest
class SupportStatsStoreTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private SupportStatsStore store;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void 清表() {
        // 各用例预置独立数据，先清空避免行数互相干扰（测试库为临时目录独享，可放心清）
        jdbc.update("DELETE FROM support_ask_product");
        jdbc.update("DELETE FROM support_ask");
        // 转化口径用例涉及会话与消息
        jdbc.update("DELETE FROM chat_message");
        jdbc.update("DELETE FROM chat_session");
    }

    /**
     * 直插一行提问（不经 store，便于精确控制 created_at/mark/轮次等统计列）；
     * aiRounds/aiFailed/elapsedMs 传 null 模拟迁移前旧行（列值为 NULL）；
     * product 为命中产品线（单值，多产品线场景直接调多次），null 则不落子表
     */
    private void 插入提问(String user, long createdAt, int ok, String mark,
                         Long aiRounds, Long aiFailed, Long elapsedMs,
                         String customer, String model, String product) {
        jdbc.update("INSERT INTO support_ask(session_id, user, question, model, customer, ok, mark,"
                        + " ai_rounds, ai_failed, elapsed_ms, created_at)"
                        + " VALUES (NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                user, "测试提问-" + user, model, customer, ok, mark, aiRounds, aiFailed, elapsedMs, createdAt);
        if (product != null) {
            // 子表 ask_id 取本行自增 id（单线程预置无并发，MAX(id) 即本行）
            jdbc.update("INSERT INTO support_ask_product(ask_id, product)"
                    + " SELECT MAX(id), ? FROM support_ask", product);
        }
    }

    /** 今天零点起的毫秒时间戳（同一日内，day 趋势只 1 桶） */
    private long 今日() {
        return ZonedDateTime.of(2026, 12, 9, 12, 0, 0, 0, ZoneId.systemDefault())
                .toInstant().toEpochMilli();
    }

    /** 直插一个会话（kind/status/owner/created_by/ticket_number 可精确控制），返回 id */
    private long 插入会话(String kind, String status, String owner, String createdBy,
                         String ticketNumber) {
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at,"
                        + " kind, status, ticket_number, owner)"
                        + " VALUES ('统计会话', ?, ?, ?, ?, ?, ?, ?)",
                createdBy, 今日(), 今日(), kind, status, ticketNumber, owner);
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);
    }

    /** 给会话直插一条 user 消息（转化口径「非空会话」按 chat_message 存在判定） */
    private void 插入消息(long sessionId) {
        jdbc.update("INSERT INTO chat_message(session_id, role, content_md, created_at)"
                + " VALUES (?, 'user', '测试消息', ?)", sessionId, 今日());
    }

    /** 给会话直插一条提问（ask.user 即会话的提问人，转化筛选按其命中） */
    private void 插入会话提问(long sessionId, String user) {
        jdbc.update("INSERT INTO support_ask(session_id, user, question, ok, created_at)"
                + " VALUES (?, ?, '测试提问', 1, ?)", sessionId, user, 今日());
    }

    /** 直插一行带 token 消耗的提问（消耗聚合用；input/output/rounds 可为 null 模拟旧行） */
    private void 插入消耗提问(String user, Long inputTokens, Long outputTokens,
                             Long aiRounds, String model) {
        jdbc.update("INSERT INTO support_ask(user, question, ok, model, ai_rounds,"
                        + " input_tokens, output_tokens, created_at)"
                        + " VALUES (?, '消耗提问', 1, ?, ?, ?, ?, ?)",
                user, model, aiRounds, inputTokens, outputTokens, 今日());
    }

    @Test
    void 有结论率与解决率分母口径() {
        // 预置：6 行提问
        // ① ok=1 mark=resolved  ② ok=1 mark=unresolved  ③ ok=1 mark=NULL
        // ④ ok=0 mark=NULL（失败） ⑤ ok=1 mark=not_issue  ⑥ ok=0 mark=NULL
        // ai_rounds 3,2,1,null,2,1  ai_failed 0,0,0,null,0,1  elapsed_ms 1000,2000,3000,null,1500,500
        // user 分配：u1×①②③（提问 3 次 = 活跃用户），u2×④，u3×⑤⑥ → distinct user = 3
        long now = 今日();
        插入提问("u1", now, 1, "resolved", 3L, 0L, 1000L, null, null, null);
        插入提问("u1", now, 1, "unresolved", 2L, 0L, 2000L, null, null, null);
        插入提问("u1", now, 1, null, 1L, 0L, 3000L, null, null, null);
        插入提问("u2", now, 0, null, null, null, null, null, null, null);
        插入提问("u3", now, 1, "not_issue", 2L, 0L, 1500L, null, null, null);
        插入提问("u3", now, 0, null, 1L, 1L, 500L, null, null, null);

        Map<String, Object> r = store.overview(SupportStatsStore.Filter.of(null, null, null, null, null), "day");
        assertEquals(6L, r.get("totalAsks"));          // 失败也进分母
        assertEquals(4L, r.get("okAsks"));
        assertEquals(4.0 / 6, (Double) r.get("conclusionRate"), 1e-9);
        assertEquals(1L, r.get("resolvedCnt"));
        assertEquals(1L, r.get("unresolvedCnt"));
        assertEquals(0.5, (Double) r.get("resolveRate"), 1e-9);   // 1/(1+1)，not_issue 与 NULL 不进分母
    }

    @Test
    void 平均轮次耗时忽略NULL() {
        long now = 今日();
        插入提问("u1", now, 1, "resolved", 3L, 0L, 1000L, null, null, null);
        插入提问("u1", now, 1, "unresolved", 2L, 0L, 2000L, null, null, null);
        插入提问("u1", now, 1, null, 1L, 0L, 3000L, null, null, null);
        插入提问("u2", now, 0, null, null, null, null, null, null, null);
        插入提问("u3", now, 1, "not_issue", 2L, 0L, 1500L, null, null, null);
        插入提问("u3", now, 0, null, 1L, 1L, 500L, null, null, null);

        Map<String, Object> r = store.overview(SupportStatsStore.Filter.of(null, null, null, null, null), "day");
        assertEquals((3 + 2 + 1 + 2 + 1) / 5.0, (Double) r.get("avgRounds"), 1e-9);   // 旧行 NULL 不进均值
        assertEquals((1000 + 2000 + 3000 + 1500 + 500) / 5.0, (Double) r.get("avgElapsedMs"), 1e-9);
        assertEquals(9.0 / 10, (Double) r.get("aiCallSuccessRate"), 1e-9);    // Σrounds/(Σrounds+Σfailed)
        assertEquals(9L, r.get("aiRounds"));
        assertEquals(1L, r.get("aiFailed"));
        assertEquals(3L, r.get("askUsers"));           // 预置行共 3 个不同 user
        assertEquals(1L, r.get("activeUsers"));        // 仅 1 人提问 ≥3 次
    }

    @Test
    void 日周趋势分组与筛选() {
        // 预置两行不同日（created_at 差 >24h，同属一周）→ day 趋势 2 桶；user 筛选只命中一行
        // 周粒度同一周的两行合 1 桶
        long monday = ZonedDateTime.of(2026, 12, 7, 10, 0, 0, 0, ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        long wednesday = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        插入提问("trendA", monday, 1, null, 1L, 0L, 100L, null, null, null);
        插入提问("trendB", wednesday, 0, null, null, null, null, null, null, null);

        Map<String, Object> day = store.overview(
                SupportStatsStore.Filter.of(null, null, null, null, null), "day");
        List<Map<String, Object>> dayTrend = 趋势(day);
        assertEquals(2, dayTrend.size(), "两个不同日应分 2 桶");
        assertEquals(1L, dayTrend.get(0).get("asks"));
        assertEquals(1L, dayTrend.get(0).get("okAsks"));
        assertEquals(1L, dayTrend.get(1).get("asks"));
        assertEquals(0L, dayTrend.get(1).get("okAsks"), "失败行不进 okAsks");

        // user 筛选只命中一行（trendA 那天）
        Map<String, Object> only = store.overview(
                SupportStatsStore.Filter.of(null, null, "trendA", null, null), "day");
        assertEquals(1, 趋势(only).size(), "user 筛选后趋势只剩命中行所在桶");
        assertEquals(1L, only.get("totalAsks"));

        // 周粒度同一周的两行合 1 桶
        Map<String, Object> week = store.overview(
                SupportStatsStore.Filter.of(null, null, null, null, null), "week");
        List<Map<String, Object>> weekTrend = 趋势(week);
        assertEquals(1, weekTrend.size(), "同一周两行应合 1 桶");
        assertEquals(2L, weekTrend.get(0).get("asks"));

        // 非法粒度按 day 处理
        Map<String, Object> bogus = store.overview(
                SupportStatsStore.Filter.of(null, null, null, null, null), "month");
        assertEquals(2, 趋势(bogus).size(), "非法 granularity 应回落为 day");
    }

    /** Filter 其余三条件（customer/product/时间范围）与产品线子表 EXISTS 联动 */
    @Test
    void 客户产品线与时间范围筛选() {
        long now = 今日();
        long tomorrow = now + 48 * 3600 * 1000L;
        插入提问("fA", now, 1, null, 1L, 0L, 100L, "金斯瑞", "glm-5.3-flash", "env");
        插入提问("fB", now, 1, null, 1L, 0L, 100L, "其他客户", null, "env");
        插入提问("fC", tomorrow, 1, null, 1L, 0L, 100L, "金斯瑞", null, null);

        // customer 筛选
        assertEquals(2L, store.overview(
                SupportStatsStore.Filter.of(null, null, null, "金斯瑞", null), "day").get("totalAsks"));
        // product 筛选走 support_ask_product EXISTS（fA/fB 各落一行 env）
        assertEquals(2L, store.overview(
                SupportStatsStore.Filter.of(null, null, null, null, "env"), "day").get("totalAsks"));
        // customer + product 组合只命中 fA
        assertEquals(1L, store.overview(
                SupportStatsStore.Filter.of(null, null, null, "金斯瑞", "env"), "day").get("totalAsks"));
        // 时间上界排除明天那行
        assertEquals(2L, store.overview(
                SupportStatsStore.Filter.of(0L, now + 3600 * 1000L, null, null, null), "day")
                .get("totalAsks"));
    }

    // ------------------------------------------------------------------
    // Task 4：转化 / 分布 / 消耗聚合
    // ------------------------------------------------------------------

    /**
     * 转化口径只计非空支持会话（spec 统计纪律）：
     * - 会话 = kind='support' 且有 chat_message（空会话与 qa 会话都不进分母）；
     * - 转研发 = status='forwarded'（在途转发）；
     * - 转工单 = ticket_number 非空。
     */
    @Test
    void 转化口径只计非空支持会话() {
        // A：有消息 + forwarded → 转研发；B：有消息 + 回填工单 → 转工单
        long a = 插入会话("support", "forwarded", "u2", "u1", null);
        插入消息(a);
        long b = 插入会话("support", "open", "u1", "u1", "384198");
        插入消息(b);
        // C：support 但无消息（不进分母）；D：qa 会话有消息（不进分母）
        插入会话("support", "open", "u1", "u1", null);
        long d = 插入会话("qa", "open", "u1", "u1", null);
        插入消息(d);

        Map<String, Object> r = store.transform(SupportStatsStore.Filter.of(null, null, null, null, null));
        assertEquals(2L, r.get("totalSessions"));      // 空会话与 qa 会话都不进分母
        assertEquals(1L, r.get("escalatedSessions"));  // A：status='forwarded' 即转研发
        assertEquals(1L, r.get("ticketSessions"));
        assertEquals(0.5, (Double) r.get("escalateRate"), 1e-9);
        assertEquals(0.5, (Double) r.get("ticketRate"), 1e-9);
        // 状态分布按新状态值：计入的 2 个会话 = open 1（B）+ forwarded 1（A）
        assertEquals(2, ((List<?>) r.get("statusDist")).size());
        assertEquals(1L, 状态分布行(r, "open").get("n"));
        assertEquals(1L, 状态分布行(r, "forwarded").get("n"));
    }

    /** 转研发口径补全：转发后解决的历史会话（resolved 且 owner≠created_by）算转研发；自始自终自己解决的（owner=created_by）不算 */
    @Test
    void 转研发口径_转发后解决历史会话() {
        long e = 插入会话("support", "resolved", "u2", "u1", null);  // 转派给 u2 后解决 → 转研发
        插入消息(e);
        long f = 插入会话("support", "resolved", "u1", "u1", null);  // 自己创建自己解决 → 不算
        插入消息(f);

        Map<String, Object> r = store.transform(SupportStatsStore.Filter.of(null, null, null, null, null));
        assertEquals(2L, r.get("totalSessions"));
        assertEquals(1L, r.get("escalatedSessions"));
        assertEquals(0.5, (Double) r.get("escalateRate"), 1e-9);
    }

    /**
     * 转化的 user/customer/product 筛选按「该会话存在满足条件的提问」命中（会话级 EXISTS 口径，
     * 与分布/消耗的 ask 级筛选同语义）；无筛选条件的空会话照常进分母。
     * 分母 0 时比率为 null（Java 兜底，防 NaN 入 JSON）。
     */
    @Test
    void 转化筛选按会话提问命中() {
        long a = 插入会话("support", "open", "u1", "u1", null);
        插入消息(a);
        插入会话提问(a, "u1");
        long b = 插入会话("support", "open", "u2", "u2", null);
        插入消息(b);
        插入会话提问(b, "u2");

        // user 筛选只命中 u1 提问过的会话 a
        Map<String, Object> only = store.transform(
                SupportStatsStore.Filter.of(null, null, "u1", null, null));
        assertEquals(1L, only.get("totalSessions"));
        assertEquals(0L, only.get("escalatedSessions"));
        // 无命中（分母 0）→ 比率 null
        Map<String, Object> none = store.transform(
                SupportStatsStore.Filter.of(null, null, "不存在的人", null, null));
        assertEquals(0L, none.get("totalSessions"));
        assertEquals(null, none.get("escalateRate"));
    }

    /** 客户分布：customer 为 NULL/空白归「未识别」，不丢行（COALESCE(NULLIF(TRIM),'未识别')） */
    @Test
    void 客户未命中归未识别不丢行() {
        插入提问("u1", 今日(), 1, null, 1L, 0L, 100L, "金斯瑞", null, null);
        插入提问("u2", 今日(), 1, null, 1L, 0L, 100L, null, null, null);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dist = (List<Map<String, Object>>) store.distribution(
                SupportStatsStore.Filter.of(null, null, null, null, null)).get("byCustomer");
        assertEquals(2, dist.size(), "NULL 客户行归未识别，不丢行");
        assertEquals(1L, 分布行(dist, "金斯瑞").get("n"));
        assertEquals(1L, 分布行(dist, "未识别").get("n"));
    }

    /** 产品线分布走子表聚合：一条提问命中两个产品线（子表两行）→ byProduct 两行各 n=1 */
    @Test
    void 产品线分布走子表聚合() {
        插入提问("u1", 今日(), 1, null, 1L, 0L, 100L, null, null, "env");
        // 同一 ask 再落一条产品线（多产品线命中场景）
        jdbc.update("INSERT INTO support_ask_product(ask_id, product)"
                + " SELECT MAX(id), ? FROM support_ask", "打印");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byProduct = (List<Map<String, Object>>) store.distribution(
                SupportStatsStore.Filter.of(null, null, null, null, null)).get("byProduct");
        assertEquals(2, byProduct.size());
        assertEquals(1L, 分布行(byProduct, "env").get("n"));
        assertEquals(1L, 分布行(byProduct, "打印").get("n"));
    }

    /** 按人/按模型消耗聚合：SUM(input/output/rounds)，NULL tokens 旧行兜 0，NULL model 归「未知」 */
    @Test
    void 消耗按人与按模型聚合() {
        插入消耗提问("u1", 10L, 20L, 2L, "glm-5.3-flash");
        插入消耗提问("u1", 5L, 5L, 1L, null);           // NULL model → 未知
        插入消耗提问("u2", 7L, 3L, 1L, "glm-5.3-flash");
        插入消耗提问("u2", null, null, null, "glm-5.3-flash");  // 迁移前旧行：NULL tokens 兜 0

        Map<String, Object> r = store.consumption(SupportStatsStore.Filter.of(null, null, null, null, null));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byUserToken = (List<Map<String, Object>>) r.get("byUserToken");
        assertEquals(2, byUserToken.size());
        Map<String, Object> u1 = 分布行(byUserToken, "u1");
        assertEquals(15L, u1.get("inputTokens"));
        assertEquals(25L, u1.get("outputTokens"));
        assertEquals(3L, u1.get("aiRounds"));
        Map<String, Object> u2 = 分布行(byUserToken, "u2");
        assertEquals(7L, u2.get("inputTokens"));
        assertEquals(3L, u2.get("outputTokens"));
        assertEquals(1L, u2.get("aiRounds"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byModel = (List<Map<String, Object>>) r.get("byModel");
        assertEquals(2, byModel.size());
        Map<String, Object> glm = 分布行(byModel, "glm-5.3-flash");
        assertEquals(17L, glm.get("inputTokens"));
        assertEquals(23L, glm.get("outputTokens"));
        assertEquals(3L, glm.get("aiRounds"));
        Map<String, Object> unknown = 分布行(byModel, "未知");
        assertEquals(5L, unknown.get("inputTokens"));
        assertEquals(5L, unknown.get("outputTokens"));
        assertEquals(1L, unknown.get("aiRounds"));
    }

    /** options：三个 distinct 列表（筛选下拉数据源，不受筛选影响） */
    @Test
    void options取三个distinct列表() {
        插入提问("u1", 今日(), 1, null, 1L, 0L, 100L, "金斯瑞", null, "env");
        插入提问("u2", 今日(), 1, null, 1L, 0L, 100L, "其他客户", null, "打印");

        Map<String, Object> r = store.options();
        @SuppressWarnings("unchecked")
        List<String> users = (List<String>) r.get("users");
        @SuppressWarnings("unchecked")
        List<String> customers = (List<String>) r.get("customers");
        @SuppressWarnings("unchecked")
        List<String> products = (List<String>) r.get("products");
        assertEquals(2, users.size());
        assertTrue(users.contains("u1") && users.contains("u2"));
        assertEquals(2, customers.size());
        assertTrue(customers.contains("金斯瑞") && customers.contains("其他客户"));
        assertEquals(2, products.size());
        assertTrue(products.contains("env") && products.contains("打印"));
    }

    /**
     * 从聚合结果列表里按行键找行（找不到返回 null，断言时报 NPE 更直观）。
     * 行键随聚合维度而异：分布/按人行 = name，statusDist 行 = status，byModel 行 = model。
     */
    private static Map<String, Object> 分布行(List<Map<String, Object>> rows, String name) {
        for (Map<String, Object> row : rows) {
            Object key = row.containsKey("name") ? row.get("name")
                    : row.containsKey("status") ? row.get("status") : row.get("model");
            if (name.equals(String.valueOf(key))) {
                return row;
            }
        }
        return null;
    }

    /** 从 transform 的 statusDist 里按 status 找行 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> 状态分布行(Map<String, Object> transform, String status) {
        return 分布行((List<Map<String, Object>>) transform.get("statusDist"), status);
    }

    /** 从 overview 结果取 trend 列表 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> 趋势(Map<String, Object> overview) {
        return (List<Map<String, Object>>) overview.get("trend");
    }
}
