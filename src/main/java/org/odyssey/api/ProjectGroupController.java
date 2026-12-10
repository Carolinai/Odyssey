package org.odyssey.api;

import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.store.ProjectGroupStore;
import org.odyssey.store.UserNameStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目组管理接口（智能支持优化轮 Task 2）：为「委派转发」提供项目组数据（组 = 成员 + 唯一优先接收人）。
 * - GET    /api/project-groups                 组列表（含成员）
 * - POST   /api/project-groups                 建组 {name}，重名 400
 * - PUT    /api/project-groups/{id}            改组名 {name}
 * - DELETE /api/project-groups/{id}            删组（级联成员）
 * - POST   /api/project-groups/{id}/members    加成员 {user, isPriority}（isPriority=true 挤掉旧优先人）
 * - DELETE /api/project-groups/{id}/members/{user}  移除成员
 * - PUT    /api/project-groups/{id}/priority/{user} 设为优先接收人
 * 校验失败抛 IllegalArgumentException（全局异常处理器转 400）；写操作记审计
 * （target=项目组设置，targetName=组名或成员账号，module=项目组管理）。
 * 成员仅存账号字符串，不校验账号存在性（转派时才校验）。
 * 优化轮 Task 5：成员账号旁附中文姓名（UserNameStore 映射，缺失回显账号）。
 */
@RestController
@RequestMapping("/api/project-groups")
public class ProjectGroupController {

    private final ProjectGroupStore groupStore;
    private final AuthService authService;
    private final AuditService auditService;
    private final UserNameStore userNameStore;

    public ProjectGroupController(ProjectGroupStore groupStore,
                                  AuthService authService,
                                  AuditService auditService,
                                  UserNameStore userNameStore) {
        this.groupStore = groupStore;
        this.authService = authService;
        this.auditService = auditService;
        this.userNameStore = userNameStore;
    }

    /**
     * 组列表（含成员）。成员账号旁附中文姓名（优化轮 Task 5 姓名映射）：
     * UserNameStore 有映射取姓名，缺失回显账号兜底。
     */
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> groups = groupStore.listGroups();
        for (Map<String, Object> group : groups) {
            List<Map<String, Object>> members = membersOf(group);
            for (Map<String, Object> member : members) {
                member.put("name", displayName(String.valueOf(member.get("user"))));
            }
            // 组创建人姓名旁注（冒烟反馈）：UserNameStore 映射，缺失回显账号兜底
            Object createdBy = group.get("created_by");
            group.put("createdByName", createdBy == null
                    ? null : displayName(String.valueOf(createdBy)));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("groups", groups);
        return result;
    }

