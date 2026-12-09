package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.TicketReportStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.TaskStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 定时 AI 摘要测试（spec-phase2 §5）：真实 SQLite + 假 AI，
 * 覆盖近 24h 三类工单（新增/已解决/待确认·待发布）进语料、type=summary 落库、
 * 窗口外工单排除、AI 配置缺失失败信息明确、定时入口无可用配置时跳过。
 */
class TicketSummaryServiceTest {

    private static final String USER = "tester";

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private TicketStore ticketStore;
    private TicketReportStore reportStore;
    private UserConfigStore userConfigStore;
    private GlobalConfigStore globalConfigStore;
    private FakeAi ai;
    private TaskExecutor taskExecutor;

    /** 捕获提示词与请求体附加字段的假 AI 网关（与真实行为一致：配置缺失抛 AiConfigException） */
    private static class FakeAi extends AiGatewayClient {
        String lastPrompt = "";
        Map<String, Object> lastExtraBody;
        private final GlobalConfigStore globalConfigStore;

        FakeAi(GlobalConfigStore globalConfigStore) {
            super(globalConfigStore);
            this.globalConfigStore = globalConfigStore;
        }

        @Override
        public String chat(String user, String system, String userText,
                           List<AiImage> images, int maxTokens, Map<String, Object> extraBody) {
            org.odyssey.model.GlobalConfig c = globalConfigStore.get();
            if (c.getAiBaseUrl() == null || c.getAiBaseUrl().trim().isEmpty()
                    || c.getAiApiKey() == null || c.getAiApiKey().trim().isEmpty()
                    || c.getAiModel() == null || c.getAiModel().trim().isEmpty()) {
                throw new AiConfigException("AI 配置不完整");
            }
            lastPrompt = userText;
            lastExtraBody = extraBody;
            return "fake-摘要";
        }
    }

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        ticketStore = new TicketStore(jdbc);
        reportStore = new TicketReportStore(jdbc);
        userConfigStore = new UserConfigStore(tempDir);
        globalConfigStore = new GlobalConfigStore(tempDir);
        taskExecutor = new TaskExecutor(new TaskStore(jdbc));
        ai = new FakeAi(globalConfigStore);
    }

    private TicketSummaryService newService() {
        return new TicketSummaryService(ticketStore, reportStore, ai, userConfigStore, taskExecutor);
    }

    /** 保存全局 AI 配置（Base URL/Key/模型名，限速 0）；user 参数仅为兼容旧签名 */
    private void saveAiConfig(String user) {
        org.odyssey.model.GlobalConfig c = new org.odyssey.model.GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:1/");
        c.setAiApiKey("k");
        c.setAiModel("m");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        globalConfigStore.save(c);
    }

    private void insertTicket(String uuid, int number, String name, long createTime,
                              String statusCategory, String statusName, String customer,
                              String product) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, ?, ?, '描述', ?, ?, '中', 'c-uuid', ?, ?, 1, 1)",
                uuid, number, name, statusCategory, statusName, customer, createTime);
        if (product != null) {
            jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_uuid, product_name)"
                    + " VALUES (?, 'p-uuid', ?)", uuid, product);
        }
    }

    /** 等后台任务落终态（最多 10 秒），返回任务状态 */
    private String awaitTask(long taskId) throws InterruptedException {
        TaskStore taskStore = new TaskStore(jdbc);
        for (int i = 0; i < 40; i++) {
            Map<String, Object> t = taskStore.get(taskId);
            String status = String.valueOf(t.get("status"));
            if (!"pending".equals(status) && !"running".equals(status)) {
                return status;
            }
            Thread.sleep(250);
        }
        return "timeout";
    }

    private static final long HOUR = 3600_000L;

    @Test
    void 摘要生成落库summary类型_三类工单进语料() throws InterruptedException {
        long now = System.currentTimeMillis();
        insertTicket("t-new", 381001, "新增：打印失败", now - HOUR, "to_do", "待办", "张三公司", "QMS");
        insertTicket("t-solved", 381002, "已解决：导出报错", now - 48 * HOUR, "done", "已解决", "李四公司", null);
        // 解决时间在窗口内（流转历史进入 done 类状态）
        jdbc.update("INSERT INTO ticket_history(ticket_uuid, send_time, operator_uuid,"
                + " field_name, old_value, new_value) VALUES ('t-solved', ?, 'u1', '状态',"
                + " '处理中', '已解决')", now - 2 * HOUR);
        insertTicket("t-confirm", 381003, "待确认：升级后校验", now - 30 * HOUR,
                "in_progress", "已打回待确认", "王五公司", "BPM");
        saveAiConfig(USER);

        TicketSummaryService service = newService();
        long taskId = service.runNow(USER);
        assertEquals("done", awaitTask(taskId));

        // 语料包含三类工单
        String prompt = ai.lastPrompt;
        assertTrue(prompt.contains("381001"), "近 24h 新增工单应进语料");
        assertTrue(prompt.contains("381002"), "近 24h 已解决工单应进语料（按解决时间）");
        assertTrue(prompt.contains("381003"), "待确认/待发布工单应进语料");

        // 落库：type=summary，状态 done，正文为 AI 回答
        List<Map<String, Object>> summaries = reportStore.listByType("summary", 10);
        assertEquals(1, summaries.size());
        assertEquals("done", summaries.get(0).get("status"));
        assertEquals("fake-摘要", reportStore.get(
                ((Number) summaries.get(0).get("id")).longValue()).get("content_md"));
    }

    @Test
    void 窗口外工单不进语料() throws InterruptedException {
        long now = System.currentTimeMillis();
        // 创建于 3 天前且解决于 3 天前：均不在近 24h 窗口
        insertTicket("t-old", 381004, "旧工单", now - 72 * HOUR, "done", "已解决", "张三公司", null);
        jdbc.update("INSERT INTO ticket_history(ticket_uuid, send_time, operator_uuid,"
                + " field_name, old_value, new_value) VALUES ('t-old', ?, 'u1', '状态',"
                + " '处理中', '已解决')", now - 72 * HOUR);
        saveAiConfig(USER);

        long taskId = newService().runNow(USER);
        awaitTask(taskId);

        assertTrue(!ai.lastPrompt.contains("381004"), "窗口外工单不进语料");
    }

    @Test
    void AI配置缺失_任务失败信息明确() throws InterruptedException {
        insertTicket("t-x", 381005, "打印失败", System.currentTimeMillis() - HOUR,
                "to_do", "待办", "张三公司", null);
        // 不给 tester 配置 AI：任务体不抛异常（兜底），失败落在报告行
        TicketSummaryService service = newService();
        long taskId = service.runNow(USER);
        awaitTask(taskId);

        List<Map<String, Object>> summaries = reportStore.listByType("summary", 10);
        assertEquals(1, summaries.size());
        assertEquals("failed", summaries.get(0).get("status"));
        String error = String.valueOf(summaries.get(0).get("error"));
        assertTrue(error.contains("AI 配置"), "失败原因应指明 AI 配置缺失：" + error);
    }

    @Test
    void 定时入口_没有任何AI配置时跳过_不落库() {
        // 数据库里有工单，但没有任何用户配置 AI → 定时触发直接跳过，不产生报告行
        insertTicket("t-y", 381006, "打印失败", System.currentTimeMillis() - HOUR,
                "to_do", "待办", "张三公司", null);
        newService().scheduledSummary();

        assertTrue(reportStore.listByType("summary", 10).isEmpty(), "无可用 AI 配置应跳过");
    }

    @Test
    void 配置摘要模型时覆盖请求体model() throws InterruptedException {
        // 全局配置的「摘要模型」仅覆盖摘要请求体里的 model，其他 AI 功能仍用主模型
        long now = System.currentTimeMillis();
        insertTicket("t-s", 381007, "打印失败", now - HOUR, "to_do", "待办", "张三公司", null);
        org.odyssey.model.GlobalConfig c = new org.odyssey.model.GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:1/");
        c.setAiApiKey("k");
        c.setAiModel("glm-5.3-flash");
        c.setAiSummaryModel("doubao-seed-2.1-lite");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        globalConfigStore.save(c);

        long taskId = newService().runNow(USER);
        assertEquals("done", awaitTask(taskId));

        assertNotNull(ai.lastExtraBody);
        assertEquals("doubao-seed-2.1-lite", ai.lastExtraBody.get("model"),
                "配置了摘要模型时请求体 model 应被覆盖");
    }

    @Test
    void 未配置摘要模型时不覆盖请求体model() throws InterruptedException {
        long now = System.currentTimeMillis();
        insertTicket("t-n", 381008, "导出报错", now - HOUR, "to_do", "待办", "李四公司", null);
        saveAiConfig(USER);

        long taskId = newService().runNow(USER);
        assertEquals("done", awaitTask(taskId));

        assertNotNull(ai.lastExtraBody);
        assertTrue(!ai.lastExtraBody.containsKey("model"), "未配置摘要模型不应覆盖请求体 model");
    }

    @Test
    void 分析报告与定时摘要按type隔离() {
        // 存量分析报告（默认 analysis）与定时摘要互不混列
        reportStore.create("{}", "tester");
        reportStore.create("{\"window\":24}", USER, "summary");

        List<Map<String, Object>> summaries = reportStore.listByType("summary", 10);
        assertEquals(1, summaries.size());
        List<Map<String, Object>> all = reportStore.list(10);
        assertEquals(2, all.size());
        assertEquals("analysis", all.get(1).get("type"), "存量 create 不传 type 默认 analysis");
        assertNotNull(all.get(0).get("type"));
    }
}
