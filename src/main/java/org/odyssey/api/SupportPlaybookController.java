package org.odyssey.api;

import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.store.SupportPlaybookStore;
import org.odyssey.store.TicketStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能支持排查套路（playbook）接口（spec-smart-support-m1 Task 11）：
 * - GET    /api/support/playbooks        套路列表（含 id/scopeType/scopeKey/content/updatedAt）
 * - POST   /api/support/playbooks        新增/更新（upsert，body {scopeType, scopeKey, content}）
 * - DELETE /api/support/playbooks/{id}   删除
 * 校验失败抛 IllegalArgumentException（全局异常处理器转 400）；写操作记审计
 * （target=智能支持，event=修改，module=排查套路）。
 */
@RestController
@RequestMapping("/api/support/playbooks")
public class SupportPlaybookController {

    /** 单条套路内容最大长度（超出拒绝入库） */
    private static final int MAX_CONTENT_LENGTH = 512;

    private final SupportPlaybookStore playbookStore;
    private final TicketStore ticketStore;
    private final AuthService authService;
    private final AuditService auditService;

    public SupportPlaybookController(SupportPlaybookStore playbookStore,
                                     TicketStore ticketStore,
                                     AuthService authService,
                                     AuditService auditService) {
        this.playbookStore = playbookStore;
        this.ticketStore = ticketStore;
        this.authService = authService;
        this.auditService = auditService;
    }

    /** 套路列表 */
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> playbooks = new ArrayList<>();
        for (Map<String, Object> r : playbookStore.list()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", r.get("id"));
            out.put("scopeType", r.get("scope_type"));
            out.put("scopeKey", r.get("scope_key"));
            out.put("content", r.get("content"));
            out.put("updatedBy", r.get("updated_by"));
            out.put("updatedAt", r.get("updated_at"));
            playbooks.add(out);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("playbooks", playbooks);
        return result;
    }

    /** 新增/更新套路（同 scope 同 key 幂等覆盖） */
    @PostMapping
    public Map<String, Object> upsert(@RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String scopeType = trimToNull(asString(body.get("scopeType")));
        String scopeKey = trimToNull(asString(body.get("scopeKey")));
        String content = trimToNull(asString(body.get("content")));

        // scopeType 只允许三枚举
        if (!"global".equals(scopeType) && !"product".equals(scopeType) && !"env".equals(scopeType)) {
            throw new IllegalArgumentException("scopeType 必须是 global/product/env 之一");
        }
        if (content == null) {
            throw new IllegalArgumentException("content 不能为空");
        }
        if (content.length() > MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException("排查套路内容不能超过 512 字（当前 " + content.length() + " 字）");
        }
        // global 无具体对象，scopeKey 置空；product 的 scopeKey 必须是已存在的产品线名；env 不强校验（客户名随时可加）
        if ("global".equals(scopeType)) {
            scopeKey = null;
        } else {
            if (scopeKey == null) {
                throw new IllegalArgumentException("scopeKey 不能为空");
            }
            if ("product".equals(scopeType) && !ticketStore.listProductNames().contains(scopeKey)) {
                throw new IllegalArgumentException("产品线不存在：" + scopeKey);
            }
        }

        String user = authService.currentUser(request);
        String userName = authService.currentUserName(request);
        playbookStore.upsert(scopeType, scopeKey, content, userName != null ? userName : user);
        auditService.record(user, userName, "智能支持", AuditService.EVENT_UPDATE,
                scopeType + ":" + (scopeKey == null ? "" : scopeKey), "排查套路", "新增/更新");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /** 删除指定套路 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id, HttpServletRequest request) {
        // 先定位行取 scope 信息用于审计；不存在直接 400
        String targetName = null;
        for (Map<String, Object> r : playbookStore.list()) {
            if (r.get("id") != null && ((Number) r.get("id")).longValue() == id) {
                Object key = r.get("scope_key");
                targetName = r.get("scope_type") + ":" + (key == null ? "" : key);
                break;
            }
        }
        if (targetName == null) {
            throw new IllegalArgumentException("排查套路不存在：" + id);
        }
        playbookStore.delete(id);
        String user = authService.currentUser(request);
        String userName = authService.currentUserName(request);
        auditService.record(user, userName, "智能支持", AuditService.EVENT_UPDATE,
                targetName, "排查套路", "删除");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    /** 取字符串字段并转 String；null 安全 */
    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 去首尾空白；全空白返回 null */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
