package org.odyssey.service.kb;

/**
 * 受检语义异常：文档受密码/权限保护，无法读取文本。
 * 供任务层捕获后把入库任务置为对应失败状态（区别于格式不支持与解析故障）。
 */
public class EncryptedDocException extends Exception {

    private static final long serialVersionUID = 1L;

    public EncryptedDocException(String message) {
        super(message);
    }

    public EncryptedDocException(String message, Throwable cause) {
        super(message, cause);
    }
}
