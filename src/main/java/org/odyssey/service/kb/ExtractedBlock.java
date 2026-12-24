package org.odyssey.service.kb;

/**
 * 提取出的一个文本块：知识库入库管道的最小切分单元。
 * 每个块都带定位信息（locatorType + locator），供后续引用溯源时标明出处。
 */
public class ExtractedBlock {

    /** 块类型：page（PDF/PPT 按页）/ paragraph（docx/txt/md/csv 按段落）/ sheet_row（表格按行组）/ ocr_block（图片 OCR，Task 3 使用） */
    private final String locatorType;

    /** 定位描述，如 "第3页" / "段落12" / "Sheet1!行5-24" / "块3" */
    private final String locator;

    /** 块正文文本（已去除首尾空白） */
    private final String text;

    public ExtractedBlock(String locatorType, String locator, String text) {
        this.locatorType = locatorType;
        this.locator = locator;
        this.text = text;
    }

    public String getLocatorType() {
        return locatorType;
    }

    public String getLocator() {
        return locator;
    }

    public String getText() {
        return text;
    }

    @Override
    public String toString() {
        return "ExtractedBlock{" + locatorType + " " + locator + ", " + text.length() + " chars}";
    }
}
