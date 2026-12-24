package org.odyssey.store.kb;

/**
 * 知识库切片元数据值对象（B1 Task 4）：对应 kb_chunk_meta 一行。
 *
 * <p>与入库管道的 {@link org.odyssey.service.kb.Chunk} 字段一一对应
 * （seq/text/locatorType/locator/ocrFlag），单独建类是为了保持 store 层
 * 不反向依赖 service 层。切片向量不入本对象（在 Qdrant）。
 *
 * <p>chunk_id 生成规则 = doc_id + ":" + seq（替代 PRD 的全局唯一 chunk_id）。
 */
public class KbChunkMeta {

    /** 文档内从 1 连续递增的切片序号 */
    private final int seq;

    /** 切片正文（与 Qdrant payload 双写一致） */
    private final String text;

    /** 来源块类型：page / paragraph / sheet_row / ocr_block */
    private final String locatorType;

    /** 来源定位（超长块二次切分时带 “-片k” 子序号） */
    private final String locator;

    /** 是否来自图片 OCR 块 */
    private final boolean ocrFlag;

    public KbChunkMeta(int seq, String text, String locatorType, String locator, boolean ocrFlag) {
        this.seq = seq;
        this.text = text;
        this.locatorType = locatorType;
        this.locator = locator;
        this.ocrFlag = ocrFlag;
    }

    /** 全局切片标识：doc_id + ":" + seq（引用展示与逐字核对的定位键） */
    public static String chunkId(String docId, int seq) {
        return docId + ":" + seq;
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
        return "KbChunkMeta{" + seq + ", " + locatorType + " " + locator
                + (ocrFlag ? ", ocr" : "") + ", " + text.length() + " chars}";
    }
}
