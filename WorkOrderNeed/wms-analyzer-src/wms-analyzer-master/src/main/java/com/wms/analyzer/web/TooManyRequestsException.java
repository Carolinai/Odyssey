package com.wms.analyzer.web;

/**
 * 请求过于频繁（429）。用于提问限流，防批量套取代码。
 */
public class TooManyRequestsException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TooManyRequestsException(String message) {
        super(message);
    }
}
