package com.wms.analyzer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * 统一异常出口：把异常翻译成前端能直接展示的 message，而不是一坨堆栈。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(SessionSupport.NotLoggedInException.class)
    public ResponseEntity<Map<String, Object>> notLoggedIn(SessionSupport.NotLoggedInException e,
                                                          HttpServletRequest request) {
        return build(request, HttpStatus.UNAUTHORIZED, e.getMessage(), "NOT_LOGGED_IN", e);
    }

    @ExceptionHandler(SessionSupport.ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> forbidden(SessionSupport.ForbiddenException e,
                                                        HttpServletRequest request) {
        return build(request, HttpStatus.FORBIDDEN, e.getMessage(), "FORBIDDEN", e);
    }

    /**
     * 还没选项目：前端收到 NEED_PROJECT 就弹出项目选择页。
     * 用 409 而不是 401，避免和「未登录」混在一起把用户踢回登录页。
     */
    @ExceptionHandler(SessionSupport.ProjectNotSelectedException.class)
    public ResponseEntity<Map<String, Object>> needProject(SessionSupport.ProjectNotSelectedException e,
                                                          HttpServletRequest request) {
        return build(request, HttpStatus.CONFLICT, e.getMessage(), "NEED_PROJECT", e);
    }

    /** 初始口令还没改：前端收到 MUST_CHANGE_PASSWORD 就切到改密页。 */
    @ExceptionHandler(SessionSupport.PasswordChangeRequiredException.class)
    public ResponseEntity<Map<String, Object>> mustChangePassword(SessionSupport.PasswordChangeRequiredException e,
                                                                 HttpServletRequest request) {
        return build(request, HttpStatus.FORBIDDEN, e.getMessage(), "MUST_CHANGE_PASSWORD", e);
    }

    @ExceptionHandler(TooManyRequestsException.class)
    public ResponseEntity<Map<String, Object>> tooMany(TooManyRequestsException e, HttpServletRequest request) {
        return build(request, HttpStatus.TOO_MANY_REQUESTS, e.getMessage(), "TOO_MANY_REQUESTS", e);
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, Object>> badRequest(RuntimeException e, HttpServletRequest request) {
        return build(request, HttpStatus.BAD_REQUEST, e.getMessage(), "BAD_REQUEST", e);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> tooLarge(MaxUploadSizeExceededException e, HttpServletRequest request) {
        return build(request, HttpStatus.BAD_REQUEST, "上传的文件过大，单个日志请控制在 100MB 以内", "TOO_LARGE", e);
    }

    /**
     * 方法不支持。正常情况会被只读过滤器先挡掉并返回 405；
     * 这里兜住那些"过滤器放行、但 Spring 匹配不到方法"的请求，避免变成 500。
     */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> methodNotSupported(
            org.springframework.web.HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        return build(request, HttpStatus.METHOD_NOT_ALLOWED,
                "本平台对代码仓库只读，不支持 " + e.getMethod() + " 操作", "METHOD_NOT_ALLOWED", e);
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> mediaTypeNotSupported(
            org.springframework.web.HttpMediaTypeNotSupportedException e, HttpServletRequest request) {
        return build(request, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "不支持的请求内容类型: " + e.getContentType(),
                "UNSUPPORTED_MEDIA_TYPE", e);
    }

    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> missingParam(
            org.springframework.web.bind.MissingServletRequestParameterException e, HttpServletRequest request) {
        return build(request, HttpStatus.BAD_REQUEST, "缺少必需参数: " + e.getParameterName(), "MISSING_PARAM", e);
    }

    @ExceptionHandler(org.springframework.web.bind.MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> invalidBody(
            org.springframework.web.bind.MethodArgumentNotValidException e, HttpServletRequest request) {
        return build(request, HttpStatus.BAD_REQUEST, "请求参数不合法: " + e.getMessage(), "INVALID_BODY", e);
    }

    /**
     * 客户端只要 {@code text/event-stream}（或 {@code text/html}），而我们只有 JSON 能回。
     *
     * <p>专门接住它是因为这一条<b>连错误体都写不出去</b>：若按常规 {@link #build} 回 JSON，
     * 序列化时会再抛一次同样的异常，最后在日志里留下一屏几十行的堆栈 —— 而它每次提问都会发生一次
     * （内核的 MCP 客户端会用 GET 探一下推送流），真正的故障反而被淹掉。
     * 所以这里只回状态码、不带响应体，并照常留一行能看出"是谁在问哪个地址"的 WARN。
     */
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> notAcceptable(
            org.springframework.web.HttpMediaTypeNotAcceptableException e, HttpServletRequest request) {
        logHandled(request, HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE",
                "客户端不接受本服务能返回的内容类型，错误详情无法以 JSON 回给它", e);
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> other(Exception e, HttpServletRequest request) {
        // 这一条不再单独打日志：下面的 build 会按 500 记一条带堆栈的 ERROR，避免同一个异常出现两行
        return build(request, HttpStatus.INTERNAL_SERVER_ERROR,
                "服务器处理失败: " + com.wms.analyzer.service.GitService.rootMessage(e), "ERROR", e);
    }

    private ResponseEntity<Map<String, Object>> build(HttpServletRequest request, HttpStatus status, String message,
                                                      String code, Throwable cause) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.FALSE);
        m.put("message", message == null ? status.getReasonPhrase() : message);
        m.put("code", code);
        logHandled(request, status, code, (String) m.get("message"), cause);
        return ResponseEntity.status(status).body(m);
    }

    /**
     * 每个被处理的失败请求都留一行：排查"这个接口在这个环境为什么返回 4xx/5xx"时直接看日志。
     *
     * <p>4xx 是可预期的拒绝，用 WARN 且不打堆栈；5xx 需要人工介入，用 ERROR 并带堆栈。
     * 这里是唯一的落点 —— 各 handler 方法体里不要再各打一遍，否则同一个异常会出现两行。
     */
    private void logHandled(HttpServletRequest request, HttpStatus status, String code, String message,
                            Throwable cause) {
        String method = request == null ? "-" : request.getMethod();
        String uri = request == null ? "-" : request.getRequestURI();
        String exceptionType = cause == null ? "-" : cause.getClass().getSimpleName();
        if (status.is5xxServerError()) {
            log.error("请求失败 {} {} -> {} {}，异常 {}，消息：{}", method, uri, status.value(), code, exceptionType,
                    brief(message), cause);
        } else {
            log.warn("请求被拒绝 {} {} -> {} {}，异常 {}，消息：{}", method, uri, status.value(), code, exceptionType,
                    brief(message));
        }
    }

    /** 消息摘要：异常 message 可能很长（参数校验异常会带整段说明），压成一行并截断。 */
    private static String brief(String message) {
        if (message == null) {
            return "-";
        }
        String one = message.replaceAll("\\s+", " ").trim();
        return one.length() <= 200 ? one : one.substring(0, 200) + "…";
    }
}
