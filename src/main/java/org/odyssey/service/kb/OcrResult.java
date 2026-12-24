package org.odyssey.service.kb;

/**
 * 视觉 OCR 单次识别结果。
 *
 * text 为图中全部文字，逐块拼接并保留「块k：」前缀（块间换行分隔），
 * 便于后续切块时以 locator=块k 引用原文位置；识别文字过少（低质量）时 text 为空串。
 * summary 为画面语义摘要一句话；confidence 为置信度（解析成功 1.0 / 解析兜底 0.5）。
 */
public class OcrResult {

    private final String text;
    private final String summary;
    private final double confidence;

    public OcrResult(String text, String summary, double confidence) {
        this.text = text;
        this.summary = summary;
        this.confidence = confidence;
    }

    /** 图中全部文字（逐块带「块k：」前缀）；低质量时为空串 */
    public String getText() {
        return text;
    }

    /** 画面语义摘要一句话 */
    public String getSummary() {
        return summary;
    }

    /** 置信度：JSON 解析成功 1.0，解析失败兜底 0.5 */
    public double getConfidence() {
        return confidence;
    }
}
