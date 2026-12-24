package org.odyssey.service.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 知识库视觉 OCR 服务（图片与扫描件）：单次多模态调用同时产出
 * 「图中全部文字（逐块，保留「块k：」前缀）」与「画面语义摘要一句话」。
 *
 * 生产链路经 {@link OcrChatInvoker} 函数式接口间接调用 AiGatewayClient 多模态通道
 * （AiImage + chat），便于测试打桩；不直接依赖具体类。
 *
 * 语义约定：
 * - prompt 要求模型输出严格 JSON：{"blocks":[{"text":"..."}],"summary":"..."}
 * - 解析容错：JSON 解析失败 → 整个返回文本作为单块 text、summary 空、confidence 0.5
 * - 低质量阈值（odyssey.kb.ocr-min-chars，默认 50）：识别文字去空白后不足阈值
 *   → text 置空返回（低质量标记由调用方判定），summary 保留
 * - 网关调用异常原样抛出（由任务层转 EX-05/EX-20 失败语义）
 */
@Service
public class VisionOcrService {

    /** JSON 解析成功的置信度 */
    private static final double CONFIDENCE_OK = 1.0;
    /** 解析失败兜底（整段文本作为单块）的置信度 */
    private static final double CONFIDENCE_FALLBACK = 0.5;

    /** OCR prompt：要求模型输出严格 JSON，逐块识别 + 一句话摘要 */
    private static final String OCR_PROMPT =
            "你是视觉 OCR 助手。请识别图片中出现的全部文字，并只输出一个严格的 JSON 对象"
                    + "（不要输出任何解释，不要用 markdown 代码围栏包裹），格式为："
                    + "{\"blocks\":[{\"text\":\"图中第一块文字\"},{\"text\":\"图中第二块文字\"}],"
                    + "\"summary\":\"画面语义摘要一句话\"}。"
                    + "要求：blocks 按图中文字出现的区域顺序逐块拆分，text 保留原文（不要翻译、不要改写）；"
                    + "summary 用一句话概括图片画面内容。";

    private final ObjectMapper mapper = new ObjectMapper();
    private final OcrChatInvoker invoker;
    /** 低质量阈值：识别文字去空白后少于该字符数 → text 置空 */
    private final int minChars;

    /** 生产构造：包装 AiGatewayClient 多模态通道（image 块在前、prompt 在后） */
    @Autowired
    public VisionOcrService(AiGatewayClient gateway, OdysseyProperties properties) {
        this((image, mediaType, prompt) -> gateway.chat("system", null, prompt,
                        Collections.singletonList(new AiGatewayClient.AiImage(
                                mediaType, Base64.getEncoder().encodeToString(image))), 4096),
                properties);
    }

    /** 打桩构造（包级私有）：测试注入固定返回的 invoker */
    VisionOcrService(OcrChatInvoker invoker, OdysseyProperties properties) {
        this.invoker = invoker;
        this.minChars = properties.getKb().getOcrMinChars();
    }

    /** 网关调用函数式接口：隔离 AiGatewayClient 具体类，便于测试打桩 */
    @FunctionalInterface
    public interface OcrChatInvoker {
        /**
         * 发起一次多模态调用。
         *
         * @param image     图片原始字节
         * @param mediaType 规范化的 MIME 类型（image/png 等）
         * @param prompt    OCR 提示词
         * @return 模型返回的正文文本
         */
        String invoke(byte[] image, String mediaType, String prompt);
    }

    /**
     * 识别入口：单次多模态调用产出全部文字与画面摘要。
     *
     * @param imageBytes 图片完整字节
     * @param mediaType  图片格式：png/jpg/jpeg/webp（或对应 image/* MIME），非法格式抛 IllegalArgumentException
     */
    public OcrResult ocr(byte[] imageBytes, String mediaType) {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("图片内容不能为空");
        }
        String canonical = canonicalMediaType(mediaType);
        // 网关异常（AiCallException/AiConfigException 等）原样抛出，由任务层转失败语义
        String raw = invoker.invoke(imageBytes, canonical, OCR_PROMPT);

