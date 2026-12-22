package com.wms.analyzer.config;

import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.service.PresenceService;
import com.wms.analyzer.web.SessionSupport;

/**
 * Web 层配置：只读过滤器、登录校验、改密闸门、管理员闸门、分析线程池。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WebConfig.class);

    private final AppUserRepository userRepository;
    private final SessionSupport sessionSupport;
    private final PresenceService presenceService;

    public WebConfig(AppUserRepository userRepository, SessionSupport sessionSupport,
                     PresenceService presenceService) {
        this.userRepository = userRepository;
        this.sessionSupport = sessionSupport;
        this.presenceService = presenceService;
    }

    /**
     * 只读防护放在最前面，任何请求（包括根本没匹配到接口的请求）都要先过这一关。
     */
    @Bean
    public FilterRegistrationBean<ReadOnlyGuardFilter> readOnlyGuardFilter() {
        FilterRegistrationBean<ReadOnlyGuardFilter> bean = new FilterRegistrationBean<ReadOnlyGuardFilter>();
        bean.setFilter(new ReadOnlyGuardFilter());
        bean.addUrlPatterns("/*");
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        bean.setName("readOnlyGuardFilter");
        return bean;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // ⓪ 顺手记一笔"这个账号还在线"（「在线用户」页的数据来源）。
        //    **只读会话属性、不查库、永远放行**，所以放在最前面也不会改变任何请求的结局；
        //    下面几道闸拒绝掉的请求同样算一次活动 —— 人确实在点，只是点了个他没权限的东西。
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    Object id = session.getAttribute(SessionSupport.SESSION_USER_ID);
                    if (id != null) {
                        presenceService.touch(((Number) id).longValue(), session.getId(),
                                session.getCreationTime(), request.getRemoteAddr(), projectIdOf(session));
                    }
                }
                return true;
            }
        }).addPathPatterns("/api/**").order(-1);

        // ① 必须登录
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws IOException {
                HttpSession session = request.getSession(false);
                if (session != null && session.getAttribute(SessionSupport.SESSION_USER_ID) != null) {
                    return true;
                }
                // 这个 401 是直接写响应的，不经过 GlobalExceptionHandler，所以在这里留一行：
                // 能直接回答"哪个接口、从哪个 IP、因为没登录被拒"
                log.warn("拒绝 {} {}：接口要求登录，但会话里没有账号，来源 IP {}",
                        request.getMethod(), request.getRequestURI(), request.getRemoteAddr());
                deny(response, 401, "尚未登录", "NOT_LOGGED_IN");
                return false;
            }
        }).addPathPatterns("/api/**")
          .excludePathPatterns("/api/auth/login", "/api/auth/logout", "/api/auth/me")
          .order(0);

        // ② 拿到的是初始口令就必须先改密码，否则什么都干不了（前端据此切到改密页）
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws IOException {
                HttpSession session = request.getSession(false);
                if (session == null) {
                    return true;
                }
                Object id = session.getAttribute(SessionSupport.SESSION_USER_ID);
                if (id == null) {
                    return true;
                }
                AppUser user = userRepository.findById(((Number) id).longValue()).orElse(null);
                if (user == null || !Boolean.TRUE.equals(user.getMustChangePassword())) {
                    return true;
                }
                String uri = request.getRequestURI();
                if (uri.startsWith("/api/account/password") || uri.startsWith("/api/auth/me")
                        || uri.startsWith("/api/auth/logout") || uri.startsWith("/api/auth/login")) {
                    return true;
                }
                // 强制改密的 403 同样不过 GlobalExceptionHandler，这里留一行：谁、访问什么、为什么被拒
                log.warn("拒绝 {} {}：账号 {}（ID {}）仍持有初始口令，改密前只能访问改密相关接口，来源 IP {}",
                        request.getMethod(), uri, user.getUsername(), id, request.getRemoteAddr());
                deny(response, 403, "请先修改初始密码", "MUST_CHANGE_PASSWORD");
                return false;
            }
        }).addPathPatterns("/api/**").order(1);

        // ③ 管理接口只有系统管理员能进（控制器里还会再判一次，这里是兜底）
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws IOException {
                // 先只读地看一眼会话里的账号 id：sessionSupport.current() 遇到已停用的账号会把会话作废，
                // 之后再问就只剩 null，"从没登录"和"账号已被停用"就分不开了
                Object sessionUserId = peekUserId(request);
                AppUser user = sessionSupport.current(request);
                if (user != null && sessionSupport.isSystemAdmin(user)) {
                    return true;
                }
                log.warn("拒绝 {} {}：该操作只有系统管理员可以执行，当前账号 {}（ID {}），会话中的账号 id：{}，来源 IP {}",
                        request.getMethod(), request.getRequestURI(),
                        user == null ? "未登录或账号已停用" : user.getUsername(),
                        user == null ? "-" : user.getId(),
                        sessionUserId == null ? "无" : sessionUserId,
                        request.getRemoteAddr());
                deny(response, 403, "该操作只有系统管理员可以执行", "FORBIDDEN");
                return false;
            }
        }).addPathPatterns("/api/admin/**").order(2);
    }

    /** 只读地看一眼会话里记的账号 id：拒绝日志要能区分"从没登录"和"账号已被停用/删除"。 */
    private static Object peekUserId(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : session.getAttribute(SessionSupport.SESSION_USER_ID);
    }

    /** 会话里选定的项目 id（只读，不做任何校验 —— 在线台账只拿它显示"在哪个项目"，不据此放行）。 */
    private static Long projectIdOf(HttpSession session) {
        Object id = session == null ? null : session.getAttribute(SessionSupport.SESSION_PROJECT_ID);
        return id instanceof Number ? Long.valueOf(((Number) id).longValue()) : null;
    }

    private void deny(HttpServletResponse response, int status, String message, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"success\":false,\"message\":\"" + message + "\",\"code\":\"" + code + "\"}");
    }

    /**
     * 分析任务线程池。
     *
     * <p>每个分析任务绝大部分时间都在等模型返回，真正占用 CPU 的只有代码检索，所以线程可以给多一些：
     * 同一个项目现在支持多人并行提问（见 WorkspaceService 的锁说明），并行度直接由这里的线程数决定。
     *
     * <p>注意 {@code ThreadPoolTaskExecutor} 的扩容顺序是"先塞队列、队列满了才扩到 maxPoolSize"：
     * 队列给 200 就等于永远只有 core 个线程在跑（这里曾经是 core=4 / queue=200，实际并发只有 4，
     * 第 5 个人静静排队且界面完全看不出来）。所以队列要小、max 要够大。
     *
     * <p>真的塞满时用 {@code AbortPolicy} 明确拒绝，由 AskController 给页面推一条"人太多"的提示 ——
     * 不要用 CallerRunsPolicy：那会让 Tomcat 请求线程同步跑完整个分析，SSE 流会直接坏掉。
     */
    @Bean("analysisExecutor")
    public Executor analysisExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(32);
        executor.setQueueCapacity(32);
        executor.setKeepAliveSeconds(120);
        executor.setThreadNamePrefix("analysis-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
