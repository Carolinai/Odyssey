package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.GlobalConfig;
import org.odyssey.model.UserConfig;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.TaskStore;
import org.odyssey.store.TicketReportStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStatsStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 报告生成服务测试：真实 SQLite + 本地假网关，覆盖
 * 章节组装、簇工单号校验（幻觉号剔除）、簇间归并、空范围失败与 AI 失败落库。
 */
class TicketReportServiceTest {

    @TempDir
    Path tempDir;

    private static final String TEST_USER = "tester";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private JdbcTemplate jdbc;
    private TicketReportStore reportStore;
    private TicketReportService service;
    private TaskExecutor.TaskContext ctx;
    private final AtomicInteger hits = new AtomicInteger();
    /** 假网关收到的全部请求体（多模态块断言用） */
    private final ConcurrentLinkedQueue<String> bodies = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUp() throws IOException {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        reportStore = new TicketReportStore(jdbc);
        TicketStatsStore statsStore = new TicketStatsStore(jdbc);

        // 全局 AI 配置指向假网关（限速 0：测试不限速）；个人配置仅承载 ONES Cookie（留空）
        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:1/"); // startGateway 里会改成真实端口后重存
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        aiConfigStore.save(c);
        AiGatewayClient ai = new AiGatewayClient(aiConfigStore);

        FakeOnes ones = new FakeOnes();
        service = new TicketReportService(statsStore, reportStore, ai, new UserConfigStore(tempDir),
                new TicketImageStore(tempDir, ones), ones);
        // TaskContext 仅用于进度上报，包级构造；id=1 无对应行时更新是空操作
        TaskExecutor taskExecutor = new TaskExecutor(new TaskStore(jdbc));
        ctx = taskExecutor.new TaskContext(1);

        insertTickets();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 3 张夹具工单：101/102 登录类（QMS）、103 导出类（TMS），用于簇归并断言 */
    private void insertTickets() {
        insertTicket("t1", 101, "登录失败", "登录时提示密码错误，重试多次无效", "正大天晴", "QMS");
        insertTicket("t2", 102, "登录超时", "登录页面一直转圈超时", "澳斯康", "QMS");
        insertTicket("t3", 103, "导出报错", "导出报表时提示系统错误", "甘李", "TMS");
    }

    private void insertTicket(String uuid, int number, String name, String desc,
                              String customer, String product) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, assign_uuid, assign_name, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, ?, ?, ?, 'done', '已解决', '中', 'u1', '张三', ?, ?, ?, ?, ?)",
                uuid, number, name, desc, customer + "-uuid", customer,
                System.currentTimeMillis(), System.currentTimeMillis(), System.currentTimeMillis());
        jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_name) VALUES (?, ?)", uuid, product);
    }

    /** 起假网关：entries 依次是 "状态码:响应体"（同 AiGatewayClientTest），最后一个复用；配置带 ONES Cookie */
    private void startGateway(String... entries) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger idx = new AtomicInteger();
        server.createContext("/v1/messages", exchange -> {
            hits.incrementAndGet();
            try (java.io.InputStream in = exchange.getRequestBody();
                 java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                bodies.add(buf.toString("UTF-8"));
            }
            String[] parts = entries[Math.min(idx.getAndIncrement(), entries.length - 1)].split(":", 2);
            byte[] body = parts[1].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(parts[0]), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        // 配置的 Base URL 依赖端口，起完服务后再存一次；ONES Cookie 仍为个人配置
        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        aiConfigStore.save(c);
        UserConfigStore configStore = new UserConfigStore(tempDir);
        UserConfig u = new UserConfig();
        u.setOnesCookie("ones-uid=x");
        configStore.save(TEST_USER, u);
    }

    /** 重存不带 ONES Cookie 的场景（Cookie 缺失降级测试用）：全局 AI 配置照常，个人 Cookie 留空 */
    private void saveConfigWithoutCookie() {
        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        aiConfigStore.save(c);
        UserConfigStore configStore = new UserConfigStore(tempDir);
        configStore.save(TEST_USER, new UserConfig());
    }

    /** 假 ONES 客户端：批量附件列表每单恒返回一张 PNG（同 InsightServiceTest 模式） */
    static class FakeOnes extends OnesClient {
        @Override
        public Map<String, List<OnesClient.OnesAttachment>> fetchTaskAttachmentsBatch(
                String cookie, List<String> taskUuids) {
            Map<String, List<OnesClient.OnesAttachment>> map = new LinkedHashMap<>();
            for (String uuid : taskUuids) {
                OnesClient.OnesAttachment a = new OnesClient.OnesAttachment();
                a.setUuid("att1");
                a.setName("image.png");
                a.setSize(5);
                map.put(uuid, Collections.singletonList(a));
            }
            return map;
        }

        @Override
        public OnesClient.OnesAttachment fetchAttachment(String cookie, String attachmentUuid) {
            OnesClient.OnesAttachment a = new OnesClient.OnesAttachment();
            a.setUuid(attachmentUuid);
            a.setName("image.png");
            a.setMime("image/png");
            a.setUrl("http://ones.example/file");
            return a;
        }

        @Override
        public byte[] downloadFile(String cookie, String url) {
            return new byte[]{1, 2, 3, 4, 5};
        }
    }

    /** Anthropic 格式响应（仅 text 块）：经 Jackson 序列化避免手工转义 */
    private static String reply(String text) throws Exception {
        Map<String, Object> resp = new LinkedHashMap<>();
        List<Map<String, String>> content = new ArrayList<>();
        Map<String, String> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text);
        content.add(block);
        resp.put("content", content);
        resp.put("stop_reason", "end_turn");
        Map<String, Integer> usage = new LinkedHashMap<>();
        usage.put("input_tokens", 10);
        usage.put("output_tokens", 20);
        resp.put("usage", usage);
        return MAPPER.writeValueAsString(resp);
    }

    private static TicketStatsStore.Filter allFilter() {
        return TicketStatsStore.Filter.of(null, null, null, null, null, null, null, null, null);
    }

    private static Map<String, Object> defaultParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("from", null);
        params.put("to", null);
        params.put("product", null);
        params.put("customer", null);
        params.put("status_name", null);
        return params;
    }

    @Test
    void generatesFullReportWithMergedClusters() throws Exception {
        // 调用顺序：总结 → 维度 → 建议 → 分批聚类（3 张一批）→ 簇间归并
        startGateway(
                "200:" + reply("## 工单情况总结\n本期共 3 单。"),
                "200:" + reply("## 维度分析\nQMS 占三分之二。"),
                "200:" + reply("## 优化建议\n### 项目优化建议\n加强登录模块排查。"),
                // 批次聚类：一个真实簇 + 一个含幻觉工单号（999）的簇（应被剔除）
                "200:" + reply("```json\n[{\"topic\":\"登录类\",\"numbers\":[101,102],"
                        + "\"common\":\"登录异常\"},{\"topic\":\"幻觉簇\",\"numbers\":[999]}]\n```"),
                // 归并：合并为 3 单的簇，numbers 混用字符串与数字写法
                "200:" + reply("[{\"topic\":\"登录与导出问题\",\"numbers\":[\"#101\",\"#102\",103],"
                        + "\"common\":\"客户端异常提示不清\"}]"));

        service.run(ctx, TEST_USER, allFilter(), defaultParams(), false);

        assertEquals(5, hits.get());
        List<Map<String, Object>> list = reportStore.list(10);
        assertEquals(1, list.size());
        assertEquals("done", list.get(0).get("status"));

        long reportId = ((Number) list.get(0).get("id")).longValue();
        String md = (String) reportStore.get(reportId).get("content_md");
        // 三个章节齐全
        assertTrue(md.contains("## 工单情况总结"));
        assertTrue(md.contains("## 维度分析"));
        assertTrue(md.contains("## 优化建议"));
        // Meta 头：默认近六个月 + 工单量
        assertTrue(md.contains("近六个月"));
        assertTrue(md.contains("工单量：3 张"));
        // 相似簇：归并后主题、全部真实工单号、共性问题
        assertTrue(md.contains("### 登录与导出问题（3 单）"));
        assertTrue(md.contains("#101"));
        assertTrue(md.contains("#103"));
        assertTrue(md.contains("客户端异常提示不清"));
        // 幻觉工单号不出现
        assertFalse(md.contains("999"));
        // 关闭截图分析（默认）：行为与一期一致，不得发 image 块
        assertTrue(bodies.stream().noneMatch(b -> b.contains("\"type\":\"image\"")),
                "关闭开关不应发 image 块");
    }

    @Test
    void 聚类模型覆盖聚类请求的model_其余章节仍用主模型() throws Exception {
        startGateway(
                "200:" + reply("## 工单情况总结\n3 单。"),
                "200:" + reply("## 维度分析\n正常。"),
                "200:" + reply("## 优化建议\n略。"),
                "200:" + reply("[{\"topic\":\"登录类\",\"numbers\":[101,102],\"common\":\"登录异常\"}]"),
                "200:" + reply("[{\"topic\":\"登录类\",\"numbers\":[101,102],\"common\":\"登录异常\"}]"));
        // 重存配置：聚类模型覆盖为 doubao-test（主模型 glm-test 不变）
        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        c.setAiClusterModel("doubao-test");
        aiConfigStore.save(c);

        service.run(ctx, TEST_USER, allFilter(), defaultParams(), false);

        // 聚类/归并两次调用的 model 为聚类模型；总结/维度/建议仍走主模型
        assertTrue(bodies.stream().anyMatch(b -> b.contains("归并成簇")
                        && b.contains("\"model\":\"doubao-test\"")),
                "聚类批次应用聚类模型，实际：" + bodies.size() + " 个请求");
        assertTrue(bodies.stream().noneMatch(b -> b.contains("归并成簇")
                        && b.contains("\"model\":\"glm-test\"")),
                "配置聚类模型后聚类批次不应走主模型");
        assertTrue(bodies.stream().anyMatch(b -> b.contains("工单情况总结")
                        && b.contains("\"model\":\"glm-test\"")),
                "总结章节仍用主模型");
    }

    @Test
    void 包含截图分析时纯图工单截图进语料() throws Exception {
        // t4/t5 纯图、t6 图文混合（不参与截图分析）；批次大小 20 → 2 张截图一批一次调用
        startGateway(
                "200:" + reply("## 工单情况总结\n3 单。"),
                "200:" + reply("## 维度分析\n正常。"),
                "200:" + reply("## 优化建议\n### 项目优化建议\n略。"),
                "200:" + reply("### #104 白屏\n现象：打开后白屏。"),
                "200:" + reply("[{\"topic\":\"登录类\",\"numbers\":[101,102],\"common\":\"登录异常\"}]"),
                "200:" + reply("[{\"topic\":\"登录类\",\"numbers\":[101,102],\"common\":\"登录异常\"}]"));
        insertTicket("t4", 104, "页面白屏", "[image]", "甘李", "TMS");
        insertTicket("t5", 105, "打印异常", "[image]", "甘李", "TMS");
        insertTicket("t6", 106, "导出失败", "导出报错 [image]", "甘李", "TMS");

        service.run(ctx, TEST_USER, allFilter(), defaultParams(), true);

        assertEquals(6, hits.get());   // 总结 + 维度 + 建议 + 截图 1 批 + 聚类 + 归并
        assertTrue(bodies.stream().anyMatch(b -> b.contains("\"type\":\"image\"")),
                "开启开关应发 image 块");
        assertTrue(bodies.stream().anyMatch(b -> b.contains(Base64.getEncoder().encodeToString(
                new byte[]{1, 2, 3, 4, 5}))), "image 块应含截图 base64");

        List<Map<String, Object>> list = reportStore.list(10);
        String md = (String) reportStore.get(
                ((Number) list.get(0).get("id")).longValue()).get("content_md");
        assertTrue(md.contains("## 截图分析"), "报告应含截图分析章节");
        assertTrue(md.contains("#104"), "截图分析应含纯图工单号");
        assertFalse(md.contains("#106"), "图文混合工单不参与截图分析");
    }

    @Test
    void 截图达上限时按时间优先截断并注明() throws Exception {
        startGateway(
                "200:" + reply("## 工单情况总结\n若干。"),
                "200:" + reply("## 维度分析\n正常。"),
                "200:" + reply("## 优化建议\n略。"),
                "200:" + reply("### 批次分析\n略。"),
                "200:" + reply("[]"),
                "200:" + reply("[]"));
        // 5 张纯图工单，上限 3 张 → 前 3 张分析、后 2 张注明截断
        for (int i = 0; i < 5; i++) {
            insertTicket("ti" + i, 300 + i, "纯图工单" + i, "[image]", "甘李", "TMS");
        }

        service.runImages(ctx, TEST_USER, allFilter(), defaultParams(), true, 3);

        List<Map<String, Object>> list = reportStore.list(10);
        String md = (String) reportStore.get(
                ((Number) list.get(0).get("id")).longValue()).get("content_md");
        assertTrue(md.contains("## 截图分析"), "应含截图分析章节");
        assertTrue(md.contains("上限") && md.contains("未纳入"),
                "截断时应在报告中注明，实际：" + md.substring(md.indexOf("## 截图分析"),
                        Math.min(md.length(), md.indexOf("## 截图分析") + 400)));
        // reportTickets 按创建时间/工单号排序（新在前）：带图的截图批次请求应含前 3 张、不含被截断工单
        String imageBatch = null;
        for (String b : bodies) {
            if (b.contains("\"type\":\"image\"")) {
                imageBatch = b;
            }
        }
        assertTrue(imageBatch != null, "应有带图批次请求");
        assertTrue(imageBatch.contains("#304"), "时间优先应取最新工单");
        assertFalse(imageBatch.contains("#301"), "被截断的工单不进截图分析");
    }

    @Test
    void Cookie缺失时截图分析降级注明不失败() throws Exception {
        startGateway(
                "200:" + reply("## 工单情况总结\n3 单。"),
                "200:" + reply("## 维度分析\n正常。"),
                "200:" + reply("## 优化建议\n略。"),
                "200:" + reply("[]"),
                "200:" + reply("[]"));
        insertTicket("t9", 107, "白屏", "[image]", "甘李", "TMS");
        saveConfigWithoutCookie();

        service.run(ctx, TEST_USER, allFilter(), defaultParams(), true);

        List<Map<String, Object>> list = reportStore.list(10);
        assertEquals("done", list.get(0).get("status"), "Cookie 缺失应降级而非失败");
        String md = (String) reportStore.get(
                ((Number) list.get(0).get("id")).longValue()).get("content_md");
        assertTrue(md.contains("## 截图分析") && md.contains("未配置 ONES Cookie"),
                "应注明跳过原因");
    }

    @Test
    void emptyRangeFailsWithReason() throws Exception {
        startGateway("200:" + reply("不应被调用"));
        TicketStatsStore.Filter empty = TicketStatsStore.Filter.of(
                null, null, "不存在的产品", null, null, null, null, null, null);
        assertThrows(IllegalArgumentException.class,
                () -> service.run(ctx, TEST_USER, empty, defaultParams(), false));

        List<Map<String, Object>> list = reportStore.list(10);
        assertEquals(1, list.size());
        assertEquals("failed", list.get(0).get("status"));
        assertTrue(String.valueOf(list.get(0).get("error")).contains("没有工单"));
        assertEquals(0, hits.get());
    }

    @Test
    void aiFailureMarksReportFailed() throws Exception {
        startGateway("401:{\"error\":{\"message\":\"unauthorized\"}}");
        assertThrows(AiGatewayClient.AiConfigException.class,
                () -> service.run(ctx, TEST_USER, allFilter(), defaultParams(), false));

        List<Map<String, Object>> list = reportStore.list(10);
        assertEquals(1, list.size());
        assertEquals("failed", list.get(0).get("status"));
        assertTrue(String.valueOf(list.get(0).get("error")).contains("密钥无效"));
    }
}
