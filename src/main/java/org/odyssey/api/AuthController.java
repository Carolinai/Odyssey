package org.odyssey.api;

import org.odyssey.security.PasswordHasher;
import org.odyssey.service.AuthService;
import org.odyssey.service.JenkinsService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 登录接口（用户体系 Task 2 起双通道）：
 * - mode=jenkins 或缺省（兼容未更新的旧前端）：Jenkins 账号校验身份，成功后自动
 *   upsert 本地账号（无此账号→建号 role=member/jenkins_bound=1/password_hash=NULL；
 *   已有账号→OdysseyUserStore.verifyAndUpdateLogin 只同步显示名与绑定标记，不改角色
 *   不碰密码；本地账号 disabled=1 抛异常转 401「账号已禁用」）；
 * - mode=local：odyssey_user 本地密码 BCrypt 校验（password_hash=NULL 表示不可本地登录）。
 * 登录成功签发长期令牌 Cookie，会话记录持久化在服务端会话文件（重启不丢）；
 * Jenkins 通道会话存 Jenkins 凭据，本地通道会话 credential=null（无 Jenkins 凭据）。
 * 响应附 jenkinsBound 与 role，前端（Task 6）据此决定提示语与菜单过滤。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    /** 令牌 Cookie 有效期：内部工具，约 10 年（实际等于不过期，注销时主动清除） */
    private static final Duration COOKIE_MAX_AGE = Duration.ofDays(3650);

    /** 本地登录通道标识（请求 body.mode） */
    private static final String MODE_LOCAL = "local";

    private final JenkinsService jenkinsService;
    private final AuthService authService;
    private final OdysseyUserStore userStore;
    private final PasswordHasher passwordHasher;

    public AuthController(JenkinsService jenkinsService, AuthService authService,
                          OdysseyUserStore userStore, PasswordHasher passwordHasher) {
        this.jenkinsService = jenkinsService;
        this.authService = authService;
        this.userStore = userStore;
        this.passwordHasher = passwordHasher;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body) {
        String username = body.get("username") == null ? "" : body.get("username").trim();
        String credential = body.get("credential") == null ? "" : body.get("credential").trim();
        if (username.isEmpty() || credential.isEmpty()) {
            return body(HttpStatus.BAD_REQUEST, "请填写账号和密码/Token");
        }

        // mode 可选：缺省/其他值一律走 Jenkins 通道（兼容现有前端，login.js 更新前零破坏）；
        // 仅显式 mode=local 走本地密码校验
        String mode = body.get("mode") == null ? "" : body.get("mode").trim();
        if (MODE_LOCAL.equals(mode)) {
            return localLogin(username, credential);
        }
        return jenkinsLogin(username, credential);
    }

    /**
     * 本地通道：odyssey_user 密码校验。口径（照计划 Task 2）：
     * 账号不存在→401「账号或密码错误」；disabled=1→401「账号已禁用」；
     * password_hash=NULL 或 BCrypt 校验不过→401「账号或密码错误」；
     * 通过→token 签发（会话 credential=null），响应附 jenkinsBound（取 odyssey_user 标记）与 role。
     */
    private ResponseEntity<?> localLogin(String username, String credential) {
        Map<String, Object> user = userStore.findByAccount(username);
        if (user == null) {
            return body(HttpStatus.UNAUTHORIZED, "账号或密码错误");
        }
        if (isFlagOn(user.get("disabled"))) {
            return body(HttpStatus.UNAUTHORIZED, "账号已禁用");
        }
        if (!passwordHasher.verify(credential, (String) user.get("passwordHash"))) {
            return body(HttpStatus.UNAUTHORIZED, "账号或密码错误");
        }
        boolean jenkinsBound = isFlagOn(user.get("jenkinsBound"));
        String name = displayName(user.get("name"), username);
        String token = authService.create(username, name, null, jenkinsBound);
        return loginResponse(token, username, name, jenkinsBound, (String) user.get("roleKey"));
    }

    /**
     * Jenkins 通道（原流程 + 自动建号）：authenticate 成功后 upsert 本地账号，
     * 再按原机制签发令牌（会话存 Jenkins 凭据，jenkinsBound=true）。
     */
    private ResponseEntity<?> jenkinsLogin(String username, String credential) {
        String displayName;
        try {
            displayName = jenkinsService.authenticate(username, credential);
        } catch (IllegalStateException e) {
            log.warn("Jenkins 登录校验失败：{}", e.getMessage());
            return body(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
        if (displayName == null) {
            return body(HttpStatus.UNAUTHORIZED, "Jenkins 账号或凭据错误");
        }

        // 认证成功后同步本地账号；返回 null 表示本地账号已禁用（拒绝登录）
        String role = upsertJenkinsAccount(username, displayName);
        if (role == null) {
            return body(HttpStatus.UNAUTHORIZED, "账号已禁用");
        }

        String token = authService.create(username, displayName, credential, true);
        return loginResponse(token, username, displayName, true, role);
    }

    /**
     * Jenkins 认证成功后同步本地账号（计划口径「Jenkins 自动建号」）：
     * - 无此账号 → OdysseyUserStore.create(password_hash=NULL, role=member, jenkins_bound=1)；
     * - 已有账号 → verifyAndUpdateLogin 只同步显示名与绑定标记（不改角色、不碰密码），
     *   disabled=1 抛 IAE，此处转 null 由调用方拒绝登录。
     * 返回该账号的角色 key（新号恒 member，老号保持原角色不动）。
     */
    private String upsertJenkinsAccount(String username, String displayName) {
        Map<String, Object> existing = userStore.findByAccount(username);
        if (existing == null) {
            userStore.create(username, null, displayName, RoleStore.MEMBER, true);
            return RoleStore.MEMBER;
        }
        try {
            userStore.verifyAndUpdateLogin(username, displayName);
        } catch (IllegalArgumentException e) {
            log.warn("Jenkins 登录被拒（账号 {}）：{}", username, e.getMessage());
            return null;
        }
        return (String) existing.get("roleKey");
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest request) {
        authService.logout(request); // 删除服务端会话
        // 同时让浏览器端的令牌 Cookie 失效
        ResponseCookie expired = ResponseCookie.from(AuthService.TOKEN_COOKIE, "")
                .httpOnly(true).path("/").maxAge(0).build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expired.toString())
                .body(Collections.emptyMap());
    }

    /**
     * 当前登录用户：user=账号，name=显示名（中文姓名）；未登录时均为 null（本接口不做登录拦截）。
     * 身份来源动态化（生产改造 ②）：identitySource = jenkins（会话带 Jenkins 凭据，即会话经
     * Jenkins 认证）或 local（本地账号登录）；jenkinsBound = 账号是否 Jenkins 同源绑定
     * （取会话快照——登录时从 odyssey_user.jenkins_bound 写入并随会话持久化）；未登录时为 null。
     */
    @GetMapping("/me")
    public ResponseEntity<?> me(HttpServletRequest request) {
        Map<String, Object> result = new HashMap<>();
        AuthService.AuthSession session = authService.resolve(request);
        result.put("user", session == null ? null : session.getUser());
        result.put("name", authService.currentUserName(request));
        result.put("identitySource", session == null ? null
                : (session.getCredential() != null ? "jenkins" : "local"));
        result.put("jenkinsBound", session == null ? null : session.isJenkinsBound());
        return ResponseEntity.ok(result);
    }

    /** 登录成功统一响应：user/name/jenkinsBound/role + 令牌 Cookie */
    private static ResponseEntity<Map<String, Object>> loginResponse(String token, String user,
                                                                     String name, boolean jenkinsBound,
                                                                     String role) {
        ResponseCookie cookie = loginCookie(token);
        Map<String, Object> result = new HashMap<>();
        result.put("user", user);
        result.put("name", name);
        result.put("jenkinsBound", jenkinsBound);
        result.put("role", role);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(result);
    }

    private static ResponseCookie loginCookie(String token) {
        return ResponseCookie.from(AuthService.TOKEN_COOKIE, token)
                .httpOnly(true).path("/").maxAge(COOKIE_MAX_AGE).build();
    }

    /** SQLite 整型标记（0/1）转布尔；null 视为关 */
    private static boolean isFlagOn(Object flag) {
        return flag instanceof Number && ((Number) flag).intValue() == 1;
    }

    /** 显示名兜底：库内 name 空/空白时回显账号（与 currentUserName 口径一致） */
    private static String displayName(Object name, String fallback) {
        String n = name == null ? "" : String.valueOf(name).trim();
        return n.isEmpty() ? fallback : n;
    }

    private static ResponseEntity<Map<String, String>> body(HttpStatus status, String message) {
        Map<String, String> map = new HashMap<>();
        map.put("message", message);
        return ResponseEntity.status(status).body(map);
    }
}
