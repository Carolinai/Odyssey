package org.odyssey.api;

import org.odyssey.service.AuthService;
import org.odyssey.service.AuthService.AuthSession;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本人权限查询接口（用户体系 Task 3）：
 * - GET /api/users/me/permissions → {permissions:[权限点key], hasJenkins, role, name}
 *
 * 放行口径：任何角色登录即可访问（AuthInterceptor 白名单，/api/users 前缀的
 * 用户管理权限点不拦它）——前端（Task 6）以 permissions 过滤侧栏菜单、
 * hasJenkins（会话有无 Jenkins 凭据）决定 Jenkins 视图入口显隐。
 * 拦截器已保证进入本方法时必已登录（未登录在拦截层 401），故 resolve 不判空。
 *
 * 用户管理接口本体（列表/建号/改角色/禁用）Task 4 落在 UserAdminController，
 * 受 /api/users 权限点（仅 super_admin）拦截，与本接口互不影响。
 */
@RestController
public class UserSystemController {

    private final AuthService authService;
    private final OdysseyUserStore userStore;
    private final RoleStore roleStore;

    public UserSystemController(AuthService authService, OdysseyUserStore userStore, RoleStore roleStore) {
        this.authService = authService;
        this.userStore = userStore;
        this.roleStore = roleStore;
    }

    /**
     * 当前登录用户的权限快照：
     * - permissions：角色权限集（RoleStore.listPermissionKeys，super_admin 恒全量）；
     * - hasJenkins：会话 credential 是否非空（本地通道登录无 Jenkins 凭据 → false）；
     * - role：账号当前角色 key（库中无记录的存量会话按 member 兜底，与拦截器口径一致）；
     * - name：显示名，库内 name 空时退回会话名，再退回账号（与 currentUserName 口径一致）。
     */
    @GetMapping("/api/users/me/permissions")
    public Map<String, Object> myPermissions(HttpServletRequest request) {
        AuthSession session = authService.resolve(request);
        Map<String, Object> user = userStore.findByAccount(session.getUser());
        String role = user == null || isBlank(user.get("roleKey"))
                ? RoleStore.MEMBER : String.valueOf(user.get("roleKey")).trim();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("permissions", roleStore.listPermissionKeys(role));
        result.put("hasJenkins", session.getCredential() != null);
        result.put("role", role);
        result.put("name", displayName(user, session));
        return result;
    }

    /** 显示名兜底：odyssey_user.name → 会话显示名 → 账号 */
    private static String displayName(Map<String, Object> user, AuthSession session) {
        if (user != null && !isBlank(user.get("name"))) {
            return String.valueOf(user.get("name")).trim();
        }
        if (session.getUserName() != null && !session.getUserName().trim().isEmpty()) {
            return session.getUserName().trim();
        }
        return session.getUser();
    }

    /** 库值是否为 null/空白 */
    private static boolean isBlank(Object value) {
        return value == null || String.valueOf(value).trim().isEmpty();
    }
}
