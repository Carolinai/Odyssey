package org.odyssey.service.kb;

/**
 * 知识库切片：入库管道送入嵌入模型的最小检索单元。
 *
 * <p>seq 在整篇文档内从 1 连续递增；locatorType/locator 继承来源块；
 * 超长块二次切分时 locator 追加 “-片k” 子序号，便于溯源到原行组/段落。
 */
public class Chunk {

    /** 全文档内从 1 连续递增的切片序号 */
    private final int seq;

    /** 切片正文 */
    private String text;

    /** 来源块类型：page / paragraph / sheet_row / ocr_block */
    private final String locatorType;

    /** 来源定位（超长块二次切分时带 “-片k” 子序号） */
    private final String locator;

    /** 是否来自图片 OCR 块（用于前端展示与检索过滤） */
    private final boolean ocrFlag;

    public Chunk(int seq, String text, String locatorType, String locator, boolean ocrFlag) {
        this.seq = seq;
        this.text = text;
        this.locatorType = locatorType;
        this.locator = locator;
        this.ocrFlag = ocrFlag;
    }

    /**
     * 文档末尾的短块并入前一片时追加文本（用换行连接）。
     * 仅限同包切片服务使用。
     */
    void appendText(String extra) {
        this.text = this.text + "\n" + extra;
    }

    public int getSeq() {
        return seq;
    }

    public String getText() {
        return text;
    }

    public String getLocatorType() {
        return locatorType;
    }

    public String getLocator() {
        return locator;
    }

    public boolean isOcrFlag() {
        return ocrFlag;
    }

    @Override
    public String toString() {
        return "Chunk{" + seq + ", " + text.length() + " chars, " + locatorType + " " + locator
                + (ocrFlag ? ", ocr" : "") + "}";
    }
}
