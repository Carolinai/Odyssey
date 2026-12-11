package org.odyssey.api;

import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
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
 * 角色管理接口（用户体系 Task 5）：
 * - GET    /api/roles                    角色列表（含各自权限点与该角色下用户数）
 * - POST   /api/roles                    自建角色 {name}（重名 IAE→400）
 * - PUT    /api/roles/{key}/permissions  全量替换角色权限集 {permissions:[keys]}
 * - DELETE /api/roles/{key}              删除自建角色（built_in / 角色下有用户均拒绝）
 *
 * 访问控制口径：整个控制器挂在 /api/roles 前缀下，AuthInterceptor 按权限点映射拦截
 *（roles 权限点仅 super_admin 权限集包含），控制器内不做类级重复校验。
 * 关键防线（计划 Task 5 一字不差 + 审查 I1/M1）：
 * - PUT 权限集：字段缺失/null 拒绝（400「缺少 permissions 字段」，显式 [] = 清空仍允许）；
 *   全部 key 必须 ∈ PermissionRegistry.ALL_PAGE_KEYS（未知 key 拒绝，400）；
 *   users/roles 两个权限点对非 super_admin 角色拒绝授予（400「users/roles 权限点仅超级管理员
 *   可用」，防「自建角色加 users → 用户管理改派任意账号为 super_admin」的两跳提权链）；
 *   super_admin 角色拒绝修改（权限恒为全部，防越权扩权/误操作降权）；
 * - DELETE：built_in 角色拒绝；角色下仍有用户拒绝（提示先转移）。
 * 校验失败抛 IllegalArgumentException（全局异常处理器转 400）；写操作记审计
 *（target=角色管理，targetName=角色名，module=角色管理）。
 */
@RestController
@RequestMapping("/api/roles")
public class RoleAdminController {

    /** 审计操作对象（target）与模块名 */
    private static final String AUDIT_TARGET = "角色管理";

    private final RoleStore roleStore;
    private final OdysseyUserStore userStore;
    private final AuthService authService;
    private final AuditService auditService;

    public RoleAdminController(RoleStore roleStore,
                               OdysseyUserStore userStore,
                               AuthService authService,
                               AuditService auditService) {
        this.roleStore = roleStore;
        this.userStore = userStore;
        this.authService = authService;
        this.auditService = auditService;
    }

    /**
     * 角色全量列表：{roles:[{roleKey, name, builtIn, permissions:[keys], userCount}]}。
     * permissions 为角色当前权限点（super_admin 恒为全部 20 个，写死常量）；
     * userCount 为该角色下存量用户数（删除角色前的前置提示用）。
     */
    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> roles = new ArrayList<>();
        for (Map<String, Object> role : roleStore.listRoles()) {
            String roleKey = String.valueOf(role.get("roleKey"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("roleKey", roleKey);
            item.put("name", role.get("name"));
            item.put("builtIn", role.get("builtIn"));
            item.put("permissions", role.get("permissions"));
            item.put("userCount", userStore.countByRole(roleKey));
            roles.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("roles", roles);
        return result;
    }

    /**
     * 自建角色 {name}：非空、≤50 字、不与现有角色重名（store 校验，IAE→400）。
     * 新角色默认无权限（自建角色初始化为空权限集，由角色管理页勾选授予）。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String name = trimToNull(asString(body.get("name")));
        if (name == null) {
            throw new IllegalArgumentException("角色名称不能为空");
        }
        String roleKey = roleStore.createRole(name);
        audit(request, AuditService.EVENT_CREATE, name,
                "创建角色：" + name + "（key：" + roleKey + "），默认无权限");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        result.put("roleKey", roleKey);
        return result;
    }

    /**
     * 全量替换角色权限集 {permissions:[keys]}（勾选保存）：以提交列表为准（全量替换语义，
     * 显式传空数组 = 清空权限，允许）。校验链：字段缺失/null 抛 IAE「缺少 permissions 字段」
     *（审查 M1 修复：不再静默当空列表清空权限，显式清空必须传 []）；super_admin 拒绝
     *（恒全量不可改）、users/roles 权限点仅 super_admin 可持有（审查 I1）、角色必须存在、
     * 全部 key 必须 ∈ PermissionRegistry.ALL_PAGE_KEYS（未知 key 拒绝）——均由 store
     * 抛 IAE（400）；重复 key 由 store 去重（LinkedHashSet 保序）。
     */
    @PutMapping("/{key}/permissions")
    public Map<String, Object> setPermissions(@PathVariable String key,
                                              @RequestBody Map<String, Object> body,
                                              HttpServletRequest request) {
        Object raw = body.get("permissions");
        if (raw == null) {
            // 审查 M1：字段缺失/null 一律 400，防止漏传字段被误当成「清空权限」
            throw new IllegalArgumentException("缺少 permissions 字段");
        }
        List<String> permissions = new ArrayList<>();
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                permissions.add(asString(item));
            }
        } else {
            // 非数组（字符串/数字等）一律拒绝，防误传单个 key 被静默清空权限
            throw new IllegalArgumentException("permissions 须为权限点 key 数组");
        }
        String roleName = roleNameOf(key);
        roleStore.setRolePermissions(key, permissions);
        audit(request, AuditService.EVENT_UPDATE, roleName,
                "更新角色权限集：" + roleName + "（" + key + "），共 " + permissions.size() + " 个权限点");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /**
     * 删除自建角色：built_in 拒绝（store）、角色下仍有用户拒绝（store，提示先转移）、
     * 不存在拒绝（store）。删除成功级联清空该角色的权限配置。
     */
    @DeleteMapping("/{key}")
    public Map<String, Object> delete(@PathVariable String key, HttpServletRequest request) {
        String roleName = roleNameOf(key);
        roleStore.deleteRole(key);
        audit(request, AuditService.EVENT_DELETE, roleName,
                "删除角色：" + roleName + "（" + key + "）");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    // ---------- 内部工具 ----------

    /** 审计用角色显示名：角色不存在时回显 key（deleteRole 会抛 IAE，此处仅取名） */
    private String roleNameOf(String key) {
        for (Map<String, Object> role : roleStore.listRoles()) {
            if (key.equals(String.valueOf(role.get("roleKey")))) {
                return String.valueOf(role.get("name"));
            }
        }
        return key;
    }

    /** 记审计（target=角色管理，targetName=角色名，module=角色管理） */
    private void audit(HttpServletRequest request, String event, String targetName, String description) {
        auditService.record(authService.currentUser(request), authService.currentUserName(request),
                AUDIT_TARGET, event, targetName, "角色管理", description);
    }

    /** 取字符串字段并转 String；null 安全 */
    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 去首尾空白；全空白返回 null */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
