package org.odyssey.api;

import org.odyssey.store.DuplicateEnvironmentException;
import org.odyssey.store.EnvironmentNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MultipartException;

import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/**
 * 统一错误响应：JSON 格式 { "message": "..." }。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(EnvironmentNotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(EnvironmentNotFoundException e) {
        return body(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(DuplicateEnvironmentException.class)
    public ResponseEntity<Map<String, String>> duplicate(DuplicateEnvironmentException e) {
        return body(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(ImageController.ImageNotFoundException.class)
    public ResponseEntity<Map<String, String>> imageNotFound(ImageController.ImageNotFoundException e) {
        return body(HttpStatus.NOT_FOUND, e.getMessage());
    }

    /** 知识库问答「非本人会话」（403 语义，B2 Task 13）：归属校验失败统一按 403 返回，避免误报 500 */
    @ExceptionHandler(org.odyssey.service.kb.KbChatService.AccessDeniedException.class)
    public ResponseEntity<Map<String, String>> kbAccessDenied(
            org.odyssey.service.kb.KbChatService.AccessDeniedException e) {
        return body(HttpStatus.FORBIDDEN, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /** 状态类校验失败（如反问作答时「当前没有等待中的反问」）按 400 返回，避免误报 500 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> illegalState(IllegalStateException e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(UncheckedIOException.class)
    public ResponseEntity<Map<String, String>> ioError(UncheckedIOException e) {
        log.error("IO 错误", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "数据读写失败：" + e.getMessage());
    }

    /** multipart 请求异常（含超大小上限的 MaxUploadSizeExceededException）按 400 返回，避免误报 500 */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, String>> multipartError(MultipartException e) {
        return body(HttpStatus.BAD_REQUEST, "上传请求无效：" + e.getMessage());
    }

    private static ResponseEntity<Map<String, String>> body(HttpStatus status, String message) {
        Map<String, String> map = new HashMap<>();
        map.put("message", message);
        return ResponseEntity.status(status).body(map);
    }
}
