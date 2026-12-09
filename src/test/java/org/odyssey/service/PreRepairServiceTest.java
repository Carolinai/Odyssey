package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.CodeEntry;
import org.odyssey.model.EnvBlock;
import org.odyssey.model.Environment;
import org.odyssey.model.GlobalConfig;
import org.odyssey.model.GitCompare;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitLabProject;
import org.odyssey.model.UserConfig;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.PreRepairStore;
import org.odyssey.store.TaskStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 预修复单生成服务测试：真实 SQLite + 本地假 AI 网关 + 假 GitLab/OnesClient，
 * 覆盖 api / paste 两种对比模式、GitLab 未配置降级信号、纯图工单多模态语料。
 */
class PreRepairServiceTest {

    @TempDir
    Path tempDir;

    private static final String TEST_USER = "tester";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] PNG = {1, 2, 3, 4, 5};

    private HttpServer server;
    private JdbcTemplate jdbc;
    private PreRepairStore store;
    private PreRepairService service;
    private TaskExecutor.TaskContext ctx;
    private FakeGitLab gitLab;
    private FakeOnes ones;
    /** 假网关收到的最后一个请求体（语料断言用） */
    private final ConcurrentLinkedQueue<String> bodies = new ConcurrentLinkedQueue<>();
    private final AtomicInteger hits = new AtomicInteger();
    /** 注入的内置 REPOWIKI 文档内容（null = 无文档，定位降级） */
    private String wikiOverride;

    @BeforeEach
    void setUp() throws IOException {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new PreRepairStore(jdbc);
        insertTicket();

        EnvironmentStore envStore = new EnvironmentStore(tempDir.resolve("envs"));
        envStore.create(buildEnvironment());
        envStore.create(buildBareEnvironment()); // 无环境数据的客户（跳过分支对比）

        gitLab = new FakeGitLab(new GlobalConfigStore(tempDir));
        ones = new FakeOnes();
        TaskExecutor taskExecutor = new TaskExecutor(new TaskStore(jdbc));
        ctx = taskExecutor.new TaskContext(1);
        AiGatewayClient ai = new AiGatewayClient(new GlobalConfigStore(tempDir));
        UserConfigStore userConfigStore = new UserConfigStore(tempDir);
        UserConfig c = new UserConfig();
        c.setOnesCookie("ones-uid=x");
        userConfigStore.save(TEST_USER, c);
        service = new PreRepairService(store, new TicketStore(jdbc), envStore, gitLab, ai,
                userConfigStore, new TicketImageStore(tempDir, ones), ones, taskExecutor) {
            @Override
            String loadRepoWiki() {
                return wikiOverride;
            }
        };
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 测试工单 t1：#378800，含一条评论；description 默认有文字（非纯图） */
    private void insertTicket() {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, assign_uuid, assign_name, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('t1', 378800, '记录申请不产生待打印任务', '更包后创建记录申请无效', 'done',"
                        + " '已解决', '中', 'u1', '张三', 'c-uuid', '正大天晴', 1, 1, 1)");
        jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_name) VALUES ('t1', 'QMS')");
        jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_name, send_time, text)"
                + " VALUES ('c1', 't1', '王五', 2, '重启服务后恢复，疑似更包引入')");
    }

    /** 正大天晴：生产环境块含代码分支（qdt → release-x）与排查信息 */
    private Environment buildEnvironment() {
        Environment env = new Environment();
        env.setName("正大天晴");
        CodeEntry code = new CodeEntry();
        code.setProject("qdt");
        code.setBranch("release-2026R1.0-20260624-saifushi");
        EnvBlock prod = new EnvBlock();
        prod.setCode(Collections.singletonList(code));
        prod.setQuirks("生产库只在周三可变更");
        env.setEnvironments(Collections.singletonMap("prod", prod));
        return env;
    }

    /** 澳斯康：无任何环境块（分支对比应跳过且不报错） */
    private Environment buildBareEnvironment() {
        Environment env = new Environment();
        env.setName("澳斯康");
        return env;
    }

    /** 起假网关（entries 同 InsightServiceTest）并保存个人 AI 配置 */
    private void startGateway(String... entries) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger idx = new AtomicInteger();
        server.createContext("/v1/messages", exchange -> {
            hits.incrementAndGet();
            byte[] req = exchange.getRequestBody().readAllBytes();
            bodies.add(new String(req, StandardCharsets.UTF_8));
            String[] parts = entries[Math.min(idx.getAndIncrement(), entries.length - 1)].split(":", 2);
            byte[] body = parts[1].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(parts[0]), body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = aiConfigStore.get();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        aiConfigStore.save(c);
    }

    /** Anthropic 格式响应（仅 text 块） */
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

    /** 假 GitLab：不触网；notConfigured 时抛降级信号；files 模拟 raw 文件（缺 key = 404） */
    static class FakeGitLab extends GitLabClient {
        final AtomicInteger compares = new AtomicInteger();
        boolean notConfigured = false;
        /** 仓库文件模拟：path → 内容；REPOWIKI.md 缺 key 表示无文档（定位降级） */
        final Map<String, String> files = new java.util.HashMap<>();
        /** raw 文件拉取时使用的 ref 记录（断言客户分支优先） */
        final List<String> fileRefs = new java.util.ArrayList<>();
        /** ★commit 变更文件模拟：sha → 变更文件路径 */
        final Map<String, List<String>> commitDiffs = new java.util.HashMap<>();

        FakeGitLab(GlobalConfigStore configStore) {
            super(configStore);
        }

        @Override
        public Optional<GitLabProject> resolveProject(String projectName) {
            if (notConfigured) {
                throw new GitLabClient.GitLabNotConfiguredException("GitLab 未配置：测试信号");
            }
            GitLabProject p = new GitLabProject();
            p.setId(17);
            p.setPathWithNamespace("mdzy-qdt/mdzy-qdt-service-qdtms");
            p.setDefaultBranch("master");
            return Optional.of(p);
        }

        @Override
        public GitCompare compare(String projectIdOrPath, String from, String to) {
            compares.incrementAndGet();
            GitCommit c1 = new GitCommit();
            c1.setSha("aaa111aaa");
            c1.setShortId("aaa111");
            c1.setTitle("#378800 修复记录申请待打印任务");
            c1.setAuthorName("张三");
            c1.setCreatedAt("2026-05-08T10:00:00.000+08:00");
            GitCommit c2 = new GitCommit();
            c2.setSha("bbb222bbb");
            c2.setShortId("bbb222");
            c2.setTitle("fix: 其他无关改动");
            c2.setAuthorName("李四");
            c2.setCreatedAt("2026-05-09T10:00:00.000+08:00");
            GitCompare c = new GitCompare();
            c.setCommits(Arrays.asList(c1, c2));
            c.setDiffPaths(Collections.singletonList("qdms/module/a.java"));
            return c;
        }

        @Override
        public String fetchFileRaw(String projectIdOrPath, String path, String ref) {
            fileRefs.add(path + "@" + ref);
            return files.get(path);
        }

        @Override
        public java.util.List<org.odyssey.model.GitFileDiff> commitDiff(String projectIdOrPath, String sha) {
            java.util.List<org.odyssey.model.GitFileDiff> result = new java.util.ArrayList<>();
            for (String path : commitDiffs.getOrDefault(sha, Collections.emptyList())) {
                org.odyssey.model.GitFileDiff d = new org.odyssey.model.GitFileDiff();
                d.setNewPath(path);
                result.add(d);
            }
            return result;
        }
    }

    /** 假 OnesClient：返回一张名为 image.png 的附件与固定 PNG 字节 */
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
    void api模式生成完整预修复单() throws Exception {
        startGateway("200:" + reply("## 缺失修复分析\naaa111 与本工单相关\n\n## 排查步骤\n1. 检查打印服务"));
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        assertEquals("api", row.get("compare_mode"));
        assertEquals("dev", row.get("base_branch"), "基准分支缺省为 dev");
        assertNotNull(row.get("content_md"));
        assertTrue(String.valueOf(row.get("content_md")).contains("排查步骤"));

        // 语料应包含：工单信息、评论、代码分支对比结果（★标记相关 commit）、环境排查信息
        String body = bodies.peek();
        assertTrue(body.contains("#378800"), "语料应带工单号");
        assertTrue(body.contains("重启服务后恢复"), "语料应带评论");
        assertTrue(body.contains("aaa111"), "语料应带缺失 commit");
        assertTrue(body.contains("★"), "标题含本工单号的 commit 应标记相关");
        assertTrue(body.contains("release-2026R1.0-20260624-saifushi"), "语料应带客户分支名");
        assertTrue(body.contains("周三可变更"), "语料应带环境块备注（排查指令依据）");
    }

    @Test
    void paste模式用手动粘贴的commit列表且不调GitLab() throws Exception {
        startGateway("200:" + reply("## 分析\n粘贴内容解读"));
        long id = store.insert("t1", 378800, TEST_USER);
        store.savePasteCommits(id, "aaa111 #378800 修复记录申请待打印任务");

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        assertEquals("paste", row.get("compare_mode"));
        assertEquals(0, gitLab.compares.get(), "paste 模式不得调用 GitLab");
        assertTrue(bodies.peek().contains("aaa111 #378800"), "语料应包含粘贴的 commit 列表");
    }

    @Test
    void gitlab未配置时落failed且提示可改粘贴模式() {
        gitLab.notConfigured = true;
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("failed", row.get("status"));
        String error = String.valueOf(row.get("error"));
        assertTrue(error.contains("GitLab 未配置"), "实际：" + error);
        assertTrue(error.contains("粘贴"), "应提示可改用手动粘贴模式");
    }

    @Test
    void 无环境数据的客户跳过分支对比继续生成() throws Exception {
        startGateway("200:" + reply("## 分析\n无环境数据"));
        jdbc.update("UPDATE ticket SET customer_name = '澳斯康' WHERE uuid = 't1'");
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        assertEquals(0, gitLab.compares.get(), "无环境数据不得调用 GitLab");
        assertTrue(bodies.peek().contains("无法做分支对比"), "语料应说明分支对比跳过的原因");
    }

    @Test
    void 两遍式_REPOWIKI定位后定点拉取代码进语料() throws Exception {
        wikiOverride = "# MDZY\n## QDMS 受控打印\nRelated: qdms/module/PrintService.java";
        gitLab.files.put("qdms/module/PrintService.java", "class PrintService {\n  void createTask() {}\n}");
        gitLab.commitDiffs.put("aaa111aaa", Collections.singletonList("qdms/print/QdPrintController.java"));
        startGateway(
                "200:" + reply("{\"modules\":[\"QDMS\"],\"files\":[\"mdzy-qdt-service-qdtms/qdms/module/PrintService.java\"]}"),
                "200:" + reply("## 缺失修复分析\n结合代码分析\n\n## 排查步骤\ngrep"));
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        assertEquals(2, bodies.size(), "应有定位 + 生成两次 AI 调用");
        String locate = bodies.poll();
        String gen = bodies.poll();
        assertTrue(locate.contains("REPOWIKI"), "第一遍语料应含 REPOWIKI");
        assertTrue(locate.contains("MDZY"), "第一遍语料应含架构文档内容");
        assertTrue(locate.contains("aaa111"), "第一遍语料应含缺失 commit 清单");
        assertTrue(gen.contains("PrintService"), "第二遍语料应含定点拉取的文件名");
        assertTrue(gen.contains("void createTask"), "第二遍语料应含文件真实代码");
        assertTrue(gen.contains("QdPrintController"), "第二遍语料应含★commit变更文件清单");
        assertTrue(gitLab.fileRefs.contains("qdms/module/PrintService.java@release-2026R1.0-20260624-saifushi"),
                "定位到的源码应按客户分支拉取");
    }

    @Test
    void 定位输出非JSON重试后降级单遍() throws Exception {
        wikiOverride = "# MDZY";
        startGateway("200:" + reply("抱歉我无法输出JSON"),
                "200:" + reply("还是不会"),
                "200:" + reply("## 缺失修复分析\n单遍降级生成"));
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"), "降级后仍应正常生成");
        assertEquals(3, bodies.size(), "定位重试 2 次 + 最终生成");
        bodies.poll();
        bodies.poll();
        String gen = bodies.poll();
        assertTrue(gen.contains("## 缺失修复分析"), "语料应触发生成调用");
        assertFalse(gen.contains("【文件："), "降级后语料不应有定点代码内容");
    }

    @Test
    void 定位文件404跳过_超长文件截断() throws Exception {
        wikiOverride = "# MDZY";
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            big.append("line").append(i).append('\n');
        }
        gitLab.files.put("qdms/module/Big.java", big.toString());
        // Missing.java 不在 files → 404
        startGateway(
                "200:" + reply("{\"files\":[\"Missing.java\",\"qdms/module/Big.java\"]}"),
                "200:" + reply("## 分析\n完成"));
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        assertEquals("done", jdbc.queryForList("SELECT status FROM pre_repair WHERE id = ?", id).get(0).get("status"));
        bodies.poll(); // 定位调用
        String gen = bodies.poll(); // 生成调用
        assertTrue(gen.contains("Missing.java"), "404 文件应有跳过说明");
        assertTrue(gen.contains("拉取失败：文件不存在"), "404 应标注文件不存在");
        assertTrue(gen.contains("line399"), "400 行以内应完整");
        assertFalse(gen.contains("line499"), "超出 400 行应截断");
        assertTrue(gen.contains("已截断"), "截断应有说明");
    }

    @Test
    void AI空正文落failed并提示换摘要模型() throws Exception {
        startGateway("200:" + reply(""));
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("failed", row.get("status"), "空正文不得标 done");
        assertTrue(String.valueOf(row.get("error")).contains("思考失控"), "实际：" + row.get("error"));
        assertTrue(String.valueOf(row.get("error")).contains("摘要模型"), "应提示改摘要模型");
    }

    @Test
    void 孤儿pending超时标failed_新记录不受影响() throws Exception {
        // start() 插入记录后、任务行创建前被数据库锁超时打断 → 永远 pending（生产实发 id=2 卡死）
        long stale = store.insert("t1", 378800, TEST_USER);
        jdbc.update("UPDATE pre_repair SET created_at = ? WHERE id = ?",
                System.currentTimeMillis() - 31 * 60 * 1000L, stale);
        long fresh = store.insert("t1", 378800, TEST_USER);

        service.failStalePending();

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", stale).get(0);
        assertEquals("failed", row.get("status"), "超龄 pending 应标 failed");
        assertTrue(String.valueOf(row.get("error")).contains("重新生成"), "实际：" + row.get("error"));
        assertNotNull(row.get("finished_at"));
        assertEquals("pending", jdbc.queryForList("SELECT status FROM pre_repair WHERE id = ?", fresh)
                .get(0).get("status"), "新记录不应被误清");
    }

    @Test
    void 配置摘要模型时生成请求体model被覆盖() throws Exception {
        // 密集语料下 glm 主模型易思考失控（正文为空），生成调用与定位调用一样套摘要模型覆盖
        startGateway("200:" + reply("## 分析\n完成"));
        GlobalConfigStore aiConfigStore = new GlobalConfigStore(tempDir);
        GlobalConfig c = aiConfigStore.get();
        c.setAiSummaryModel("doubao-test");
        aiConfigStore.save(c);
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        assertTrue(bodies.peek().contains("doubao-test"), "生成请求体 model 应被摘要模型覆盖");
    }

    @Test
    void 纯图工单描述截图走多模态() throws Exception {
        startGateway("200:" + reply("## 分析\n看图说话"));
        jdbc.update("UPDATE ticket SET description_text = '[image]' WHERE uuid = 't1'");
        long id = store.insert("t1", 378800, TEST_USER);

        service.run(ctx, TEST_USER, id, null);

        Map<String, Object> row = jdbc.queryForList("SELECT * FROM pre_repair WHERE id = ?", id).get(0);
        assertEquals("done", row.get("status"));
        String body = bodies.peek();
        assertTrue(body.contains("\"type\":\"image\""), "请求应含 image 块");
        assertTrue(body.contains(Base64.getEncoder().encodeToString(PNG)), "image 块应含截图 base64");
    }
}
