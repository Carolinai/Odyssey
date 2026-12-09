package org.odyssey.api;

import org.odyssey.service.AuthService;
import org.odyssey.service.SupportAttachmentService;
import org.odyssey.store.ChatStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;

/**
 * 智能支持附件上传接口（spec-smart-support-m1 Task 3）。
 *
 * POST /api/support/sessions/{sessionId}/attachments（multipart 字段 "file"）
 * 返回 {name, uuid, kind, files}；校验失败（空文件/超 100MB/类型不支持/归档越界）
 * 由 ApiExceptionHandler 统一转 400 {message}。
 * 会话归属校验（优化轮写口径，与 SupportController 一致）：附件上传为写操作，仅会话当前
 * 归属人（owner）可上传；非归属人的原创建人 400「当前由 xx 处理中」，其余 404 防泄露。
 */
@RestController
@RequestMapping("/api/support/sessions/{sessionId}/attachments")
public class SupportAttachmentController {

    private final SupportAttachmentService attachmentService;
    private final ChatStore chatStore;
    private final AuthService authService;

    public SupportAttachmentController(SupportAttachmentService attachmentService,
                                       ChatStore chatStore, AuthService authService) {
        this.attachmentService = attachmentService;
        this.chatStore = chatStore;
        this.authService = authService;
    }

    /**
     * 上传附件：归档自动解包，office 提取文本，纯文本直接落盘。
     * 终态拦截（优化单 10）：resolved 后所有人都只能查看，附件上传一律 400。
     */
    @PostMapping
    public Map<String, Object> upload(@PathVariable long sessionId,
                                      @RequestParam("file") MultipartFile file,
                                      HttpServletRequest request) throws IOException {
        Map<String, Object> session = requireWriteSession(sessionId, request);
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决，不可再操作");
        }
        return attachmentService.store(sessionId, file);
    }

    /**
     * 会话存在且当前用户是归属人（写操作统一口径，优化轮单归属人模型）：
     * 非归属人的原创建人 400「当前由 xx 处理中」（原提问人只读），其余 404 防泄露
     * （同 SupportController.requireWriteSession），返回会话行供端点续做状态机校验。
     */
    private Map<String, Object> requireWriteSession(long id, HttpServletRequest request) {
        Map<String, Object> session = chatStore.findSession(id);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        String user = authService.currentUser(request);
        if (String.valueOf(session.get("owner")).equals(user)) {
            return session;
        }
        if (String.valueOf(session.get("created_by")).equals(user)) {
            throw new IllegalArgumentException("当前由 " + session.get("owner") + " 处理中，原提问人只读");
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
    }
}
