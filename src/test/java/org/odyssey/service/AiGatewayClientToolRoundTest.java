package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.util.MdUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AiGatewayClient.chatRound（tool_use 单轮通道）测试：JDK 内置 HttpServer 起本地桩网关，覆盖
 * 请求体含 tools/system、x-api-key 请求头、tool_use 响应原样返回、全局配置缺失抛 AiConfigException。
 */
class AiGatewayClientToolRoundTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private GlobalConfigStore globalConfigStore;
    private AiGatewayClient client;
    private final AtomicInteger hits = new AtomicInteger();
    /** 桩网关捕获的最近一次请求体（JSON），供断言请求构造 */
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    /** 桩网关捕获的最近一次请求头里的 x-api-key */
    private final AtomicReference<String> lastApiKey = new AtomicReference<>();

    /** 测试用的触发用户（仅用于日志归因，AI 配置为全局配置） */
    private static final String TEST_USER = "tester";

    private final ObjectMapper mapper = new ObjectMapper();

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

    /** 起桩网关：固定返回 200 与给定 JSON 响应体（intervalMs=0 不限速，保证测试快） */
    private void startGateway(String responseBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            hits.incrementAndGet();
            lastApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            readBody(exchange);
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("stub-key-123");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        globalConfigStore.save(c);
    }

    /** 读完请求体存入 lastBody（必须读完，否则连接可能被提前关闭） */
    private void readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            lastBody.set(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    /** 桩网关返回：含 tool_use 块的典型响应（stop_reason=tool_use） */
    private static String toolUseReply() {
        return "{\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_01\",\"name\":\"query_ticket\","
                + "\"input\":{\"ticket_id\":\"T-100\"}}],"
                + "\"stop_reason\":\"tool_use\","
                + "\"usage\":{\"input_tokens\":100,\"output_tokens\":50}}";
    }

    /** 构造一个普通 user 文本消息 map（与 chatRound 入参约定一致，直接作为 messages 数组元素） */
    private static Map<String, Object> userMessage(String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "user");
        m.put("content", text);
        return m;
    }

    /** 构造一个 Anthropic 工具定义 map */
    private static Map<String, Object> toolDef(String name) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        Map<String, Object> ticketId = new LinkedHashMap<>();
        ticketId.put("type", "string");
        props.put("ticket_id", ticketId);
        schema.put("properties", props);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", "按 ID 查询工单");
        t.put("input_schema", schema);
        return t;
    }

    @Test
    void requestBodyContainsToolsAndSystem() throws IOException {
        startGateway(toolUseReply());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(userMessage("帮我查工单 T-100"));
        List<Map<String, Object>> tools = Arrays.asList(toolDef("query_ticket"));

        client.chatRound(TEST_USER, "你是工单助手", messages, tools, 2048);

        JsonNode req = mapper.readTree(lastBody.get());
        // 请求体必须含 tools 数组（经 extraBody 并入）与 system
        assertTrue(req.path("tools").isArray(), "请求体应含 tools 数组");
        assertEquals("query_ticket", req.path("tools").get(0).path("name").asText());
        assertEquals("你是工单助手", req.path("system").asText());
        assertEquals(2048, req.path("max_tokens").asInt());
        assertEquals("glm-test", req.path("model").asText());
        // messages 原样透传
        assertEquals(1, req.path("messages").size());
        assertEquals("user", req.path("messages").get(0).path("role").asText());
        assertEquals("帮我查工单 T-100", req.path("messages").get(0).path("content").asText());
        assertEquals(1, hits.get());
    }

    @Test
    void sendsXApiKeyHeader() throws IOException {
        startGateway(toolUseReply());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(userMessage("hi"));

        client.chatRound(TEST_USER, "sys", messages, Arrays.asList(toolDef("query_ticket")), 1024);

        assertEquals("stub-key-123", lastApiKey.get(), "请求头应带 x-api-key（全局配置的 Key）");
    }

    @Test
    void returnsToolUseResponseAsIs() throws IOException {
        startGateway(toolUseReply());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(userMessage("帮我查工单 T-100"));

        JsonNode resp = client.chatRound(TEST_USER, "sys", messages,
                Arrays.asList(toolDef("query_ticket")), 1024);

        // 原样返回整个响应 JSON：stop_reason 与 tool_use 块内容不做任何加工
        assertEquals("tool_use", resp.path("stop_reason").asText());
        JsonNode block = resp.path("content").get(0);
        assertEquals("tool_use", block.path("type").asText());
        assertEquals("toolu_01", block.path("id").asText());
        assertEquals("query_ticket", block.path("name").asText());
        assertEquals("T-100", block.path("input").path("ticket_id").asText());
    }

    @Test
    void missingConfigThrowsAiConfigException() {
        // 不写全局配置（tempDir 下无 config.yaml），配置缺失应抛 AiConfigException 且不发请求
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(userMessage("hi"));

        AiGatewayClient.AiConfigException e = assertThrows(AiGatewayClient.AiConfigException.class,
                () -> client.chatRound(TEST_USER, "sys", messages,
                        Arrays.asList(toolDef("query_ticket")), 1024));
        assertTrue(e.getMessage().contains("AI 配置不完整"));
        assertEquals(0, hits.get(), "配置缺失时不应发出任何 HTTP 请求");
    }

    // ---------- chat 续写拼接：围栏平衡第一道闸 ----------

    /** 起桩网关：按调用次序依次返回给定响应体（超出后一律返回最后一个），intervalMs=0 不限速 */
    private void startSequentialGateway(String... responses) throws IOException {
        AtomicInteger call = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            hits.incrementAndGet();
            lastApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            readBody(exchange);
            int i = Math.min(call.getAndIncrement(), responses.length - 1);
            byte[] body = responses[i].getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        c.setAiApiKey("stub-key-123");
        c.setAiModel("glm-test");
        c.setAiCallIntervalMs(0);
        globalConfigStore.save(c);
    }

    /**
     * chat 续写拼接后围栏恒偶（第一道闸，生产 msg#57 乱版根因兜底）：首轮 max_tokens
     * 截断在代码块内部（围栏未闭合），续写轮重开围栏——每轮拼接后 balanceFences 修正，
     * 最终返回文本围栏计数必为偶且以闭合围栏收尾；续写轮请求的 assistant 上下文
     * 亦为平衡后的文本（首轮已补闭合）。
     */
    @Test
    void chat续写拼接后围栏恒偶() throws Exception {
        String first = "{\"content\":[{\"type\":\"text\",\"text\":"
                + "\"排查步骤：\\n```bash\\ncurl -s http://x/api\"}],"
                + "\"stop_reason\":\"max_tokens\","
                + "\"usage\":{\"input_tokens\":100,\"output_tokens\":50}}";
        String second = "{\"content\":[{\"type\":\"text\",\"text\":"
                + "\"\\n```bash\\necho done\\n```\"}],"
                + "\"stop_reason\":\"end_turn\","
                + "\"usage\":{\"input_tokens\":10,\"output_tokens\":20}}";
        startSequentialGateway(first, second);

        String out = client.chat(TEST_USER, "sys", "生成排查脚本", 100);

        assertEquals(0, MdUtil.fenceCount(out) % 2,
                "chat 续写拼接后围栏计数应为偶（每轮拼接后平衡），实际：" + out);
        assertTrue(out.endsWith("```"), "应以闭合围栏收尾，实际：" + out);
        assertEquals(2, hits.get(), "首轮截断应触发一次续写");

        // 续写轮请求体的 assistant 上下文为平衡后的文本（首轮奇围栏已补闭合）
        JsonNode req = mapper.readTree(lastBody.get());
        JsonNode messages = req.path("messages");
        assertEquals(3, messages.size(), "续写轮应为 user/assistant/user 三条消息");
        String assistant = messages.get(1).path("content").asText();
        assertEquals(0, MdUtil.fenceCount(assistant) % 2,
                "续写轮 assistant 上下文围栏应为偶（平衡后回带），实际：" + assistant);
    }
}
