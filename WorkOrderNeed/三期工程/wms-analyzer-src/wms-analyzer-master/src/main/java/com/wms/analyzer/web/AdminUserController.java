package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.service.AccountService;
import com.wms.analyzer.service.ExtractionWatch;

/**
 * 用户管理（仅系统管理员）。
 *
 * <p>新建用户时由平台下发初始密码，并强制本人首次登录改掉；管理员只能「重置」，
 * 看不到也改不了别人自定义的密码 —— 库里只有散列，谁都拿不到原文。
 */
@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private static final Logger log = LoggerFactory.getLogger(AdminUserController.class);

    private final AppUserRepository userRepository;
    private final AccountService accountService;
    private final SessionSupport sessionSupport;
    private final ExtractionWatch extractionWatch;

    public AdminUserController(AppUserRepository userRepository,
                               AccountService accountService,
                               SessionSupport sessionSupport,
                               ExtractionWatch extractionWatch) {
        this.userRepository = userRepository;
        this.accountService = accountService;
        this.sessionSupport = sessionSupport;
        this.extractionWatch = extractionWatch;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (AppUser u : userRepository.findAllByOrderByIdAsc()) {
            out.add(describe(u));
        }
        return out;
    }

    /** 新增用户：初始密码由配置决定（默认 123456），首次登录必须修改。 */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        AppUser user = accountService.createUser(WebParams.str(body, "username"), WebParams.str(body, "displayName"));
        accountService.setRoles(user.getId(), WebParams.longList(body, "roleIds"));
        accountService.setProjects(user.getId(), WebParams.longList(body, "projectIds"));
        Map<String, Object> out = describe(user);
        out.put("warning", "初始密码是 " + accountService.initialPassword()
                + "，该账号首次登录时会被要求立即修改。");
        // 角色与项目直接取 describe() 那份结果（响应本来就要查一遍），日志不再多查一次库。
        // 初始密码一律不记：明文、掩码、长度都不写。
        List<String> boundProjects = projectLabelsIn(out);
        log.info("管理员 {}「{}」新建用户：id={} 登录名={} 显示名={} 启用={}；初始角色：{}；绑定项目 {} 个：{}；初始密码按配置下发",
                admin.getId(), admin.getUsername(), user.getId(), user.getUsername(), user.getDisplayName(),
                user.getEnabled(), joinLabels(roleCodesIn(out)), boundProjects.size(), joinLabels(boundProjects));
        return out;
    }

    @PostMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍旧值，只为日志能写出"从什么变成什么"；账号不存在时这里与 updateProfile 内部
        // 抛的是同一个 IllegalArgumentException("用户不存在")，所以行为不变。
        AppUser before = requireUser(id);
        String oldDisplayName = before.getDisplayName();
        Boolean oldEnabled = before.getEnabled();
        AppUser user = accountService.updateProfile(id, WebParams.str(body, "displayName"),
                WebParams.bool(body, "enabled"));
        // 只记真正变了的部分：前端每次保存都会把整份表单提交上来
        if (!Objects.equals(oldDisplayName, user.getDisplayName())) {
            log.info("管理员 {}「{}」把用户 {}「{}」的显示名从「{}」改为「{}」",
                    admin.getId(), admin.getUsername(), user.getId(), user.getUsername(),
                    oldDisplayName, user.getDisplayName());
        }
        if (!Objects.equals(oldEnabled, user.getEnabled())) {
            log.info("管理员 {}「{}」{}账号 {}「{}」（启用状态 {} -> {}）",
                    admin.getId(), admin.getUsername(),
                    Boolean.TRUE.equals(user.getEnabled()) ? "启用" : "停用",
                    user.getId(), user.getUsername(), oldEnabled, user.getEnabled());
        }
        return describe(user);
    }

    @PostMapping("/{id}/roles")
    public Map<String, Object> setRoles(@PathVariable Long id,
                                        @RequestBody Map<String, Object> body,
                                        HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍旧角色，只为日志能写出前后差集（读不影响 setRoles 的行为）
        Set<String> oldRoles = accountService.roleCodesOf(id);
        accountService.setRoles(id, WebParams.longList(body, "roleIds"));
        AppUser user = requireUser(id);
        Map<String, Object> out = describe(user);
        // 角色没变就不记：这一页保存时前端是整表提交，不变也会提交一次
        if (!oldRoles.equals(roleCodesIn(out))) {
            log.info("管理员 {}「{}」把用户 {}「{}」的角色从 {} 改为 {}",
                    admin.getId(), admin.getUsername(), user.getId(), user.getUsername(),
                    joinLabels(oldRoles), joinLabels(roleCodesIn(out)));
        }
        return out;
    }

    @PostMapping("/{id}/projects")
    public Map<String, Object> setProjects(@PathVariable Long id,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍旧绑定，只为日志能写出前后差集（读不影响 setProjects 的行为）
        Set<Long> oldProjectIds = new LinkedHashSet<Long>(accountService.projectIdsOf(id));
        accountService.setProjects(id, WebParams.longList(body, "projectIds"));
        AppUser user = requireUser(id);
        Map<String, Object> out = describe(user);
        Set<Long> newProjectIds = new LinkedHashSet<Long>(projectIdsIn(out));
        // 绑定没变就不记：同样是整表提交，不变也会提交一次
        if (!oldProjectIds.equals(newProjectIds)) {
            log.info("管理员 {}「{}」把用户 {}「{}」的项目绑定从 {} 改为 {}（绑定后为 {}）",
                    admin.getId(), admin.getUsername(), user.getId(), user.getUsername(),
                    joinLabels(oldProjectIds), joinLabels(newProjectIds), joinLabels(projectLabelsIn(out)));
        }
        return out;
    }

    /** 重置为初始密码，并要求本人下次登录先改掉。 */
    @PostMapping("/{id}/password")
    public Map<String, Object> resetPassword(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍只为日志能写出"对谁做的"（账号不存在时两处抛的是同一个 IllegalArgumentException）
        AppUser target = requireUser(id);
        accountService.resetPassword(id);
        // 口令与散列一律不进日志：明文、掩码、长度都不写，只说"已重置为初始密码"
        log.info("管理员 {}「{}」把账号 {}「{}」的密码重置为初始密码",
                admin.getId(), admin.getUsername(), target.getId(), target.getUsername());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("message", "已把该账号重置为初始密码 " + accountService.initialPassword() + "，本人下次登录需先修改");
        return m;
    }

    /**
     * 解除「代码防套取」对该账号的提问暂停（熔断）。
     *
     * <p>熔断状态在内存里，到点会自己恢复，重启服务也等于全员解除；
     * 这个接口是给"正常排查被误判"的情况用的即时出口，仅系统管理员可用。
     */
    @PostMapping("/{id}/release-ask-block")
    public Map<String, Object> releaseAskBlock(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        AppUser user = requireUser(id);
        boolean released = extractionWatch.unblock(id);
        // ExtractionWatch 自己也会记一行"已解除"，但那里没有操作者；这行补上"是谁点的"。
        log.info("管理员 {}「{}」请求解除账号 {}「{}」的提问暂停：{}",
                admin.getId(), admin.getUsername(), user.getId(), user.getUsername(),
                released ? "已解除（原处于熔断暂停中）" : "该账号当时并未处于暂停状态，无变化");
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("message", released
                ? "已解除「" + user.getDisplayName() + "」的提问暂停，可以继续提问了"
                : "该账号当前不在提问暂停状态");
        return m;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍只为日志能写出删的是谁（删完就查不到了）；账号不存在时这里与 deleteUser 内部
        // 抛的是同一个 IllegalArgumentException("用户不存在")，所以行为不变。
        AppUser target = requireUser(id);
        accountService.deleteUser(id);
        log.info("管理员 {}「{}」删除账号：id={} 登录名={} 显示名={}",
                admin.getId(), admin.getUsername(), target.getId(), target.getUsername(), target.getDisplayName());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    // ------------------------------------------------------------ 视图

    private AppUser requireUser(Long id) {
        return userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("用户不存在"));
    }

    private Map<String, Object> describe(AppUser u) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("enabled", u.getEnabled());
        // 代码防套取的熔断状态（分钟）：>0 表示该账号当前被暂停提问，管理员可一键解除
        m.put("askBlockedMinutes", Long.valueOf(extractionWatch.blockedMinutesLeft(u.getId())));
        m.put("mustChangePassword", u.getMustChangePassword());
        m.put("isAdmin", accountService.isSystemAdmin(u.getId()));
        m.put("createdAt", u.getCreatedAt());
        m.put("lastLoginAt", u.getLastLoginAt());
        m.put("lastPasswordChangeAt", u.getLastPasswordChangeAt());
        m.put("loginCount", u.getLoginCount());

        List<Map<String, Object>> roles = new ArrayList<Map<String, Object>>();
        for (Role r : accountService.rolesOf(u.getId())) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", r.getId());
            item.put("code", r.getCode());
            item.put("name", r.getName());
            roles.add(item);
        }
        m.put("roles", roles);

        List<Map<String, Object>> projects = new ArrayList<Map<String, Object>>();
        for (BizProject p : accountService.projectsOf(u)) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", p.getId());
            item.put("projectKey", p.getProjectKey());
            item.put("displayName", p.getDisplayName());
            projects.add(item);
        }
        m.put("projects", projects);
        m.put("projectIds", accountService.projectIdsOf(u.getId()));
        m.put("createdAtText", u.getCreatedAt() == null ? ""
                : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(u.getCreatedAt()));
        m.put("lastLoginText", u.getLastLoginAt() == null ? "从未登录"
                : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(u.getLastLoginAt()));
        return m;
    }

    // ------------------------------------------------------------ 日志用的小工具

    /**
     * 从 {@link #describe(AppUser)} 的结果里取角色 code。
     *
     * <p>响应体本来就要查一遍角色，这里直接复用那份结果 —— 日志只是旁路，不再多查一次库。
     */
    private static Set<String> roleCodesIn(Map<String, Object> described) {
        Set<String> codes = new LinkedHashSet<String>();
        for (Object item : (List<?>) described.get("roles")) {
            codes.add(String.valueOf(((Map<?, ?>) item).get("code")));
        }
        return codes;
    }

    /** 同上：取已绑定项目的展示名，只用于日志。 */
    private static List<String> projectLabelsIn(Map<String, Object> described) {
        List<String> labels = new ArrayList<String>();
        for (Object item : (List<?>) described.get("projects")) {
            labels.add(String.valueOf(((Map<?, ?>) item).get("displayName")));
        }
        return labels;
    }

    /** 同上：取已绑定项目的 id，只用于日志。 */
    private static List<Long> projectIdsIn(Map<String, Object> described) {
        List<Long> ids = new ArrayList<Long>();
        for (Object item : (List<?>) described.get("projectIds")) {
            ids.add((Long) item);
        }
        return ids;
    }

    /** 用顿号连接成一行；空集合写成「（无）」，免得日志里只留一片空白。 */
    private static String joinLabels(Iterable<?> values) {
        StringBuilder sb = new StringBuilder();
        for (Object v : values) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(v);
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }
}
