package org.odyssey.service.kb;

/**
 * 受检语义异常：文件扩展名不在本服务支持范围内（如 .zip、图片等）。
 * 图片类文件由 Task 3 的视觉 OCR 服务处理，不走本服务。
 */
public class UnsupportedFormatException extends Exception {

    private static final long serialVersionUID = 1L;

    public UnsupportedFormatException(String message) {
        super(message);
    }
}