        Parsed parsed = parseModelOutput(raw);
        if (parsed.contentChars < minChars) {
            // 低质量：识别文字去空白不足阈值 → text 置空，summary 保留，调用方标记低质量
            return new OcrResult("", parsed.summary, parsed.confidence);
        }
        return new OcrResult(parsed.text, parsed.summary, parsed.confidence);
    }

    // ------------------------------------------------------------------
    // 图片格式映射
    // ------------------------------------------------------------------

    /** 把 png/jpg/jpeg/webp（或 image/* MIME）规范化为网关要求的 image/* MIME；非法格式抛异常 */
    private static String canonicalMediaType(String mediaType) {
        if (mediaType == null || mediaType.trim().isEmpty()) {
            throw new IllegalArgumentException("图片格式不能为空");
        }
        String lower = mediaType.trim().toLowerCase(Locale.ROOT);
        switch (lower) {
            case "png":
            case "image/png":
                return "image/png";
            case "jpg":
            case "jpeg":
            case "image/jpg":
            case "image/jpeg":
                return "image/jpeg";
            case "webp":
            case "image/webp":
                return "image/webp";
            default:
                throw new IllegalArgumentException(
                        "不支持的图片格式：" + mediaType + "（支持 png/jpg/jpeg/webp）");
        }
    }

    // ------------------------------------------------------------------
    // 模型输出解析（容错）
    // ------------------------------------------------------------------

    /** 解析中间结果：拼接后的 text / 摘要 / 置信度 / 识别内容去空白字符数 */
    private static class Parsed {
        final String text;
        final String summary;
        final double confidence;
        final int contentChars;

        Parsed(String text, String summary, double confidence, int contentChars) {
            this.text = text;
            this.summary = summary;
            this.confidence = confidence;
            this.contentChars = contentChars;
        }
    }

    /**
     * 解析模型输出：正常路径取 blocks 数组逐块拼「块k：」前缀文本；
     * 解析失败（非 JSON / 无有效块）→ 整个返回文本作为单块、summary 空、confidence 0.5。
     */
    private Parsed parseModelOutput(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        JsonNode root = tryParseJson(trimmed);
        if (root != null && root.has("blocks") && root.path("blocks").isArray()
                && root.path("blocks").size() > 0) {
            List<String> blocks = new ArrayList<>();
            for (JsonNode b : root.path("blocks")) {
                String t = b.path("text").asText("");
                if (!t.trim().isEmpty()) {
                    blocks.add(t.trim());
                }
            }
            if (!blocks.isEmpty()) {
                StringBuilder text = new StringBuilder();
                int contentChars = 0;
                for (int i = 0; i < blocks.size(); i++) {
                    if (i > 0) {
                        text.append('\n');
                    }
                    // 「块k：」前缀保留在 text 中，便于切块后以 locator=块k 引用
                    text.append("块").append(i + 1).append('：').append(blocks.get(i));
                    contentChars += blocks.get(i).replaceAll("\\s+", "").length();
                }
                String summary = root.path("summary").asText("");
                return new Parsed(text.toString(), summary, CONFIDENCE_OK, contentChars);
            }
        }
        // 解析容错：整个返回文本作为单块 text、summary 空、confidence 0.5
        int contentChars = trimmed.replaceAll("\\s+", "").length();
        return new Parsed("块1：" + trimmed, "", CONFIDENCE_FALLBACK, contentChars);
    }

    /**
     * 容错提取 JSON：剥掉 markdown 代码围栏，截取首个 { 到末个 } 之间内容解析；
     * 解析失败返回 null（调用方走兜底）。
     */
    private JsonNode tryParseJson(String s) {
        if (s.isEmpty()) {
            return null;
        }
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            int lastFence = s.lastIndexOf("```");
            if (firstNewline >= 0 && lastFence > firstNewline) {
                s = s.substring(firstNewline + 1, lastFence).trim();
            }
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return mapper.readTree(s.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }
}
