package com.wms.analyzer.dsh;

/**
 * DeepSeek Harness 内核相关的失败。
 *
 * <p>这类异常一律是"内核用不了"，不是"模型答不出来"：进程起不来、握手超时、会话创建失败、
 * 内核提前退出……分析流程把它当成一次失败的提问，把原因原样讲给用户（而不是含糊地说"分析失败"）。
 */
public class DshException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DshException(String message) {
        super(message);
    }

    public DshException(String message, Throwable cause) {
        super(message, cause);
    }
}
