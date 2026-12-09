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
 * 会话归属校验：会话可参与人（创建人或认领人，M2 双角色）可上传，否则 404 防泄露（与 SupportController 一致）。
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

    /** 上传附件：归档自动解包，office 提取文本，纯文本直接落盘 */
    @PostMapping
    public Map<String, Object> upload(@PathVariable long sessionId,
                                      @RequestParam("file") MultipartFile file,
                                      HttpServletRequest request) throws IOException {
        requireParticipateSession(sessionId, request);
        return attachmentService.store(sessionId, file);
    }

    /**
     * 会话存在且当前用户可参与（创建人或认领人，M2 双角色；open 态 claimed_by 为 null，
     * 表达式天然退化为仅创建人），否则 404（不泄露他人会话的存在性，同 QaController/SupportController）。
     */
    private void requireParticipateSession(long id, HttpServletRequest request) {
        Map<String, Object> session = chatStore.findSession(id);
        String user = authService.currentUser(request);
        if (session == null
                || !(String.valueOf(session.get("created_by")).equals(user)
                        || user.equals(session.get("claimed_by")))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
    }
}
