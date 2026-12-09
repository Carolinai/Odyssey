package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.service.AccountService;
import com.wms.analyzer.service.PresenceService;
import com.wms.analyzer.util.PasswordUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 登录 / 注销 / 当前身份 / 切换项目。
 *
 * <p>流程：用户名 + 口令登录 → 首次登录（管理员给的是初始口令）必须先改口令 →
 * 选择要进入的项目 → 之后所有提问都发生在该项目下。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AppProperties props;
    private final AccountService accountService;
    private final SessionSupport sessionSupport;
    private final PresenceService presenceService;

    public AuthController(AppProperties props, AccountService accountService, SessionSupport sessionSupport,
                          PresenceService presenceService) {
        this.props = props;
        this.accountService = accountService;
        this.sessionSupport = sessionSupport;
        this.presenceService = presenceService;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String username = TextUtil.trimToNull(body.get("username"));
        String password = body.get("password");
        if (username == null) {
            throw new IllegalArgumentException("请输入登录名");
        }
        if (TextUtil.isBlank(password)) {
            throw new IllegalArgumentException("请输入密码");
        }
        // 可选的总口令：配置了才有这一关，用于限制「谁能访问这套系统」
        String required = TextUtil.trimToNull(props.getSecurity().getAccessCode());
        if (required != null && !required.equals(TextUtil.trimToNull(body.get("accessCode")))) {
            throw new IllegalArgumentException("访问口令不正确");
        }

        AppUser user = accountService.findByUsername(username);
        // 账号不存在与口令错误返回同一句话，避免被用来枚举账号；
        // 但对日志要分开 —— 排查"为什么登不上"时，这两种原因是完全不同的两件事。
        // 拆成两个 if 只为区分日志原因，语义与原来的合并写法完全等价（matches 仍只在账号存在时才调用，
        // 也不会因此多查一次库）；口令本身任何时候都不进日志，只记"校验失败"。
        if (user == null) {
            log.warn("登录失败：账号 {}（来源 IP {}）原因：账号不存在", accountLabel(username), clientIp(request));
            throw new IllegalArgumentException("登录名或密码不正确");
        }
        if (!PasswordUtil.matches(password, user.getPasswordHash())) {
            log.warn("登录失败：账号 {}（来源 IP {}）原因：口令校验失败", accountLabel(username), clientIp(request));
            throw new IllegalArgumentException("登录名或密码不正确");
        }
        if (Boolean.FALSE.equals(user.getEnabled())) {
            log.warn("登录失败：账号 {}（来源 IP {}）原因：账号已停用", accountLabel(username), clientIp(request));
            throw new IllegalArgumentException("该账号已被停用，请联系系统管理员");
        }
        user = accountService.recordLogin(user);

        HttpSession session = request.getSession(true);
        session.setAttribute(SessionSupport.SESSION_USER_ID, user.getId());
        session.removeAttribute(SessionSupport.SESSION_PROJECT_ID);
        log.info("登录成功：账号 {}（ID {}，来源 IP {}），累计登录 {} 次",
                accountLabel(user.getUsername()), user.getId(), clientIp(request), user.getLoginCount());
        if (Boolean.TRUE.equals(user.getMustChangePassword())) {
            log.info("首次强制改密：账号 {}（ID {}）仍持有初始口令，改密前只能访问改密相关接口",
                    accountLabel(user.getUsername()), user.getId());
        }

        // 只绑定了一个项目就自动进去，省一次点击；绑了多个才让用户选
        List<BizProject> projects = accountService.projectsOf(user);
        if (projects.size() == 1) {
            sessionSupport.selectProject(session, projects.get(0).getId());
        }
        return describe(user, request);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        // 先取一次身份：会话一旦 invalidate 就再也认不出是谁退出的了
        AppUser user = sessionSupport.current(request);
        HttpSession session = request.getSession(false);
        if (session != null) {
            // 先清在线台账再作废会话：invalidate 之后就取不到会话号了
            presenceService.signedOut(user == null ? null : user.getId(), session.getId());
            session.invalidate();
        }
        log.info("退出登录：账号 {}（ID {}，来源 IP {}）",
                user == null ? "未登录" : accountLabel(user.getUsername()),
                user == null ? "-" : user.getId(), clientIp(request));
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    @RequestMapping("/me")
    public Map<String, Object> me(HttpServletRequest request,
                                  @RequestParam(value = "ping", required = false) String ping) {
        if (ping != null) {
            // 心跳分支（页面每 45 秒一次，见 PresenceService）：只回答"还在不在登录态"，一次库都不查。
            // 回 200 + loggedIn 而不是 401：这不是"被拒"，是页面在问"我还在吗"，由页面自己决定去留。
            HttpSession session = request.getSession(false);
            Object id = session == null ? null : session.getAttribute(SessionSupport.SESSION_USER_ID);
            Map<String, Object> pong = new LinkedHashMap<String, Object>();
            pong.put("loggedIn", id != null ? Boolean.TRUE : Boolean.FALSE);
            pong.put("ping", Boolean.TRUE);
            return pong;
        }
        AppUser user = sessionSupport.current(request);
        if (user == null) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("loggedIn", Boolean.FALSE);
            m.put("needAccessCode", TextUtil.trimToNull(props.getSecurity().getAccessCode()) != null);
            return m;
        }
        return describe(user, request);
    }

    /** 切换当前项目：必须是被绑定的项目（系统管理员可选任意项目）。 */
    @PostMapping("/project")
    public Map<String, Object> switchProject(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        Object raw = body == null ? null : body.get("projectId");
        if (raw == null) {
            throw new IllegalArgumentException("请选择项目");
        }
        Long projectId = Long.valueOf(String.valueOf(raw));
        if (!accountService.canEnter(user, projectId)) {
            log.warn("切换项目被拒：账号 {}（ID {}）没有被绑定到项目 ID {}，来源 IP {}",
                    accountLabel(user.getUsername()), user.getId(), projectId, clientIp(request));
            throw new SessionSupport.ForbiddenException("你没有被绑定到这个项目，请联系系统管理员");
        }
        sessionSupport.selectProject(request.getSession(true), projectId);
        return describe(user, request);
    }

    // ------------------------------------------------------------ 视图

    private Map<String, Object> describe(AppUser user, HttpServletRequest request) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("loggedIn", Boolean.TRUE);
        m.put("username", user.getUsername());
        m.put("displayName", user.getDisplayName());
        m.put("mustChangePassword", Boolean.TRUE.equals(user.getMustChangePassword()));
        m.put("isAdmin", accountService.isSystemAdmin(user.getId()));
        m.put("isProjectManager", accountService.isProjectManager(user.getId()));
        m.put("loginCount", user.getLoginCount());

        List<Map<String, Object>> roles = new ArrayList<Map<String, Object>>();
        for (Role r : accountService.rolesOf(user.getId())) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("code", r.getCode());
            item.put("name", r.getName());
            roles.add(item);
        }
        m.put("roles", roles);

        List<Map<String, Object>> projects = new ArrayList<Map<String, Object>>();
        for (BizProject p : accountService.projectsOf(user)) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", p.getId());
            item.put("projectKey", p.getProjectKey());
            item.put("displayName", p.getDisplayName());
            projects.add(item);
        }
        m.put("projects", projects);

        BizProject current = sessionSupport.currentProject(request);
        if (current != null) {
            Map<String, Object> cp = new LinkedHashMap<String, Object>();
            cp.put("id", current.getId());
            cp.put("projectKey", current.getProjectKey());
            cp.put("displayName", current.getDisplayName());
            m.put("currentProject", cp);
        }
        return m;
    }

    /** 来源 IP：本平台没有接代理头解析，直接取远端地址（前面若有反向代理，这里记的是代理地址）。 */
    private static String clientIp(HttpServletRequest request) {
        return request == null ? "-" : request.getRemoteAddr();
    }

    /** 账号名可能来自未登录的请求体（没登录也能提），日志里压成一行并限长，避免刷屏或伪造日志行。 */
    private static String accountLabel(String username) {
        if (username == null) {
            return "-";
        }
        String one = username.replaceAll("\\s+", " ").trim();
        return one.length() <= 64 ? one : one.substring(0, 64) + "…";
    }
}
