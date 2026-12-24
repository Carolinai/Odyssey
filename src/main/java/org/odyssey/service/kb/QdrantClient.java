package org.odyssey.service.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Qdrant 向量库 REST 客户端（知识库 B1 批次）：Java 8 HttpURLConnection 直调，
 * 零第三方客户端依赖（设计决策 D7：Qdrant 与 Odyssey 同机 Docker，REST 直调）。
 *
 * <p>覆盖知识库检索所需的最小 API 面：
 * <ul>
 *   <li>{@link #ensureCollection(int)}：collection 初始化（不存在则创建，维度不一致则报错）</li>
 *   <li>{@link #upsertPoints(List)}：批量写入切片向量（点 id 用 UUID 字符串）</li>
 *   <li>{@link #deleteByDoc(String)} / {@link #deleteByFolder(String)}：按 payload 过滤删除</li>
 *   <li>{@link #search(float[], String, int)}：向量相似检索（folder_id 过滤可选）</li>
 * </ul>
 *
 * <p>payload 约定（调用方组装）：folder_id、doc_id、seq、text、locator、ocr_flag。
 * 「全部知识库」检索时 folderId 传 null，不加过滤条件。
 *
 * <p>超时：连接 5s / 读 30s；HTTP 非 2xx 抛 {@link IllegalStateException}，
 * 消息带响应体摘要（截断 200 字符），便于上层转「失败可重试」语义。
 */
@Component
public class QdrantClient {

    private static final Logger log = LoggerFactory.getLogger(QdrantClient.class);

    /** 连接超时（毫秒） */
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** 读超时（毫秒） */
    private static final int READ_TIMEOUT_MS = 30_000;
    /** 错误响应体摘要最大长度 */
    private static final int BODY_SUMMARY_MAX = 200;

    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final String collection;

    /** Qdrant 请求/响应失败（HTTP 非 2xx 或响应不可解析），由上层转失败语义 */
    public static class QdrantException extends IllegalStateException {
        public QdrantException(String message) {
            super(message);
        }
    }

    /** 待写入 Qdrant 的一个向量点：id 必须是 UUID 字符串（Qdrant 点 id 要求 uint 或 UUID） */
    public static class Point {
        private final String id;
        private final float[] vector;
        private final Map<String, Object> payload;

        public Point(String id, float[] vector, Map<String, Object> payload) {
            this.id = id;
            this.vector = vector;
            this.payload = payload;
        }

        public String getId() {
            return id;
        }

        public float[] getVector() {
            return vector;
        }

        public Map<String, Object> getPayload() {
            return payload;
        }
    }

    /** 检索命中：点 id、相似度得分（越大越相似，Cosine）与完整 payload */
    public static class ScoredPoint {
        private final String id;
        private final double score;
        private final Map<String, Object> payload;

        public ScoredPoint(String id, double score, Map<String, Object> payload) {
            this.id = id;
            this.score = score;
            this.payload = payload;
        }

        public String getId() {
            return id;
        }

        public double getScore() {
            return score;
        }

        public Map<String, Object> getPayload() {
            return payload;
        }
    }

    /** 生产构造：地址与 collection 名取自 odyssey.kb.qdrant.* 配置 */
    public QdrantClient(OdysseyProperties properties) {
        this.baseUrl = trimEnd(properties.getKb().getQdrantUrl(), '/');
        this.collection = properties.getKb().getQdrantCollection();
    }

    /**
     * 确保 collection 存在且向量维度一致：
     * <ul>
     *   <li>不存在 → PUT /collections/{name} 创建（vectors: size=dims, distance=Cosine）</li>
     *   <li>存在且维度一致 → 不重建（幂等，重复调用安全）</li>
     *   <li>存在但维度不同 → 抛 {@link QdrantException}，提示需重建 collection</li>
     * </ul>
     */
    public void ensureCollection(int dims) {
        JsonNode existing = tryGetCollection();
        if (existing == null) {
            // 不存在：创建 collection（Cosine 距离，向量维度取嵌入模型实际输出）
            Map<String, Object> vectors = new LinkedHashMap<>();
            vectors.put("size", dims);
            vectors.put("distance", "Cosine");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("vectors", vectors);
            String resp = exchange("PUT", "/collections/" + collection, toJson(body));
            log.info("Qdrant collection 已创建：{}（{} 维）→ {}", collection, dims, resp);
            return;
        }
        // 已存在：校验维度一致（result.config.params.vectors.size）
        int existingSize = existing.path("result").path("config").path("params")
                .path("vectors").path("size").asInt(-1);
        if (existingSize != dims) {
            throw new QdrantException("Qdrant collection「" + collection + "」已存在但向量维度为 "
                    + (existingSize < 0 ? "未知" : existingSize) + "，与当前嵌入模型维度 " + dims
                    + " 不一致，需删除并重建该 collection 后重新入库（存量向量将丢失，请知悉）");
        }
        log.debug("Qdrant collection 已存在且维度一致：{}（{} 维），跳过重建", collection, dims);
    }

    /**
     * 批量写入向量点（PUT /collections/{name}/points?wait=true）。
     * 点 id 必须是 UUID 字符串；payload 完整透传（folder_id/doc_id/seq/text/locator/ocr_flag）。
     * 带 ?wait=true 等待写入落盘后再返回，消除「删后重建 / 写后即搜」的竞态窗口
     * （Qdrant 默认异步写入，同秒内 delete→upsert→search 可能读到旧状态）。
     */
    public void upsertPoints(List<Point> points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        List<Map<String, Object>> list = new ArrayList<>(points.size());
        for (Point p : points) {
            if (p.getId() == null || p.getId().trim().isEmpty()) {
                throw new IllegalArgumentException("Qdrant 点 id 不能为空（须为 UUID 字符串）");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.getId());
            item.put("vector", toList(p.getVector()));
            item.put("payload", p.getPayload() == null ? Collections.emptyMap() : p.getPayload());
            list.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("points", list);
        exchange("PUT", "/collections/" + collection + "/points?wait=true", toJson(body));
    }

    /** 按 doc_id 过滤删除（删文档时清理其全部切片向量） */
    public void deleteByDoc(String docId) {
        deleteByFilter("doc_id", docId);
    }

    /** 按 folder_id 过滤删除（删知识库目录时清理其下全部切片向量） */
    public void deleteByFolder(String folderId) {
        deleteByFilter("folder_id", folderId);
    }

    /**
     * 向量相似检索（POST /collections/{name}/points/search）。
     *
     * @param query          查询向量（维度须与 collection 一致）
     * @param folderIdOrNull 目录过滤：null 表示「全部知识库」不加过滤
     * @param topK           返回条数
     * @return 命中列表（按相似度降序，Qdrant 原生顺序）
     */
    public List<ScoredPoint> search(float[] query, String folderIdOrNull, int topK) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vector", toList(query));
        body.put("limit", topK);
        if (folderIdOrNull != null && !folderIdOrNull.trim().isEmpty()) {
            body.put("filter", filter(folderIdOrNull));
        }
        String resp = exchange("POST", "/collections/" + collection + "/points/search", toJson(body));
        return parseScoredPoints(resp);
    }

    // ------------------------------------------------------------------
    // 内部：过滤条件构造 / collection 查询 / HTTP 通道 / 解析
    // ------------------------------------------------------------------

    /** folder_id 过滤条件：must [{key: folder_id, match: {value}}] */
    private static Map<String, Object> filter(String folderId) {
        Map<String, Object> match = new LinkedHashMap<>();
        match.put("value", folderId);
        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("key", "folder_id");
        condition.put("match", match);
        List<Object> must = new ArrayList<>(1);
        must.add(condition);
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("must", must);
        return filter;
    }

    /** 按 key（doc_id / folder_id）过滤删除：POST /points/delete，filter 放在根级 */
    private void deleteByFilter(String key, String value) {
        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("key", key);
        Map<String, Object> match = new LinkedHashMap<>();
        match.put("value", value);
        condition.put("match", match);
        List<Object> must = new ArrayList<>(1);
        must.add(condition);
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("must", must);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("filter", filter);
        exchange("POST", "/collections/" + collection + "/points/delete", toJson(body));
    }

    /**
     * 查询 collection 信息：存在返回完整响应 JSON，404（不存在）返回 null，
     * 其余非 2xx 直接抛异常。
     */
    private JsonNode tryGetCollection() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + "/collections/" + collection).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            int status = conn.getResponseCode();
            String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (status == 404) {
                return null; // 不存在，调用方走创建分支
            }
            if (status < 200 || status >= 300) {
                throw new QdrantException("Qdrant 请求失败（HTTP " + status + "）：" + bodySummary(text));
            }
            return mapper.readTree(text == null || text.isEmpty() ? "{}" : text);
        } catch (QdrantException e) {
            throw e;
        } catch (IOException e) {
            throw new QdrantException("Qdrant 连接失败：" + e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 发送一次带请求体的 REST 调用，校验 HTTP 2xx 并返回响应体文本 */
    private String exchange(String method, String path, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
            int status = conn.getResponseCode();
            String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (status < 200 || status >= 300) {
                throw new QdrantException("Qdrant 请求失败（HTTP " + status + "，" + method
                        + " " + path + "）：" + bodySummary(text));
            }
            return text;
        } catch (QdrantException e) {
            throw e;
        } catch (IOException e) {
            throw new QdrantException("Qdrant 连接失败：" + e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 解析 /points/search 响应为命中列表：result 数组逐项取 id、score、payload */
    private List<ScoredPoint> parseScoredPoints(String resp) {
        List<ScoredPoint> hits = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(resp == null || resp.isEmpty() ? "{}" : resp);
            for (JsonNode item : root.path("result")) {
                Map<String, Object> payload = new LinkedHashMap<>();
                JsonNode payloadNode = item.path("payload");
                if (payloadNode.isObject()) {
                    java.util.Iterator<Map.Entry<String, JsonNode>> it = payloadNode.fields();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> e = it.next();
                        payload.put(e.getKey(), nodeToPlainValue(e.getValue()));
                    }
                }
                hits.add(new ScoredPoint(item.path("id").asText(null),
                        item.path("score").asDouble(0.0), payload));
            }
            return hits;
        } catch (IOException e) {
            throw new QdrantException("Qdrant 检索响应解析失败：" + bodySummary(resp));
        }
    }

    /** JSON 节点转 Java 值（字符串/数值/布尔/嵌套 Map/List），payload 还原用 */
    private static Object nodeToPlainValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isInt() || node.isLong()) {
            return node.asLong();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode item : node) {
                list.add(nodeToPlainValue(item));
            }
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            java.util.Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                map.put(e.getKey(), nodeToPlainValue(e.getValue()));
            }
            return map;
        }
        return node.toString();
    }

    /** float[] 转数值列表（Jackson 序列化为 JSON 数组） */
    private static List<Float> toList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float v : vector) {
            list.add(v);
        }
        return list;
    }

    private String toJson(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new QdrantException("Qdrant 请求体序列化失败：" + e.getMessage());
        }
    }

    /** 错误响应体摘要：去首尾空白并截断，保证异常消息可读 */
    private static String bodySummary(String text) {
        String s = text == null ? "" : text.trim();
        return s.length() > BODY_SUMMARY_MAX ? s.substring(0, BODY_SUMMARY_MAX) + "…" : s;
    }

    /** 读取响应流为字符串；流为 null（无内容）时返回空串 */
    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        // try-with-resources 保证流一定关闭（读取中途抛异常也不泄漏）
        try (InputStream stream = in) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = stream.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String trimEnd(String s, char c) {
        if (s == null) {
            return s;
        }
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == c) {
            end--;
        }
        return s.substring(0, end);
    }
}
