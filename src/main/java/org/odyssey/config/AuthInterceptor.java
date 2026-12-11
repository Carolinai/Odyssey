package org.odyssey.config;

import org.odyssey.security.PermissionRegistry;
import org.odyssey.service.AuthService;
import org.odyssey.service.AuthService.AuthSession;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UrlPathHelper;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;

/**
 * 登录与权限拦截器（用户体系 Task 3 在原登录拦截器上扩展，原 401 语义不变）：
 * 1) 登录校验：令牌 Cookie → 服务端会话，未登录返回 401「未登录或会话已过期」；
 * 2) 禁用拦截：登录态还在但 odyssey_user.disabled=1 → 401「账号已禁用」
 *   （禁用即时生效，不依赖登出）；
 * 3) 权限校验：请求路径经 {@link PermissionRegistry#permissionFor} 映射到权限点时，
 *    会话账号角色的权限集（RoleStore.listPermissionKeys，super_admin 恒全量写死）
 *    不含该权限点 → 403「无权限访问」；未命中映射的端点与白名单
 *   （/api/users/me/permissions）登录即可放行。
 *
 * 403 直接写响应体而不抛异常：@ControllerAdvice 异常处理器管不到拦截器层，
 * 拦截器返回 false 时处理器链根本不会进入控制器，异常无处被捕获。
 *
 * 路径匹配安全口径（审查 C1 修复）：权限/白名单匹配一律用与 MVC 分发一致的
 * 解码规范化路径（UrlPathHelper，防 /api/%63onfig 编码拼写绕过映射）；原始路径
 * 含 ".." 或 ";" 直接 400（先拒再解析，防穿越拼接白名单与矩阵参数差异绕过）。
 * 含 % 的合法编码路径不拒（环境名等中文路径段经 encodeURIComponent 正常存在）。
 *
 * 性能与角色来源口径：每请求按会话账号查一次 odyssey_user（拿 role_key 与禁用态，
 * SQLite 本地毫秒级，可接受）；权限集不做缓存——角色勾选/改派须实时生效。
 * 库中无该账号的存量会话（用户体系上线前的 Jenkins 老 token，计划迁移口径
 * 「存量 Jenkins 会话 token 保持有效」）按 member 兜底：业务面照常可用，
 * 系统面（config/audit 等）403，再次登录即规范化建号。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    /**
     * 与 Spring MVC 分发一致的路径解析器：解码 + 去掉 context-path/servlet path
     * （审查 C1/I1 修复：权限匹配须用分发用的规范化路径，而非原始 requestURI，
     * 否则 /api/%63onfig 在拦截器侧判为未登记、解码后照常进 ConfigController——越权；
     * 同时兼容未来配置 context-path 时 requestURI 带前缀导致映射全失效）。
     */
    private static final UrlPathHelper PATH_HELPER = UrlPathHelper.defaultInstance;

    private final AuthService authService;
    private final OdysseyUserStore userStore;
    private final RoleStore roleStore;

    public AuthInterceptor(AuthService authService, OdysseyUserStore userStore, RoleStore roleStore) {
        this.authService = authService;
        this.userStore = userStore;
        this.roleStore = roleStore;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        // 1) 登录校验（原语义：未登录 401，由前端统一跳转登录页）
        AuthSession session = authService.resolve(request);
        if (session == null) {
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "未登录或会话已过期");
        }

        // 2) 禁用拦截：登录态还在但账号已被禁用（disable 后不踢旧会话也拦得住）
        Map<String, Object> user = userStore.findByAccount(session.getUser());
        if (isDisabled(user)) {
            return reject(response, HttpServletResponse.SC_UNAUTHORIZED, "账号已禁用");
        }

        // 3) 路径安检（先拒再解析）：".."（穿越拼接可把白名单/映射前缀拼出放行路径）
        //    与 ";"（矩阵参数在匹配层被剥离，造成匹配与分发不一致）在本系统合法
        //    API 路径中不存在，原始路径出现即 400，杜绝规范化差异绕过。
        //    注意不整体拒绝含 % 的路径：环境名等中文路径段经 encodeURIComponent
        //    合法存在；编码绕过由第 4 步「用解码后路径匹配」封死（%63onfig 解码后
        //    与明文 /api/config 命中同一映射，放行/拒绝决策与分发一致）。
        String rawPath = request.getRequestURI();
        if (rawPath != null && (rawPath.contains("..") || rawPath.contains(";"))) {
            return reject(response, HttpServletResponse.SC_BAD_REQUEST, "非法请求路径");
        }

        // 4) 匹配用路径：与分发一致的解码路径（含 context-path 剥离）
        String path = PATH_HELPER.getPathWithinApplication(request);

        // 5) 白名单：本人权限查询任何角色登录即可（比 /api/users 前缀更具体，须先判）；
        //    GET /api/menus（侧栏菜单全局配置读取）同样登录即可，写方法仍走权限点校验
        if (PermissionRegistry.isLoginOnly(path, request.getMethod())) {
            return true;
        }

        // 6) 权限校验：未映射到权限点的端点登录即可；命中则查角色权限集
        String permissionKey = PermissionRegistry.permissionFor(path);
        if (permissionKey == null) {
            return true;
        }
        String roleKey = user == null ? RoleStore.MEMBER : strOrNull(user.get("roleKey"));
        if (roleKey == null || !roleStore.listPermissionKeys(roleKey).contains(permissionKey)) {
            return reject(response, HttpServletResponse.SC_FORBIDDEN, "无权限访问");
        }
        return true;
    }

    /**
     * 直接写 JSON 响应体（与 ApiExceptionHandler 的 {"message": "..."} 风格一致）；
     * 返回 false 中断处理器链。
     */
    private boolean reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
        return false;
    }

    /** SQLite 整型标记（0/1）转禁用判断；无用户记录或标记为空视为未禁用 */
    private static boolean isDisabled(Map<String, Object> user) {
        return user != null && user.get("disabled") instanceof Number
                && ((Number) user.get("disabled")).intValue() == 1;
    }

    /** 库值转非空字符串；null/空白返回 null（无角色 = 无任何权限点，一律 403） */
    private static String strOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
