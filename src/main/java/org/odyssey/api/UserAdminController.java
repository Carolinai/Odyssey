package org.odyssey.api;

import org.odyssey.security.PasswordHasher;
import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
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
import java.util.regex.Pattern;

/**
 * 用户管理接口（用户体系 Task 4）：
 * - GET  /api/users                    用户列表 {users:[{account,name,role,roleName,jenkinsBound,disabled,createdAt}], roles:[...]}
 * - POST /api/users                    建号 {account, name, password, role}（本地密码账号，jenkinsBound=false）
 * - PUT  /api/users/{account}/password 重置密码 {password}
 * - PUT  /api/users/{account}/role     改派角色 {role}
 * - PUT  /api/users/{account}/disabled 禁用/启用 {disabled}
 *
 * 访问控制口径：整个控制器挂在 /api/users 前缀下，AuthInterceptor 按权限点映射
 * 拦截（users 权限点仅 super_admin 权限集包含），控制器内不做类级重复校验；
 * /api/users/me/permissions 为白名单端点（Task 3），落在本控制器之外互不影响。
 * 自锁防线（防 super_admin 把自己改没）：
 * - role=super_admin 的账号不可改派角色、不可禁用；
 * - 种子超管账号 chouhp 额外按账号名保护（双保险，防历史角色数据异常）。
 * 安全口径：任何响应不携带 password_hash（store.list 本就不含；建号/重置也只回 saved 标记）。
 * 校验失败抛 IllegalArgumentException（全局异常处理器转 400）；写操作记审计
 * （target=用户管理，targetName=账号，module=用户管理）。
 */
@RestController
@RequestMapping("/api/users")
public class UserAdminController {

    /** 账号格式：2-32 位字母/数字/下划线/中划线（Jenkins 自动建号的同名账号不受此限，走登录链路） */
    private static final Pattern ACCOUNT_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{2,32}$");

    /** 密码最小长度（建号与重置共用） */
    private static final int MIN_PASSWORD_LENGTH = 6;

    /** 种子超管账号（Task 1 初始化钩子创建）：禁用保护名单（防自锁双保险） */
    private static final String PROTECTED_ACCOUNT = "chouhp";

    /** 审计操作对象（target）与模块名 */
    private static final String AUDIT_TARGET = "用户管理";

    private final OdysseyUserStore userStore;
    private final RoleStore roleStore;
    private final PasswordHasher passwordHasher;
    private final AuthService authService;
    private final AuditService auditService;

    public UserAdminController(OdysseyUserStore userStore,
                               RoleStore roleStore,
                               PasswordHasher passwordHasher,
                               AuthService authService,
                               AuditService auditService) {
        this.userStore = userStore;
        this.roleStore = roleStore;
        this.passwordHasher = passwordHasher;
        this.authService = authService;
        this.auditService = auditService;
    }