    /** 取组的成员列表（listGroups 产物中恒有 members 键；防御非 Map 元素） */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> membersOf(Map<String, Object> group) {
        Object members = group.get("members");
        if (!(members instanceof List)) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object o : (List<?>) members) {
            if (o instanceof Map) {
                result.add((Map<String, Object>) o);
            }
        }
        return result;
    }

    /** 账号 → 展示名：UserNameStore 映射缺失回显账号兜底 */
    private String displayName(String user) {
        String name = userNameStore.nameOf(user);
        return name == null || name.trim().isEmpty() ? user : name;
    }

    /** 建组 {name}；重名/空白/超长 400 */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String name = trimToNull(asString(body.get("name")));
        if (name == null) {
            throw new IllegalArgumentException("项目组名称不能为空");
        }
        String user = authService.currentUser(request);
        String userName = authService.currentUserName(request);
        long id = groupStore.createGroup(name, user);
        auditService.record(user, userName, "项目组设置", AuditService.EVENT_CREATE,
                name, "项目组管理", "创建项目组：" + name);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("saved", true);
        return result;
    }

    /** 改组名 {name}；组不存在/重名 400 */
    @PutMapping("/{id}")
    public Map<String, Object> rename(@PathVariable long id,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String name = trimToNull(asString(body.get("name")));
        if (name == null) {
            throw new IllegalArgumentException("项目组名称不能为空");
        }
        // 改名前取旧组名用于审计；不存在时 store 也会拦（400）
        Map<String, Object> group = groupStore.getGroup(id);
        groupStore.updateGroupName(id, name);
        String user = authService.currentUser(request);
        String userName = authService.currentUserName(request);
        String oldName = group == null ? String.valueOf(id) : String.valueOf(group.get("name"));
        auditService.record(user, userName, "项目组设置", AuditService.EVENT_UPDATE,
                name, "项目组管理", "组名修改：" + oldName + " → " + name);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /** 删组（级联成员）；组不存在 400 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id, HttpServletRequest request) {
        // 先取组名用于审计与存在性校验
        Map<String, Object> group = groupStore.getGroup(id);
        if (group == null) {
            throw new IllegalArgumentException("项目组不存在：" + id);
        }
        String name = String.valueOf(group.get("name"));
        groupStore.deleteGroup(id);
        String user = authService.currentUser(request);
        String userName = authService.currentUserName(request);
        auditService.record(user, userName, "项目组设置", AuditService.EVENT_DELETE,
                name, "项目组管理", "删除项目组（含成员）：" + name);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    /** 加成员 {user, isPriority}；组不存在/账号空白/成员重复 400；isPriority=true 时挤掉该组旧优先人 */
    @PostMapping("/{id}/members")
    public Map<String, Object> addMember(@PathVariable long id,
                                         @RequestBody Map<String, Object> body,
                                         HttpServletRequest request) {
        String user = trimToNull(asString(body.get("user")));
        if (user == null) {
            throw new IllegalArgumentException("成员账号不能为空");
        }
        boolean isPriority = Boolean.TRUE.equals(body.get("isPriority"))
                || "true".equalsIgnoreCase(asString(body.get("isPriority")));
        String groupName = groupNameForAudit(id);
        groupStore.addMember(id, user, isPriority);
        String operator = authService.currentUser(request);
        String operatorName = authService.currentUserName(request);
        auditService.record(operator, operatorName, "项目组设置", AuditService.EVENT_UPDATE,
                user, "项目组管理", "添加成员 " + user + " 到项目组「" + groupName + "」"
                        + (isPriority ? "（设为优先接收人）" : ""));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /** 移除成员；组/成员不存在 400 */
    @DeleteMapping("/{id}/members/{user}")
    public Map<String, Object> removeMember(@PathVariable long id,
                                            @PathVariable String user,
                                            HttpServletRequest request) {
        String groupName = groupNameForAudit(id);
        groupStore.removeMember(id, user);
        String operator = authService.currentUser(request);
        String operatorName = authService.currentUserName(request);
        auditService.record(operator, operatorName, "项目组设置", AuditService.EVENT_UPDATE,
                user, "项目组管理", "从项目组「" + groupName + "」移除成员 " + user);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    /** 设为优先接收人（同组唯一，挤掉旧优先人）；组/成员不存在 400 */
    @PutMapping("/{id}/priority/{user}")
    public Map<String, Object> setPriority(@PathVariable long id,
                                           @PathVariable String user,
                                           HttpServletRequest request) {
        String groupName = groupNameForAudit(id);
        groupStore.setPriority(id, user);
        String operator = authService.currentUser(request);
        String operatorName = authService.currentUserName(request);
        auditService.record(operator, operatorName, "项目组设置", AuditService.EVENT_UPDATE,
                user, "项目组管理", "将项目组「" + groupName + "」的优先接收人设为 " + user);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /** 取组名用于审计；组不存在抛 400（保持与 store 校验一致的口径） */
    private String groupNameForAudit(long id) {
        Map<String, Object> group = groupStore.getGroup(id);
        if (group == null) {
            throw new IllegalArgumentException("项目组不存在：" + id);
        }
        return String.valueOf(group.get("name"));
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
