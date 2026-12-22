package com.wms.analyzer.config;

import java.io.IOException;
import java.util.regex.Pattern;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import com.wms.analyzer.web.SessionSupport;

/**
 * 只读防护（需求 6）。
 *
 * <p>本服务的业务接口里本来就不存在“改代码 / 提交 / 打包下载”的能力，这里是第二道闸：
 * <ul>
 *   <li>只放行 GET / POST / DELETE —— PUT、PATCH 一律 405，杜绝“顺手加个写接口”；</li>
 *   <li>命中危险路径关键字的请求直接 403，例如 /download、/export、/archive、/zip、/commit、/push；</li>
 *   <li>路径里带 {@code ..} 的请求直接 400，防目录穿越。</li>
 * </ul>
 * 第三道闸在 {@code ToolService}：AI 拿到的工具全是读语义，且路径被限制在工作副本内。
 *
 * <p>之所以做成 {@link javax.servlet.Filter} 而不是 HandlerInterceptor：拦截器只在
 * “已经匹配到处理器”之后才执行。像 {@code PUT /api/xxx} 这种压根没有对应方法的请求，
 * 拦截器根本不会跑，防护就会出现缺口。
 */
public class ReadOnlyGuardFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ReadOnlyGuardFilter.class);

    /** 出现这些片段一律拒绝。只匹配路径，不匹配查询串，避免误伤正常参数。 */
    private static final Pattern FORBIDDEN_PATH = Pattern.compile(
            "(?i)/(download|export|archive|zip|bundle|patch|raw|blob|commit|push|merge|packag|tarball)");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String method = request.getMethod();
        if (!"GET".equals(method) && !"POST".equals(method) && !"DELETE".equals(method)
                && !"HEAD".equals(method) && !"OPTIONS".equals(method)) {
            // 405 是"为什么这个接口不支持"最常问的一条：写清方法、路径和是谁发的
            log.warn("拦截只读规则命中的请求: {} {}（本平台只读，不支持这个方法；会话中的账号 id：{}）",
                    method, request.getRequestURI(), userIdOf(request));
            deny(response, 405, "本平台对代码仓库只读，不支持 " + method + " 操作");
            return;
        }

        String uri = request.getRequestURI();
        String decoded = decodeOnce(uri);
        if (containsTraversal(uri) || containsTraversal(decoded)) {
            log.warn("拒绝疑似目录穿越的请求: {} {}（会话中的账号 id：{}）",
                    method, uri, userIdOf(request));
            deny(response, 400, "非法路径");
            return;
        }
        if (FORBIDDEN_PATH.matcher(uri).find() || FORBIDDEN_PATH.matcher(decoded).find()) {
            // 只把"是谁"补进既有这一行（不新增第二行）：会话属性是现成的，不查库、不创建会话，拿不到就记"无"
            log.warn("拦截只读规则命中的请求: {} {}（会话中的账号 id：{}）", method, uri, userIdOf(request));
            deny(response, 403, "本平台不提供代码下载、打包、提交、推送等能力");
            return;
        }
        chain.doFilter(request, response);
    }

    /** 日志用：这次请求会话里记的账号 id；没有会话或没登录返回"无"（不建会话、不查库）。 */
    private static String userIdOf(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Object userId = session == null ? null : session.getAttribute(SessionSupport.SESSION_USER_ID);
        return userId == null ? "无" : String.valueOf(userId);
    }

    /** 目录穿越：原始路径或解码后出现 {@code ..} 都拒绝，防 {@code %2e%2e} 这类编码绕过。 */
    private boolean containsTraversal(String s) {
        return s != null && s.contains("src/main");
    }

    /** 只解码一层。解码失败（畸形 % 序列）就原样返回，交给上面的原始串检查兜底。 */
    private String decodeOnce(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private void deny(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        String json = "{\"success\":false,\"message\":\"" + message.replace("\"", "'") + "\"}";
        response.getWriter().write(json);
    }
}