    /**
     * 用户全量列表：含角色 key、角色显示名（roleName）、Jenkins 绑定标记、禁用态、
     * 创建时间；不含 password_hash（store.list 口径）。附带 roles 列表（roleKey/name/
     * builtIn）供前端角色下拉使用（/api/roles 为 Task 5 角色管理页，本页不依赖它）。
     */
    @GetMapping
    public Map<String, Object> list() {
        Map<String, String> roleNames = new LinkedHashMap<>();
        List<Map<String, Object>> roles = new ArrayList<>();
        for (Map<String, Object> role : roleStore.listRoles()) {
            String key = String.valueOf(role.get("roleKey"));
            roleNames.put(key, String.valueOf(role.get("name")));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("roleKey", key);
            item.put("name", role.get("name"));
            item.put("builtIn", role.get("builtIn"));
            roles.add(item);
        }
        List<Map<String, Object>> users = new ArrayList<>();
        for (Map<String, Object> u : userStore.list()) {
            String roleKey = String.valueOf(u.get("roleKey"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("account", u.get("account"));
            item.put("name", u.get("name"));
            item.put("role", roleKey);
            item.put("roleName", roleNames.containsKey(roleKey) ? roleNames.get(roleKey) : roleKey);
            item.put("jenkinsBound", intToBool(u.get("jenkinsBound")));
            item.put("disabled", intToBool(u.get("disabled")));
            item.put("createdAt", u.get("createdAt"));
            users.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("users", users);
        result.put("roles", roles);
        return result;
    }

    /**
     * 建号 {account, name, password, role}：本地密码账号（jenkinsBound=false）。
     * 校验：账号非空且符合格式（2-32 位字母/数字/下划线/中划线）、密码 ≥6 位、
     * 角色必须存在（含 Task 5 自建角色）；重名由 store 抛 IAE「账号已存在」（400）。
     * name 可选，缺省回显账号。允许建 super_admin 角色账号（只会增加管理员，无自锁风险）。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String account = trimToNull(asString(body.get("account")));
        if (account == null) {
            throw new IllegalArgumentException("账号不能为空");
        }
        if (!ACCOUNT_PATTERN.matcher(account).matches()) {
            throw new IllegalArgumentException("账号格式不正确：须为 2-32 位字母、数字、下划线或中划线");
        }
        String password = asString(body.get("password"));
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码长度不能少于 " + MIN_PASSWORD_LENGTH + " 位");
        }
        String role = trimToNull(asString(body.get("role")));
        if (role == null) {
            throw new IllegalArgumentException("角色不能为空");
        }
        if (!roleStore.roleExists(role)) {
            throw new IllegalArgumentException("角色不存在：" + role);
        }
        String name = trimToNull(asString(body.get("name")));
        String displayName = name == null ? account : name;
        userStore.create(account, passwordHasher.hash(password), displayName, role, false);
        audit(request, AuditService.EVENT_CREATE, account,
                "创建用户：" + account + "（" + displayName + "），角色：" + role);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        result.put("account", account);
        return result;
    }

    /**
     * 重置密码 {password}（≥6 位）：管理员重置口径（计划 Q4），BCrypt 重新哈希。
     * 对 Jenkins 绑定账号同样生效——重置后该账号即拥有本地密码，可与 Jenkins 通道并存。
     */
    @PutMapping("/{account}/password")
    public Map<String, Object> resetPassword(@PathVariable String account,
                                             @RequestBody Map<String, Object> body,
                                             HttpServletRequest request) {
        String password = asString(body.get("password"));
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码长度不能少于 " + MIN_PASSWORD_LENGTH + " 位");
        }
        Map<String, Object> target = requireUser(account);
        userStore.updatePassword(account, passwordHasher.hash(password));
        audit(request, AuditService.EVENT_UPDATE, account,
                "重置用户密码：" + account + "（" + displayNameOf(target) + "）");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /**
     * 改派角色 {role}：目标角色必须存在；role=super_admin 的账号禁止改派
     * （防自锁——最后一个超管被降级后用户管理页即永久失守，chouhp 账号名兜底同理）。
     */
    @PutMapping("/{account}/role")
    public Map<String, Object> changeRole(@PathVariable String account,
                                          @RequestBody Map<String, Object> body,
                                          HttpServletRequest request) {
        String role = trimToNull(asString(body.get("role")));
        if (role == null) {
            throw new IllegalArgumentException("角色不能为空");
        }
        if (!roleStore.roleExists(role)) {
            throw new IllegalArgumentException("角色不存在：" + role);
        }
        Map<String, Object> target = requireUser(account);
        String oldRole = strOrNull(target.get("roleKey"));
        if (RoleStore.SUPER_ADMIN.equals(oldRole) || PROTECTED_ACCOUNT.equals(account)) {
            throw new IllegalArgumentException("超级管理员账号的角色不可修改");
        }
        userStore.updateRole(account, role);
        audit(request, AuditService.EVENT_UPDATE, account,
                "角色变更：" + account + "：" + oldRole + " → " + role);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    /**
     * 禁用/启用 {disabled}（true/false）：禁用即时生效（拦截器每请求查禁用态）。
     * 防自锁：role=super_admin 的账号与种子账号 chouhp 不可禁用（启用不受限）。
     */
    @PutMapping("/{account}/disabled")
    public Map<String, Object> setDisabled(@PathVariable String account,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest request) {
        boolean disabled = parseDisabled(body.get("disabled"));
        Map<String, Object> target = requireUser(account);
        String roleKey = strOrNull(target.get("roleKey"));
        if (disabled && (RoleStore.SUPER_ADMIN.equals(roleKey) || PROTECTED_ACCOUNT.equals(account))) {
            throw new IllegalArgumentException("超级管理员账号不可禁用");
        }
        userStore.setDisabled(account, disabled);
        audit(request, AuditService.EVENT_UPDATE, account,
                disabled ? "禁用账号：" + account + "（" + displayNameOf(target) + "）"
                         : "启用账号：" + account);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("saved", true);
        return result;
    }

    // ---------- 内部工具 ----------

    /** 取目标用户（含旧角色等审计上下文）；不存在抛 IAE（400） */
    private Map<String, Object> requireUser(String account) {
        Map<String, Object> user = userStore.findByAccount(account);
        if (user == null) {
            throw new IllegalArgumentException("账号不存在：" + account);
        }
        return user;
    }

    /** 记审计（target=用户管理，targetName=账号，module=用户管理） */
    private void audit(HttpServletRequest request, String event, String targetName, String description) {
        auditService.record(authService.currentUser(request), authService.currentUserName(request),
                AUDIT_TARGET, event, targetName, "用户管理", description);
    }

    /** SQLite 整型标记（0/1）转 boolean */
    private static boolean intToBool(Object value) {
        return value instanceof Number && ((Number) value).intValue() != 0;
    }

    /** 禁用标记解析：布尔或 "true"/"false" 字符串；其余一律 400 */
    private static boolean parseDisabled(Object raw) {
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        String s = asString(raw);
        if ("true".equalsIgnoreCase(s)) {
            return true;
        }
        if ("false".equalsIgnoreCase(s)) {
            return false;
        }
        throw new IllegalArgumentException("禁用标记不能为空（true/false）");
    }

    /** 审计用显示名：name 空时回显账号 */
    private static String displayNameOf(Map<String, Object> user) {
        Object name = user.get("name");
        return name == null || String.valueOf(name).trim().isEmpty()
                ? String.valueOf(user.get("account")) : String.valueOf(name).trim();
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

    /** 库值转非空字符串；null/空白返回 null */
    private static String strOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
