package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.GlobalConfigStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 网关客户端测试：JDK 内置 HttpServer 起本地假网关，覆盖
 * thinking 块过滤、max_tokens 续写拼接、失败重试、密钥无效与配置缺失的异常区分、调用限速。
 */
class AiGatewayClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private GlobalConfigStore globalConfigStore;
    private AiGatewayClient client;
    private final AtomicInteger hits = new AtomicInteger();
    /** 假网关捕获的最近一次请求体（JSON），供断言请求构造 */
    private String lastBody;

    /** 测试用的触发用户（AI 配置按其个人配置解析） */
    private static final String TEST_USER = "tester";

    @BeforeEach
    void setUp() {
        // 全局配置存储是 <dataDir>/config.yaml 文件，不依赖数据库；临时目录即隔离
        globalConfigStore = new GlobalConfigStore(tempDir);
        client = new AiGatewayClient(globalConfigStore);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /**
     * 起假网关：entries 依次是 "状态码:响应体"（如 "200:{...}"），最后一个复用。
     * intervalMs 为调用间隔配置（0 = 不限速）。
     */
    private void startGateway(int intervalMs, String... entries) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger idx = new AtomicInteger();
        com.sun.net.httpserver.HttpHandler handler = exchange -> {
            hits.incrementAndGet();
            try (InputStream in = exchange.getRequestBody();
                 ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                lastBody = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            String[] parts = entries[Math.min(idx.getAndIncrement(), entries.length - 1)].split(":", 2);
            int status = Integer.parseInt(parts[0]);
            byte[] body = parts[1].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        };
        server.createContext("/v1/messages", handler);
        server.createContext("/v1/embeddings", handler); // 语义嵌入端点（issue 27）走同一套应答
        server.start();

        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("test-key");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(intervalMs);
        c.setAiMaxRetries(2);
        globalConfigStore.save(c);
    }

    /** 模拟网关真实返回：先 thinking 块再 text 块（glm-5.3-flash 实测行为） */
    private static String reply(String text, String stopReason) {
        return "{\"content\":[{\"type\":\"thinking\",\"thinking\":\"让我想想\"},"
                + "{\"type\":\"text\",\"text\":\"" + text + "\"}],"
                + "\"stop_reason\":\"" + stopReason + "\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20}}";
    }

    @Test
    void chatFiltersThinkingAndReturnsText() throws IOException {
        startGateway(0, "200:" + reply("你好，世界", "end_turn"));
        assertEquals("你好，世界", client.chat(TEST_USER, "sys", "问题", 1024));
        assertEquals(1, hits.get());
    }

    @Test
    void thinkingBudgetSentInRequestBody() throws IOException {
        // 指定思考预算：请求体应带 thinking={type:enabled, budget_tokens}（glm 思考不限流会吃满输出预算）
        startGateway(0, "200:" + reply("带预算回答", "end_turn"));
        String out = client.chat(TEST_USER, "sys", "问题",
                java.util.Collections.emptyList(), 4096, 1024);
        assertEquals("带预算回答", out);
        JsonNode body = new ObjectMapper().readTree(lastBody);
        assertEquals("enabled", body.path("thinking").path("type").asText());
        assertEquals(1024, body.path("thinking").path("budget_tokens").asInt());
    }

    @Test
    void thinkingBudgetBelowMinimumIsIgnored() throws IOException {
        // 预算 < 1024（网关最小值）时不传 thinking 参数，保持默认行为
        startGateway(0, "200:" + reply("默认回答", "end_turn"));
        client.chat(TEST_USER, "sys", "问题", java.util.Collections.emptyList(), 4096, 512);
        JsonNode body = new ObjectMapper().readTree(lastBody);
        assertTrue(body.path("thinking").isMissingNode(), "低于最小预算不应发 thinking 参数");
    }

    @Test
    void chatContinuesAfterMaxTokensTruncation() throws IOException {
        // 第一轮被截断，第二轮结束：正文 = 两轮 text 拼接（thinking 不混入）
        startGateway(0, "200:" + reply("第一段", "max_tokens"), "200:" + reply("第二段", "end_turn"));
        assertEquals("第一段第二段", client.chat(TEST_USER, null, "写长文", 64));
        assertEquals(2, hits.get());
    }

    @Test
    void retryOnServerErrorThenSuccess() throws IOException {
        startGateway(0, "500:{\"error\":{\"message\":\"网关内部错误\"}}", "200:" + reply("重试成功", "end_turn"));
        assertEquals("重试成功", client.chat(TEST_USER, null, "问题", 64));
        assertEquals(2, hits.get());
    }

    @Test
    void invalidKeyThrowsConfigException() throws IOException {
        startGateway(0, "401:{\"error\":{\"message\":\"unauthorized\"}}");
        AiGatewayClient.AiConfigException e = assertThrows(AiGatewayClient.AiConfigException.class,
                () -> client.chat(TEST_USER, null, "问题", 64));
        assertTrue(e.getMessage().contains("密钥无效"));
    }

    @Test
    void missingConfigThrowsIdentifiableException() {
        AiGatewayClient.AiConfigException e = assertThrows(AiGatewayClient.AiConfigException.class,
                () -> client.chat(TEST_USER, "sys", "问题", 64));
        assertTrue(e.getMessage().contains("AI 配置不完整"));
    }

    @Test
    void callIntervalThrottlesBatchCalls() throws IOException {
        // 间隔 300ms 连发 3 次：总耗时至少 2×300ms（第三次立即发起）
        startGateway(300, "200:" + reply("ok", "end_turn"));
        long start = System.currentTimeMillis();
        client.chat(TEST_USER, null, "a", 16);
        client.chat(TEST_USER, null, "b", 16);
        client.chat(TEST_USER, null, "c", 16);
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed >= 600, "三次调用应至少间隔 2×300ms，实际 " + elapsed + "ms");
    }

    @Test
    void chatWithImagesSendsImageBlocksBeforeText() throws IOException {
        // 多模态调用：content 应为块数组，image 块（base64）在前、text 块在后（Anthropic 协议格式）
        startGateway(0, "200:" + reply("图里是报错截图", "end_turn"));
        AiGatewayClient.AiImage img = new AiGatewayClient.AiImage("image/png", "aGVsbG8=");
        String out = client.chat(TEST_USER, "sys", "看图回答", List.of(img), 512);

        assertEquals("图里是报错截图", out);
        JsonNode body = new ObjectMapper().readTree(lastBody);
        JsonNode content = body.path("messages").get(0).path("content");
        assertTrue(content.isArray(), "带图时 content 必须是块数组");
        assertEquals("image", content.get(0).path("type").asText());
        assertEquals("base64", content.get(0).path("source").path("type").asText());
        assertEquals("image/png", content.get(0).path("source").path("media_type").asText());
        assertEquals("aGVsbG8=", content.get(0).path("source").path("data").asText());
        assertEquals("text", content.get(1).path("type").asText());
        assertEquals("看图回答", content.get(1).path("text").asText());
    }

    @Test
    void chatWithoutImagesKeepsPlainStringContent() throws IOException {
        // 不带图的老路径：content 保持纯字符串，行为不变
        startGateway(0, "200:" + reply("ok", "end_turn"));
        client.chat(TEST_USER, null, "问题", 64);
        JsonNode body = new ObjectMapper().readTree(lastBody);
        assertTrue(body.path("messages").get(0).path("content").isTextual(), "不带图时 content 应为字符串");
    }

    // ---- 批量嵌入（issue 27 语义检索） ----

    @Test
    void embedBatch按index归位并携带模型与Bearer头() throws IOException {
        // 故意乱序返回，验证按 index 归位
        startGateway(0, "200:{\"data\":[{\"index\":1,\"embedding\":[0.5,0.25]},"
                + "{\"index\":0,\"embedding\":[1.0,-2.0]}]}");
        float[][] out = client.embedBatch(TEST_USER, java.util.Arrays.asList("文本A", "文本B"));

        assertEquals(2, out.length);
        org.junit.jupiter.api.Assertions.assertArrayEquals(new float[]{1.0f, -2.0f}, out[0]);
        org.junit.jupiter.api.Assertions.assertArrayEquals(new float[]{0.5f, 0.25f}, out[1]);
        JsonNode body = new ObjectMapper().readTree(lastBody);
        assertEquals(AiGatewayClient.EMBEDDING_MODEL, body.path("model").asText());
        assertEquals("文本A", body.path("input").get(0).asText());
    }

    @Test
    void embedBatch响应缺向量时抛AiCallException() throws IOException {
        // 两条输入只回一条向量 → 缺第 1 项
        startGateway(0, "200:{\"data\":[{\"index\":0,\"embedding\":[1.0]}]}");
        AiGatewayClient.AiCallException e = assertThrows(AiGatewayClient.AiCallException.class,
                () -> client.embedBatch(TEST_USER, java.util.Arrays.asList("a", "b")));
        assertTrue(e.getMessage().contains("缺少第 1 项"));
    }

    @Test
    void embedBatchHttp错误抛AiCallException() throws IOException {
        startGateway(0, "500:{\"error\":{\"message\":\"嵌入服务不可用\"}}");
        AiGatewayClient.AiCallException e = assertThrows(AiGatewayClient.AiCallException.class,
                () -> client.embedBatch(TEST_USER, java.util.Collections.singletonList("a")));
        assertTrue(e.getMessage().contains("HTTP 500"));
    }

    @Test
    void embedBatch配置缺失抛AiConfigException() {
        AiGatewayClient.AiConfigException e = assertThrows(AiGatewayClient.AiConfigException.class,
                () -> client.embedBatch(TEST_USER, java.util.Collections.singletonList("a")));
        assertTrue(e.getMessage().contains("AI 配置不完整"));
    }
}
