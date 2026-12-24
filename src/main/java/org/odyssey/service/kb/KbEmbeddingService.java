package org.odyssey.service.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.model.GlobalConfig;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.store.GlobalConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库嵌入服务（AI 知识库 B1 批次）：把切片文本批量转为向量，供 Qdrant 入库与检索。
 *
 * <p>走 AI 网关 /v1/embeddings（OpenAI 兼容格式，Authorization: Bearer，参照
 * {@link AiGatewayClient#embedBatch} 的实现方式），但<b>独立发请求、不改动 AiGatewayClient</b>：
 * 嵌入模型可配置（odyssey.kb.embedding-model，默认 text-embedding-3-large，3072 维），
 * 与既有工单问答语义检索（AiGatewayClient.EMBEDDING_MODEL = text-embedding-3-small）互不影响。
 *
 * <p>语义约定：
 * <ul>
 *   <li>批量 ≤16 条自动分批（网关单次嵌入批量上限），逐批调用，返回顺序与输入一致</li>
 *   <li>单文本超 4000 字符自动截断（字符数非 token，兜底防超模型 token 上限；尾部截断可接受）</li>
 *   <li>向量维度不硬编码，从响应向量取（vectors.get(0).length），供 ensureCollection 初始化</li>
 *   <li>空列表 → 空返回（不发起任何调用）</li>
 *   <li>AI 配置缺失抛 {@link AiGatewayClient.AiConfigException}、调用失败抛
 *       {@link AiGatewayClient.AiCallException}，与既有 AI 调用错误语义一致</li>
 * </ul>
 */
@Service
public class KbEmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(KbEmbeddingService.class);

    /** 网关单次嵌入批量上限（条） */
    static final int BATCH_SIZE = 16;
    /**
     * 单文本长度上限（字符），超出截断。注意这是字符数而非 token 数：
     * 中文约 0.5-1.5 token/字，8000 字可能越过 text-embedding-3-large 的 8191 token
     * 上限导致网关 400 整批失败，故兜底上限取 4000 字符留足余量
     * （切片本身约 800 字符，此上限只是异常兜底，不影响正常切片）。
     */
    static final int MAX_TEXT_CHARS = 4_000;

    private final ObjectMapper mapper = new ObjectMapper();
    private final EmbedInvoker invoker;
    /** 嵌入模型名（可配置，默认 text-embedding-3-large） */
    private final String model;

    /** 网关调用函数式接口：隔离 HTTP 细节，便于测试打桩（不做真实网关调用） */
    @FunctionalInterface
    public interface EmbedInvoker {
        /**
         * 发起一次批量嵌入调用。
         *
         * @param model 嵌入模型名（取自配置）
         * @param texts 本批文本（≤16 条）
         * @return 网关响应 JSON 文本（OpenAI 兼容 /v1/embeddings 格式）
         */
        String invoke(String model, List<String> texts) throws Exception;
    }

    /** 生产构造：网关配置（Base URL / Key，热更新）现读全局配置，嵌入模型取自 odyssey.kb.* */
    @Autowired
    public KbEmbeddingService(GlobalConfigStore globalConfigStore, OdysseyProperties properties) {
        this((model, texts) -> postEmbeddings(globalConfigStore.get(), model, texts),
                properties.getKb().getEmbeddingModel());
    }

    /** 打桩构造（包级私有）：测试注入固定响应的 invoker 与模型名 */
    KbEmbeddingService(EmbedInvoker invoker, String model) {
        this.invoker = invoker;
        this.model = model;
    }

    /**
     * 批量嵌入：返回与输入顺序一一对应的向量数组。
     *
     * @param texts 切片文本列表（单文本超 4000 字符自动截断）
     * @return 向量列表（维度从响应取，全部一致）；空列表返回空列表
     */
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new ArrayList<>();
        }
        // 截断超长文本
        List<String> clipped = new ArrayList<>(texts.size());
        for (String t : texts) {
            clipped.add(t == null ? "" : (t.length() > MAX_TEXT_CHARS
                    ? t.substring(0, MAX_TEXT_CHARS) : t));
        }
        // 按 BATCH_SIZE 分批逐批调用，按响应 index 归位保证顺序与输入一致
        List<float[]> result = new ArrayList<>(texts.size());
        int dims = -1;
        for (int from = 0; from < clipped.size(); from += BATCH_SIZE) {
            int to = Math.min(from + BATCH_SIZE, clipped.size());
            List<String> batch = clipped.subList(from, to);
            float[][] vectors = embedBatch(batch);
            for (float[] v : vectors) {
                if (dims < 0) {
                    dims = v.length;
                } else if (v.length != dims) {
                    throw new AiGatewayClient.AiCallException(
                            "嵌入响应维度不一致：批内出现 " + v.length + " 维与 " + dims + " 维混排");
                }
                result.add(v);
            }
        }
        log.info("知识库嵌入完成：{} 条文本（{} 批，{} 维）", texts.size(),
                (texts.size() + BATCH_SIZE - 1) / BATCH_SIZE, dims);
        return result;
    }

    /** 当前嵌入模型的向量维度提示（配置值 + 实际维度以首批响应为准），日志与建集合用 */
    public String getModel() {
        return model;
    }

    // ------------------------------------------------------------------
    // 单批调用与响应解析
    // ------------------------------------------------------------------

    /** 调一批（≤16 条）并按响应 index 归位；响应缺项/格式异常抛 AiCallException */
    private float[][] embedBatch(List<String> batch) {
        String respText;
        try {
            respText = invoker.invoke(model, batch);
        } catch (AiGatewayClient.AiConfigException | AiGatewayClient.AiCallException e) {
            throw e; // 配置类/调用类异常语义已明确，原样抛出
        } catch (Exception e) {
            throw new AiGatewayClient.AiCallException("嵌入调用失败：" + e.getMessage(), e);
        }
        try {
            JsonNode resp = mapper.readTree(respText == null || respText.isEmpty() ? "{}" : respText);
            float[][] result = new float[batch.size()][];
            for (JsonNode item : resp.path("data")) {
                int index = item.path("index").asInt(-1);
                JsonNode arr = item.path("embedding");
                if (index < 0 || index >= result.length || !arr.isArray()) {
                    throw new AiGatewayClient.AiCallException("嵌入响应格式异常：index=" + index);
                }
                float[] v = new float[arr.size()];
                for (int i = 0; i < arr.size(); i++) {
                    v[i] = (float) arr.get(i).asDouble();
                }
                result[index] = v;
            }
            for (int i = 0; i < result.length; i++) {
                if (result[i] == null) {
                    throw new AiGatewayClient.AiCallException("嵌入响应缺少第 " + i + " 项向量");
                }
            }
            return result;
        } catch (AiGatewayClient.AiCallException e) {
            throw e;
        } catch (IOException e) {
            throw new AiGatewayClient.AiCallException("嵌入响应解析失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 生产 HTTP 通道（参照 AiGatewayClient.embedBatch：OpenAI 兼容 + Bearer）
    // ------------------------------------------------------------------

    /**
     * 生产嵌入 HTTP 调用：POST {aiBaseUrl}/v1/embeddings，Authorization: Bearer。
     * 配置缺失抛 AiConfigException；HTTP 非 2xx / 连接失败抛 AiCallException。
     * 不做限速（批量入库是后台任务，逐批 1s 限速会拖慢索引），重试由上层任务层负责。
     */
    private static String postEmbeddings(GlobalConfig cfg, String model, List<String> texts)
            throws Exception {
        if (isBlank(cfg.getAiBaseUrl()) || isBlank(cfg.getAiApiKey())) {
            throw new AiGatewayClient.AiConfigException(
                    "AI 配置不完整：请联系管理员在「系统管理 → 全局配置」中填写 AI Base URL 与 API Key");
        }
        String url = trimEnd(cfg.getAiBaseUrl(), '/') + "/v1/embeddings";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", texts);
        ObjectMapper mapper = new ObjectMapper();

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(180_000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + cfg.getAiApiKey());
        try (OutputStream out = conn.getOutputStream()) {
            out.write(mapper.writeValueAsBytes(body));
        }
        int status = conn.getResponseCode();
        String text = readStream(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        if (status >= 400) {
            throw new AiGatewayClient.AiCallException("嵌入调用失败（HTTP " + status + "）："
                    + (text == null ? "" : text.length() > 200 ? text.substring(0, 200) : text));
        }
        return text;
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

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String trimEnd(String s, char c) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == c) {
            end--;
        }
        return s.substring(0, end);
    }
}
