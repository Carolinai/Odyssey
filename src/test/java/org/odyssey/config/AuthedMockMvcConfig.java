package org.odyssey.config;

import org.odyssey.service.AuthService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.odyssey.store.SessionStore;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.servlet.Filter;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import java.util.Arrays;

/**
 * 测试配置：注册一个过滤器，为没有令牌的请求补上「已登录测试账号」的令牌 Cookie
 * （会话预先写入会话存储）。过滤器先于 {@link AuthInterceptor} 执行，等效于已登录。
 * 供需要登录态的 Controller 测试 @Import；登录接口本身的测试不要引入，
 * 以免默认登录态掩盖 401 分支。
 *
 * 用户体系 Task 3 起拦截器会做角色权限校验：测试账号 tester 惰性建号
 * （首次请求时，此时建表 initializer 已跑完）为 super_admin，
 * 保证既有各 Controller 测试不受权限点收紧影响（既有测试全绿口径）。
 */
@TestConfiguration
public class AuthedMockMvcConfig {

    /** 默认测试账号（与既有测试口径一致） */
    private static final String TEST_ACCOUNT = "tester";

    @Bean
    public Filter authCookieFilter(SessionStore sessionStore, OdysseyUserStore userStore) {
        // 预置测试账号会话，令牌随机生成后经 Cookie 注入各请求
        final String token = sessionStore.create(TEST_ACCOUNT, "测试用户", "test-token");
        return (req, res, chain) -> {
            ensureTestUser(userStore);
            HttpServletRequest request = (HttpServletRequest) req;
            Cookie[] cookies = request.getCookies();
            boolean hasToken = cookies != null && Arrays.stream(cookies)
                    .anyMatch(c -> AuthService.TOKEN_COOKIE.equals(c.getName()));
            if (hasToken) {
                chain.doFilter(req, res);
                return;
            }
            Cookie tokenCookie = new Cookie(AuthService.TOKEN_COOKIE, token);
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override
                public Cookie[] getCookies() {
                    Cookie[] original = super.getCookies();
                    Cookie[] merged = new Cookie[(original == null ? 0 : original.length) + 1];
                    if (original != null) {
                        System.arraycopy(original, 0, merged, 0, original.length);
                    }
                    merged[merged.length - 1] = tokenCookie;
                    return merged;
                }
            }, res);
        };
    }

    /** 惰性补建测试账号（幂等）：建号须在 role 表就绪后，故不能放在 Bean 创建期 */
    private static void ensureTestUser(OdysseyUserStore userStore) {
        if (userStore.findByAccount(TEST_ACCOUNT) != null) {
            return;
        }
        try {
            // super_admin：既有 Controller 测试覆盖 config/group-management 等系统面端点
            userStore.create(TEST_ACCOUNT, null, "测试用户", RoleStore.SUPER_ADMIN, false);
        } catch (IllegalArgumentException ignored) {
            // 并发兜底：账号已被（上一请求）建出，忽略
        }
    }
}
