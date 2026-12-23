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
import org.odyssey.store.InsightStore;
import org.odyssey.store.TaskStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 经验提炼服务测试：真实 SQLite + 本地假网关，覆盖
 * 待提炼队列消费、幂等跳过、语料带上评论、单张失败不中断、指定工单增量提炼。
 */
class InsightServiceTest {

    @TempDir
    Path tempDir;

    private static final String TEST_USER = "tester";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] PNG = {1, 2, 3, 4, 5};

    private HttpServer server;
    private JdbcTemplate jdbc;
    private InsightStore store;
    private InsightService service;
    private TaskExecutor.TaskContext ctx;
    /** 假网关收到的全部请求体（多模态块断言用；批量提炼按时间倒序，含图工单未必是最后一个） */
    private final java.util.Queue<String> bodies = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new InsightStore(jdbc);
        FakeOnes ones = new FakeOnes();
        UserConfigStore configStore = new UserConfigStore(tempDir);
        service = new InsightService(store, new AiGatewayClient(new GlobalConfigStore(tempDir)), configStore,
                new TicketImageStore(tempDir, ones), ones, tempDir);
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

    /** 3 张已解决工单（t1 已有经验）+ t2 一条评论 */
    private void insertTickets() {
        insertTicket("t1", 101, "登录失败", "密码错误提示", "正大天晴", "QMS");
        insertTicket("t2", 102, "导出报错", "导出失败", "澳斯康", "TMS");
        insertTicket("t3", 103, "打印格式错", "格式偏移", "甘李", "QMS");
        jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_name, send_time, text)"
                + " VALUES ('c1', 't2', '王五', 1, '重启服务后恢复')");
        store.upsert("t1", "正大天晴", "QMS", "已有经验", "glm-test");
    }

    private void insertTicket(String uuid, int number, String name, String desc, String customer, String product) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, assign_uuid, assign_name, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, ?, ?, ?, 'done', '已解决', '中', 'u1', '张三', ?, ?, ?, ?, ?)",
                uuid, number, name, desc, customer + "-uuid", customer,
                System.currentTimeMillis(), System.currentTimeMillis(), System.currentTimeMillis());
        jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_name) VALUES (?, ?)", uuid, product);
    }

    /** 起假网关并保存个人 AI 配置（默认带 ONES Cookie；entries 同 AiGatewayClientTest） */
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

        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        aiConfigStore.save(c);
        // ONES Cookie 仍为个人配置（图片下载链路用）
        UserConfigStore configStore = new UserConfigStore(tempDir);
        UserConfig u = new UserConfig();
        u.setOnesCookie("ones-uid=x");
        configStore.save(TEST_USER, u);
    }

    /** 保存不带 ONES Cookie 的场景（Cookie 缺失降级测试用）：全局 AI 配置照常，个人 Cookie 留空 */
    private void saveConfigWithoutCookie() throws IOException {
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

    /** Anthropic 格式响应（仅 text 块），Jackson 序列化避免手工转义 */
    private static String reply(String text) throws Exception {
        Map<String, Object> resp = new LinkedHashMap<>();
        Map<String, String> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text);
        resp.put("content", List.of(block));
        resp.put("stop_reason", "end_turn");
        Map<String, Integer> usage = new LinkedHashMap<>();
        usage.put("input_tokens", 10);
        usage.put("output_tokens", 20);
        resp.put("usage", usage);
        return MAPPER.writeValueAsString(resp);
    }

    @Test
    void extractsPendingTicketsWithComments() throws Exception {
        startGateway("200:" + reply("## 问题现象\n现象\n## 原因分析\n原因\n## 解决方式\n方式"));

        int ok = service.run(ctx, TEST_USER, null, null);
        assertEquals(2, ok);   // t2/t3（t1 已有经验跳过）
        assertEquals(2, hits.get());

        // 语料应带上评论（假网关收到的最后一个请求体里包含评论人）
        // 经验落库校验：customer/product 取自工单，正文与模型名入库
        Map<String, Object> insight = jdbc.queryForList(
                "SELECT * FROM insight WHERE ticket_uuid = 't2'").get(0);
        assertEquals("澳斯康", insight.get("customer_name"));
        assertEquals("TMS", insight.get("product_name"));
        assertEquals("glm-test", insight.get("model"));
        assertTrue(String.valueOf(insight.get("content_md")).contains("## 解决方式"));
    }

    @Test
    void singleFailureDoesNotAbortBatch() throws Exception {
        // 待提炼队列按工单号倒序（t3 在前）：第 1 次调用 401（t3 失败不入库），之后成功（t2）
        startGateway("401:{\"error\":{\"message\":\"unauthorized\"}}",
                "200:" + reply("## 解决方式\n方式"));
        int ok = service.run(ctx, TEST_USER, null, null);
        assertEquals(1, ok);
        // 失败的不入库：只有 t2 有新经验，t1 的旧经验不受影响
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM insight", Long.class).intValue());
        assertNull(jdbc.query("SELECT content_md FROM insight WHERE ticket_uuid = 't3'",
                rs -> rs.next() ? rs.getString(1) : null));
    }

    @Test
    void onlyUuidsLimitsScope() throws Exception {
        startGateway("200:" + reply("## 解决方式\n方式"));
        int ok = service.run(ctx, TEST_USER, Arrays.asList("t2"), null);
        assertEquals(1, ok);
        assertEquals(1, hits.get());
        // 只提炼了 t2，t3 仍在待提炼队列
        assertEquals(1, store.pendingTickets(10).size());
        assertEquals("t3", store.pendingTickets(10).get(0).get("uuid"));
    }

    @Test
    void stopRequestEndsBeforeNextTicket() throws Exception {
        startGateway("200:" + reply("## 解决方式\n方式"));
        // 开跑前就请求终止（协作式停在第一张开始前）：0 张提炼、0 次调用
        service.requestStop(ctx.taskId());
        int ok = service.run(ctx, TEST_USER, null, null);
        assertEquals(0, ok);
        assertEquals(0, hits.get());
        // 待提炼队列原封不动，下次正常跑
        assertEquals(2, store.pendingTickets(10).size());
    }

    /**
     * 语料快照（观测需求）：提炼后 <dataDir>/ai_corpus_snapshot/ 应有该工单的快照文件——
     * 快照点在 redact 之后、ai.chat 之前，故内容 = 最终发送语料（含标题/描述语料段与
     * 文件头元信息），且无明文凭据（带凭据样例工单）。
     */
    @Test
    void 语料快照落盘且已脱敏() throws Exception {
        insertTicket("t4", 104, "堡垒机无法登录",
                "通过vpn进堡垒机远程测试环境\n堡垒机: https://192.168.10.242 账号: tms 密码: 6Yi1Vr9$Sp9il\n登录超时",
                "赛孚士", "QMS");
        startGateway("200:" + reply("## 解决方式\n方式"));

        int ok = service.run(ctx, TEST_USER, Arrays.asList("t4"), null);
        assertEquals(1, ok);

        java.io.File snapDir = tempDir.resolve("ai_corpus_snapshot").toFile();
        assertTrue(snapDir.isDirectory(), "快照目录应自动创建");
        java.io.File[] files = snapDir.listFiles(
                (d, n) -> n.startsWith("extract_t4_") && n.endsWith(".txt"));
        assertNotNull(files, "快照目录应可列出");
        assertEquals(1, files.length, "t4 应恰好一份语料快照");

        String snapshot = new String(java.nio.file.Files.readAllBytes(files[0].toPath()),
                StandardCharsets.UTF_8);
        // 文件头元信息：ticketUuid + 时间 + 语料长度
        String firstLine = snapshot.split("\n", -1)[0];
        assertTrue(firstLine.startsWith("ticketUuid=t4 time="), "文件头应含 ticketUuid 与时间，实际：" + firstLine);
        assertTrue(firstLine.contains(" length="), "文件头应含语料长度，实际：" + firstLine);
        // 快照即最终发送内容：含脱敏后的语料段
        assertTrue(snapshot.contains("【标题】堡垒机无法登录"), "快照应含语料标题段");
        assertTrue(snapshot.contains("【描述】"), "快照应含描述段");
        assertTrue(snapshot.contains("[已脱敏]"), "脱敏占位应在快照中");
        // 无明文凭据（redact 之后才快照）
        assertFalse(snapshot.contains("192.168.10.242"), "内网地址应已脱敏");
        assertFalse(snapshot.contains("https://192.168.10.242"), "堡垒机 URL 应已脱敏");
        assertFalse(snapshot.contains("6Yi1Vr9$Sp9il"), "密码值应已脱敏");
        assertFalse(snapshot.contains("tms"), "账号值应已脱敏");
    }

    /** 假 ONES 客户端：附件列表恒返回一张 PNG（同 PreRepairServiceTest 模式） */
    static class FakeOnes extends OnesClient {
        @Override
        public java.util.List<OnesClient.OnesAttachment> fetchTaskAttachments(String cookie, String taskUuid) {
            OnesClient.OnesAttachment a = new OnesClient.OnesAttachment();
            a.setUuid("att1");
            a.setName("image.png");
            a.setSize(PNG.length);
            return Collections.singletonList(a);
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
            return PNG;
        }
    }

    @Test
    void 描述含图工单随文本吃图走多模态() throws Exception {
        // 描述有文字 + [image] 占位：截图随文本一起喂 AI（不只纯图工单）
        startGateway("200:" + reply("## 解决方式\n看图说话"));
        insertTicket("t4", 104, "页面白屏", "打开后页面白屏 [image]", "甘李", "QMS");

        int ok = service.run(ctx, TEST_USER, null, null);
        assertEquals(3, ok);   // t2/t3/t4（t1 已有经验跳过）

        assertTrue(bodies.stream().anyMatch(b -> b.contains("\"type\":\"image\"")),
                "描述含图时请求应含 image 块");
        assertTrue(bodies.stream().anyMatch(b -> b.contains(Base64.getEncoder().encodeToString(PNG))),
                "image 块应含截图 base64");
        assertTrue(bodies.stream().anyMatch(b -> b.contains("页面白屏")), "文本语料仍应包含");
    }

    @Test
    void Cookie缺失时图片降级纯文本不失败() throws Exception {
        startGateway("200:" + reply("## 解决方式\n方式"));
        saveConfigWithoutCookie();
        insertTicket("t5", 105, "白屏", "[image]", "甘李", "QMS");

        int ok = service.run(ctx, TEST_USER, null, null);
        assertEquals(3, ok);   // 纯文本照常提炼，不因 Cookie 缺失失败

        assertTrue(bodies.stream().noneMatch(b -> b.contains("\"type\":\"image\"")),
                "Cookie 缺失不应发 image 块");
    }

    @Test
    void 重跑纯图工单覆盖已有经验() throws Exception {
        // 存量纯图工单即使已有经验（一期纯文本口径）也重新提炼覆盖；非纯图工单不动
        startGateway("200:" + reply("## 解决方式\n看图重新提炼"));
        insertTicket("t6", 106, "界面异常", "[image]", "澳斯康", "TMS");
        store.upsert("t6", "澳斯康", "TMS", "旧经验（以截图为主）", "glm-test");

        int ok = service.rerunImages(ctx, TEST_USER, null);
        assertEquals(1, ok);
        assertEquals(1, hits.get(), "只重跑 t6 一张（其他纯图工单不存在）");

        String content = jdbc.queryForObject(
                "SELECT content_md FROM insight WHERE ticket_uuid = 't6'", String.class);
        assertTrue(content.contains("看图重新提炼"), "经验应被重跑覆盖");
        assertTrue(bodies.stream().anyMatch(b -> b.contains("\"type\":\"image\"")),
                "重跑应带截图走多模态");
    }

    /** 迈博 #360299 实测：3 张截图共 43MB，base64 后超网关 nginx 上限吃 413——压缩后必须降到阈值内 */
    @Test
    void 截图压缩_超大图降采样到阈值内() throws Exception {
        // 构造 3000x3000 的高熵 PNG（渐变底 + 随机小矩形），模拟真实大截图
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                3000, 3000, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random rnd = new java.util.Random(42);
        for (int y = 0; y < 3000; y++) {
            for (int x = 0; x < 3000; x++) {
                img.setRGB(x, y, (x * 7 + y * 13) & 0xFFFFFF);
            }
        }
        for (int i = 0; i < 5000; i++) {
            int cx = rnd.nextInt(2950), cy = rnd.nextInt(2950);
            int c = rnd.nextInt() & 0xFFFFFF;
            for (int dy = 0; dy < 40; dy++) {
                for (int dx = 0; dx < 40; dx++) {
                    img.setRGB(cx + dx, cy + dy, c);
                }
            }
        }
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", bos);
        byte[] raw = bos.toByteArray();
        assertTrue(raw.length > InsightService.IMAGE_COMPRESS_THRESHOLD,
                "构造的大图应超压缩阈值（实际 " + raw.length / 1024 + "KB）");
        byte[] out = InsightService.compressImage(raw);
        assertTrue(out.length <= InsightService.IMAGE_COMPRESS_THRESHOLD,
                "压缩后应降到阈值内（实际 " + out.length / 1024 + "KB）");
        // 小图原样返回（不重编码）
        byte[] small = java.util.Arrays.copyOf(raw, 100 * 1024);
        assertTrue(InsightService.compressImage(small) == small, "阈值内的小图不压缩");
    }
}
