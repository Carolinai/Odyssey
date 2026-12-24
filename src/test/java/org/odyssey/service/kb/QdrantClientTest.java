package org.odyssey.service.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.odyssey.config.OdysseyProperties;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Qdrant 客户端测试（JDK 内置 HttpServer 起本地桩，不做真实 Qdrant 调用）：
 * 覆盖 ensureCollection 建集合请求体/幂等跳过/维度不一致报错、upsert 请求体结构、
 * deleteByDoc/deleteByFolder 的 filter 结构、search 带/不带 folder 过滤与响应解析、
 * 非 2xx 异常含响应体摘要。
 */
class QdrantClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 本地桩记录的一次请求：方法、路径、查询串、请求体 */
    private static class Captured {
        String method;
        String path;
        String query;
        String body;
    }

    /** 预设响应：状态码 + 响应体 */
    private static class Resp {
        final int status;
        final String body;

        Resp(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private HttpServer server;
    private final List<Captured> calls = new CopyOnWriteArrayList<>();
    /** 按 "METHOD path" 预设响应；未命中的默认 200 {} */
    private final Map<String, Resp> responses = new LinkedHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            Captured c = new Captured();
            c.method = exchange.getRequestMethod();
            c.path = exchange.getRequestURI().getPath();
            c.query = exchange.getRequestURI().getQuery();
            c.body = readBody(exchange);
            calls.add(c);
            Resp resp = responses.get(c.method + " " + c.path);
            int status = resp == null ? 200 : resp.status;
            String body = resp == null ? "{}" : resp.body;
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /** 指向本地桩的客户端（其余配置用默认值） */
    private QdrantClient client() {
        OdysseyProperties props = new OdysseyProperties();
        props.getKb().setQdrantUrl("http://localhost:" + server.getAddress().getPort());
        return new QdrantClient(props);
    }

    /** collection 已存在的标准响应（config.params.vectors.size 可指定维度） */
    private void stubCollectionExists(int dims) {
        responses.put("GET /collections/kb_chunks", new Resp(200,
                "{\"result\":{\"status\":\"green\",\"config\":{\"params\":"
                        + "{\"vectors\":{\"size\":" + dims + ",\"distance\":\"Cosine\"}}}},"
                        + "\"status\":\"ok\"}"));
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------
    // ① ensureCollection：不存在创建 / 存在同维度跳过 / 维度不一致报错
    // ------------------------------------------------------------------

    @Test
    void collection不存在时发送创建请求_向量size与Cosine距离断言() {
        responses.put("GET /collections/kb_chunks", new Resp(404, "{\"status\":{\"error\":\"Not found\"}}"));
        responses.put("PUT /collections/kb_chunks", new Resp(200, "{\"result\":true,\"status\":\"ok\"}"));

        client().ensureCollection(3072);

        assertEquals(2, calls.size(), "应先 GET 判存在再 PUT 创建");
        Captured put = calls.get(1);
        assertEquals("PUT", put.method);
        assertEquals("/collections/kb_chunks", put.path);
        JsonNode body = parse(put.body);
        assertEquals(3072, body.path("vectors").path("size").asInt(),
                "创建请求体 vectors.size 应为传入维度 3072");
        assertEquals("Cosine", body.path("vectors").path("distance").asText(),
                "创建请求体 distance 应为 Cosine");
    }

    @Test
    void collection已存在且维度一致_幂等跳过不发创建请求() {
        stubCollectionExists(3072);

        client().ensureCollection(3072);

        assertEquals(1, calls.size(), "已存在且维度一致时只应有一次 GET，不应重建");
        assertEquals("GET", calls.get(0).method);
    }

    @Test
    void collection已存在但维度不同_抛异常并提示需重建() {
        stubCollectionExists(1536);

        QdrantClient.QdrantException ex = assertThrows(QdrantClient.QdrantException.class,
                () -> client().ensureCollection(3072));
        assertTrue(ex.getMessage().contains("重建"), "异常消息应提示需重建 collection");
        assertTrue(ex.getMessage().contains("1536"), "异常消息应包含存量维度");
        assertTrue(ex.getMessage().contains("3072"), "异常消息应包含期望维度");
        assertEquals(1, calls.size(), "维度不一致时不应发创建请求");
    }

    // ------------------------------------------------------------------
    // ② upsertPoints：请求体结构 / 空列表不发请求 / 空 id 拦截
    // ------------------------------------------------------------------

    @Test
    void upsertPoints_请求体为points数组_点id为UUID_向量与payload完整() {
        String uuid = UUID.randomUUID().toString();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("folder_id", "f-1");
        payload.put("doc_id", "d-1");
        payload.put("seq", 3);
        payload.put("text", "这是切片正文内容");
        payload.put("locator", "行12-15");
        payload.put("ocr_flag", true);

        client().upsertPoints(Arrays.asList(
                new QdrantClient.Point(uuid, new float[]{0.1f, 0.2f, 0.3f, 0.4f}, payload)));

        assertEquals(1, calls.size());
        Captured put = calls.get(0);
        assertEquals("PUT", put.method);
        assertEquals("/collections/kb_chunks/points", put.path);
        assertEquals("wait=true", put.query,
                "upsert 应带 ?wait=true（等待落盘，消除写后即搜竞态）");
        JsonNode body = parse(put.body);
        JsonNode point = body.path("points").get(0);
        assertEquals(uuid, point.path("id").asText(), "点 id 应原样透传（UUID 字符串）");
        assertEquals(4, point.path("vector").size(), "向量数组长度应与输入一致");
        assertEquals(0.1, point.path("vector").get(0).asDouble(), 0.0001);
        JsonNode p = point.path("payload");
        assertEquals("f-1", p.path("folder_id").asText());
        assertEquals("d-1", p.path("doc_id").asText());
        assertEquals(3, p.path("seq").asInt());
        assertEquals("这是切片正文内容", p.path("text").asText(), "text（可能 800 字符）应完整放 payload");
        assertEquals("行12-15", p.path("locator").asText());
        assertEquals(true, p.path("ocr_flag").asBoolean());
    }

    @Test
    void upsertPoints_空列表_不发起任何请求() {
        client().upsertPoints(new ArrayList<>());
        assertEquals(0, calls.size(), "空列表不应发起 HTTP 请求");
    }

    @Test
    void upsertPoints_点id为空_抛IllegalArgumentException且不发请求() {
        assertThrows(IllegalArgumentException.class, () -> client().upsertPoints(Arrays.asList(
                new QdrantClient.Point(" ", new float[]{1f}, new LinkedHashMap<String, Object>()))));
        assertEquals(0, calls.size(), "非法点 id 应在本地拦截，不发 HTTP 请求");
    }

    // ------------------------------------------------------------------
    // ③ deleteByDoc / deleteByFolder：filter 结构
    // ------------------------------------------------------------------

    @Test
    void deleteByDoc_请求体filter按doc_id匹配删除() {
        client().deleteByDoc("d-42");

        Captured post = lastCall("POST", "/collections/kb_chunks/points/delete");
        JsonNode must = parse(post.body).path("filter").path("must");
        assertEquals(1, must.size(), "filter.must 应只有一个条件");
        assertEquals("doc_id", must.get(0).path("key").asText());
        assertEquals("d-42", must.get(0).path("match").path("value").asText());
    }

    @Test
    void deleteByFolder_请求体filter按folder_id匹配删除() {
        client().deleteByFolder("f-7");

        Captured post = lastCall("POST", "/collections/kb_chunks/points/delete");
        JsonNode must = parse(post.body).path("filter").path("must");
        assertEquals("folder_id", must.get(0).path("key").asText());
        assertEquals("f-7", must.get(0).path("match").path("value").asText());
    }

    // ------------------------------------------------------------------
    // ④ search：带 folder 过滤 / 全库不过滤 / 响应解析
    // ------------------------------------------------------------------

    @Test
    void search_带folder过滤_请求体含vector_limit与filter_响应解析为ScoredPoint() {
        responses.put("POST /collections/kb_chunks/points/search", new Resp(200,
                "{\"result\":["
                        + "{\"id\":\"u-1\",\"score\":0.987,\"payload\":{\"folder_id\":\"f-1\","
                        + "\"doc_id\":\"d-1\",\"seq\":3,\"text\":\"命中正文\",\"locator\":\"行12\",\"ocr_flag\":true}},"
                        + "{\"id\":\"u-2\",\"score\":0.821,\"payload\":{}}],\"status\":\"ok\"}"));

        List<QdrantClient.ScoredPoint> hits = client().search(
                new float[]{0.5f, 0.1f}, "f-1", 5);

        // 请求体断言
        Captured post = calls.get(0);
        assertEquals("POST", post.method);
        assertEquals("/collections/kb_chunks/points/search", post.path);
        JsonNode body = parse(post.body);
        assertEquals(2, body.path("vector").size(), "查询向量应原样传入");
        assertEquals(5, body.path("limit").asInt(), "limit 应为 topK");
        JsonNode must = body.path("filter").path("must");
        assertEquals("folder_id", must.get(0).path("key").asText(), "目录过滤应走 filter.must folder_id");
        assertEquals("f-1", must.get(0).path("match").path("value").asText());

        // 响应解析断言
        assertEquals(2, hits.size());
        assertEquals("u-1", hits.get(0).getId());
        assertEquals(0.987, hits.get(0).getScore(), 0.0001);
        assertEquals("d-1", hits.get(0).getPayload().get("doc_id"));
        assertEquals(3L, hits.get(0).getPayload().get("seq"), "payload 数值应还原为数值类型");
        assertEquals(Boolean.TRUE, hits.get(0).getPayload().get("ocr_flag"), "payload 布尔应还原为 Boolean");
        assertEquals("命中正文", hits.get(0).getPayload().get("text"));
        assertEquals("u-2", hits.get(1).getId());
        assertTrue(hits.get(1).getPayload().isEmpty(), "空 payload 应还原为空 map");
    }

    @Test
    void search_folderId为null_全库检索_请求体不带filter() {
        client().search(new float[]{1f, 2f}, null, 10);

        JsonNode body = parse(calls.get(0).body);
        assertFalse(body.has("filter"), "folderId 为 null 时不应带 filter（全部知识库）");
        assertEquals(10, body.path("limit").asInt());
    }

    // ------------------------------------------------------------------
    // ⑤ 非 2xx：异常含响应体摘要
    // ------------------------------------------------------------------

    @Test
    void http非2xx_抛QdrantException_消息含状态码与响应体摘要() {
        // 桩按「METHOD + path」匹配（查询串不参与匹配）
        responses.put("PUT /collections/kb_chunks/points", new Resp(500,
                "{\"status\":{\"error\":\"Internal server error: disk full\"}}"));

        QdrantClient.QdrantException ex = assertThrows(QdrantClient.QdrantException.class,
                () -> client().upsertPoints(Arrays.asList(
                        new QdrantClient.Point(UUID.randomUUID().toString(), new float[]{1f},
                                new LinkedHashMap<String, Object>()))));
        assertTrue(ex.getMessage().contains("500"), "异常消息应含 HTTP 状态码");
        assertTrue(ex.getMessage().contains("disk full"), "异常消息应含响应体摘要");
    }

    @Test
    void 超长错误响应体_摘要截断不吞全文() {
        responses.put("POST /collections/kb_chunks/points/delete", new Resp(503, repeat('x', 500)));

        QdrantClient.QdrantException ex = assertThrows(QdrantClient.QdrantException.class,
                () -> client().deleteByDoc("d-1"));
        assertTrue(ex.getMessage().contains("503"));
        assertTrue(ex.getMessage().length() < 400, "超长响应体应截断为摘要");
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private Captured lastCall(String method, String path) {
        for (int i = calls.size() - 1; i >= 0; i--) {
            Captured c = calls.get(i);
            if (method.equals(c.method) && path.equals(c.path)) {
                return c;
            }
        }
        throw new AssertionError("未捕获到 " + method + " " + path + " 请求");
    }

    private static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json == null || json.isEmpty() ? "{}" : json);
        } catch (IOException e) {
            throw new AssertionError("请求体不是合法 JSON：" + e.getMessage(), e);
        }
    }

    private static String repeat(char c, int n) {
        char[] arr = new char[n];
        Arrays.fill(arr, c);
        return new String(arr);
    }
}
