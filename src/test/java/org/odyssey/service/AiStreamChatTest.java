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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AiGatewayClient.streamChat SSE 流式通道测试（AI 知识库 B2）：
 * JDK 内置 HttpServer 起本地假网关模拟 SSE 事件流，覆盖
 * thinking_delta 与 text_delta 混合时只回调 text、流中 error 事件、
 * HTTP 非 2xx、中途断连（message_stop 之前 EOF）四类路径，并断言请求消息结构。
 */
class AiStreamChatTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private HttpServer server;
    private GlobalConfigStore globalConfigStore;
    private AiGatewayClient client;
    /** 假网关捕获的最近一次请求体（JSON 字符串），供断言请求构造 */
    private volatile String lastBody;

    /** onDelta 收到的一次回调记录（deltaType, text） */
    private static class Delta {
        final String type;
        final String text;

        Delta(String type, String text) {
            this.type = type;
            this.text = text;
        }
    }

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
     * 起假网关：把 raw 响应原样写回（调用方负责拼 SSE 文本或错误体），并捕获请求体。
     */
    private void startGateway(String rawResponse) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            try (InputStream in = exchange.getRequestBody();
                 ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                lastBody = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            byte[] body = rawResponse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        saveConfig(server.getAddress().getPort());
    }

    /** 全局配置指向给定端口（baseUrl/apiKey/model 齐全，间隔 1ms 不拖慢测试） */
    private void saveConfig(int port) {
        GlobalConfig c = new GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + port);
        c.setAiApiKey("test-key");
        c.setAiModel("cfg-model-不应被 streamChat 使用");
        c.setAiCallIntervalMs(1);
        c.setAiMaxRetries(2);
        globalConfigStore.save(c);
    }

    /** 拼一段标准 SSE：每行自动补 \r\n（SSE 规范以空行分隔事件） */
    private static String sse(String... lines) {
        return String.join("\r\n", lines) + "\r\n\r\n";
    }

    // ------------------------------------------------------------------

    /** 正常流：thinking_delta 与 text_delta 混合，只回调 text 片段且拼接正文正确 */
    @Test
    void 正常流只回调text片段且拼接正文正确() throws Exception {
        StringBuilder sseText = new StringBuilder();
        sseText.append(sse(
                "event: message_start",
                "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"role\":\"assistant\"}}"));
        sseText.append(sse(
                "event: ping",
                "data: {\"type\":\"ping\"}"));
        sseText.append(sse(
                "event: content_block_start",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\"}}"));
        sseText.append(sse(
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"让我想想\"}}"));
        sseText.append(sse(
                "event: content_block_stop",
                "data: {\"type\":\"content_block_stop\",\"index\":0}"));
        sseText.append(sse(
                "event: content_block_start",
                "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\"}}"));
        sseText.append(sse(
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":1,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}"));
        sseText.append(sse(
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":1,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"，世界\"}}"));
        sseText.append(sse(
                "event: message_delta",
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}"));
        sseText.append(sse(
                "event: message_stop",
                "data: {\"type\":\"message_stop\"}"));
        startGateway(sseText.toString());

        List<Delta> deltas = new CopyOnWriteArrayList<>();
        String full = client.streamChat("stream-test-model", "你是知识库问答助手",
                "写一段说明", null, 512,
                (type, text) -> deltas.add(new Delta(type, text)));

        // 返回值为全部 text_delta 拼接的完整正文，thinking 不混入
        assertEquals("你好，世界", full);
        // onDelta 只收到 text_delta 片段，顺序正确
        assertEquals(2, deltas.size());
        assertEquals("text_delta", deltas.get(0).type);
        assertEquals("你好", deltas.get(0).text);
        assertEquals("text_delta", deltas.get(1).type);
        assertEquals("，世界", deltas.get(1).text);

        // 请求消息结构断言：model/messages/max_tokens/stream=true/system
        JsonNode body = MAPPER.readTree(lastBody);
        assertEquals("stream-test-model", body.path("model").asText());
        assertEquals(512, body.path("max_tokens").asInt());
        assertEquals(true, body.path("stream").asBoolean());
        assertEquals("你是知识库问答助手", body.path("system").asText());
        assertEquals(1, body.path("messages").size());
        assertEquals("user", body.path("messages").get(0).path("role").asText());
        assertEquals("写一段说明", body.path("messages").get(0).path("content").asText());
    }

    /** 事件流中出现 type=error 事件时抛 AiCallException 且带 message */
    @Test
    void 流中error事件抛异常且带message() throws Exception {
        StringBuilder sseText = new StringBuilder();
        sseText.append(sse(
                "event: message_start",
                "data: {\"type\":\"message_start\"}"));
        sseText.append(sse(
                "event: error",
                "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\","
                        + "\"message\":\"Overloaded\"}}"));
        startGateway(sseText.toString());

        AiGatewayClient.AiCallException ex = assertThrows(
                AiGatewayClient.AiCallException.class,
                () -> client.streamChat("stream-test-model", null, "问题", null, 512, null));
        assertTrue(ex.getMessage().contains("Overloaded"), "异常应带网关错误 message");
    }

    /** HTTP 非 2xx 时抛 AiCallException 且含响应体摘要 */
    @Test
    void http非2xx抛异常且含响应摘要() {
        // 复用 SSE 桩但直接返回错误体：这里另起 500 应答
        com.sun.net.httpserver.HttpServer errServer = null;
        try {
            errServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            errServer.createContext("/v1/messages", exchange -> {
                byte[] body = "{\"error\":{\"message\":\"invalid api key\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            errServer.start();
            saveConfig(errServer.getAddress().getPort());

            AiGatewayClient.AiCallException ex = assertThrows(
                    AiGatewayClient.AiCallException.class,
                    () -> client.streamChat("stream-test-model", null, "问题", null, 512, null));
            assertTrue(ex.getMessage().contains("401"), "异常应含 HTTP 状态码");
            assertTrue(ex.getMessage().contains("invalid api key"), "异常应含响应摘要");
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            if (errServer != null) {
                errServer.stop(0);
            }
        }
    }

    /**
     * 连接后服务端在 message_stop 之前中断（原始 ServerSocket 只发部分 SSE 即断开）：
     * 抛异常且不悬挂（不能等到读超时才失败）。
     */
    @Test
    void 服务端中途断连时抛异常且不悬挂() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread serverThread = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    // 逐字节读完请求头（\r\n\r\n 边界）与请求体（按 content-length 字节数，
                    // 不能按字符数读——中文请求体 UTF-8 字节数大于字符数），再发部分 SSE 后直接断开
                    InputStream raw = sock.getInputStream();
                    java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
                    int state = 0;
                    int b;
                    // 先判状态再读字节：状态到 4 即停，避免把请求体首字节读进来丢弃
                    //（否则服务端永远差 1 字节阻塞等不到，客户端拖到读超时才失败）
                    while (state < 4) {
                        b = raw.read();
                        if (b == -1) {
                            break;
                        }
                        head.write(b);
                        if (b == '\r' && (state == 0 || state == 2)) {
                            state++;
                        } else if (b == '\n' && (state == 1 || state == 3)) {
                            state++;
                        } else {
                            state = 0;
                        }
                    }
                    int contentLength = 0;
                    for (String h : head.toString("UTF-8").split("\r\n")) {
                        if (h.toLowerCase().startsWith("content-length:")) {
                            contentLength = Integer.parseInt(
                                    h.substring("content-length:".length()).trim());
                        }
                    }
                    byte[] bodyBytes = new byte[contentLength];
                    int read = 0;
                    while (read < contentLength) {
                        int n = raw.read(bodyBytes, read, contentLength - read);
                        if (n < 0) {
                            break;
                        }
                        read += n;
                    }
                    String partial = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: text/event-stream\r\n"
                            + "Connection: close\r\n\r\n"
                            + sse("event: message_start", "data: {\"type\":\"message_start\"}")
                            + sse("event: content_block_delta",
                                    "data: {\"type\":\"content_block_delta\","
                                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"部分正文\"}}");
                    OutputStream out = sock.getOutputStream();
                    out.write(partial.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    // 直接 close：客户端读到 EOF 且没有 message_stop
                } catch (IOException ignored) {
                    // 客户端可能提前断开，忽略
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            saveConfig(ss.getLocalPort());

            List<Delta> deltas = new ArrayList<>();
            long start = System.currentTimeMillis();
            AiGatewayClient.AiCallException ex = assertThrows(
                    AiGatewayClient.AiCallException.class,
                    () -> client.streamChat("stream-test-model", null, "问题", null, 512,
                            (type, text) -> deltas.add(new Delta(type, text))));
            long elapsed = System.currentTimeMillis() - start;
            // 断开前已收到的回调允许保留（供上层收尾），但不能静默当成功返回
            assertEquals(1, deltas.size());
            assertEquals("部分正文", deltas.get(0).text);
            assertTrue(ex.getMessage().contains("中断"), "异常应说明流式中断，实际：" + ex.getMessage());
            // 不悬挂：远小于 60s 读超时即返回
            assertTrue(elapsed < 15_000, "应在读超时前快速失败，实际耗时 " + elapsed + "ms");
        }
    }
}
