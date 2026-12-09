package com.wms.analyzer.web;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.repository.BizProjectRepository;
import com.wms.analyzer.service.AccountService;

/**
 * 从 HTTP 会话里取当前登录账号与当前所在项目，并统一收口权限判断。
 *
 * <p>会话里只放两个 id：账号 id 和当前项目 id；每次请求都从库里重新取一遍，
 * 这样管理员改了绑定或停用了账号，下一次请求就立刻生效，不需要等会话过期。
 */
@Component
public class SessionSupport {

    private static final Logger log = LoggerFactory.getLogger(SessionSupport.class);

    public static final String SESSION_USER_ID = "AI_INSIGHT_USER_ID";
    public static final String SESSION_PROJECT_ID = "AI_INSIGHT_PROJECT_ID";

    private final AppUserRepository userRepository;
    private final BizProjectRepository projectRepository;
    private final AccountService accountService;

    public SessionSupport(AppUserRepository userRepository,
                          BizProjectRepository projectRepository,
                          AccountService accountService) {
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.accountService = accountService;
    }

    // ------------------------------------------------------------ 当前账号

    public AppUser current(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object id = session.getAttribute(SESSION_USER_ID);
        if (id == null) {
            return null;
        }
        AppUser user = userRepository.findById(((Number) id).longValue()).orElse(null);
        if (user != null && Boolean.FALSE.equals(user.getEnabled())) {
            session.invalidate();
            return null;
        }
        return user;
    }

    public AppUser require(HttpServletRequest request) {
        // 会话里原本记着哪个账号，只读地先看一眼 —— 拒绝日志要能区分"从没登录"和"账号已被停用/删除"
        Object sessionUserId = peek(request, SESSION_USER_ID);
        AppUser user = current(request);
        if (user == null) {
            log.warn("拒绝 {} {}：需要已登录账号，当前会话没有有效用户（会话中的账号 id：{}，来源 IP：{}）",
                    request.getMethod(), request.getRequestURI(),
                    sessionUserId == null ? "无" : sessionUserId, request.getRemoteAddr());
            throw new NotLoggedInException();
        }
        return user;
    }

    public boolean isSystemAdmin(AppUser user) {
        return user != null && accountService.isSystemAdmin(user.getId());
    }

    public boolean isProjectManager(AppUser user) {
        return user != null && accountService.isProjectManager(user.getId());
    }

    // ------------------------------------------------------------ 当前项目

    /** 会话里选中的项目；已失效或没权限时返回 null。 */
    public BizProject currentProject(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object id = session.getAttribute(SESSION_PROJECT_ID);
        if (id == null) {
            return null;
        }
        BizProject project = projectRepository.findById(((Number) id).longValue()).orElse(null);
        AppUser user = current(request);
        if (project == null || user == null || !accountService.canEnter(user, project.getId())) {
            session.removeAttribute(SESSION_PROJECT_ID);
            return null;
        }
        return project;
    }

    /** 要求已经选好项目，否则让前端跳回「选择项目」。 */
    public BizProject requireProject(HttpServletRequest request) {
        // 先只读地记下会话里原本选的项目：currentProject 在"项目没了/已无权限"时会把属性清掉，
        // 清掉之后这两类原因就和"从来没选过"分不开了，而排障时恰恰要区分它们。
        Object selected = peek(request, SESSION_PROJECT_ID);
        BizProject project = currentProject(request);
        if (project == null) {
            AppUser user = current(request);
            log.warn("拒绝 {} {}：需要已选定项目，当前账号 {}（ID {}）在会话中选定的项目 id 是 {}"
                            + "（没选过、项目已删除或已无权限都会走到这里）",
                    request.getMethod(), request.getRequestURI(),
                    user == null ? "未登录" : user.getUsername(), user == null ? "-" : user.getId(),
                    selected == null ? "无" : selected);
            throw new ProjectNotSelectedException();
        }
        return project;
    }

    public void selectProject(HttpSession session, Long projectId) {
        session.setAttribute(SESSION_PROJECT_ID, projectId);
    }

    // ------------------------------------------------------------ 权限

    public AppUser requireSystemAdmin(HttpServletRequest request) {
        AppUser user = require(request);
        if (!isSystemAdmin(user)) {
            log.warn("拒绝 {} {}：需要系统管理员（{}），当前账号 {}（ID {}）的角色是 {}",
                    request.getMethod(), request.getRequestURI(), Role.SYSTEM_ADMIN,
                    user.getUsername(), user.getId(), accountService.roleCodesOf(user.getId()));
            throw new ForbiddenException("该操作只有系统管理员可以执行");
        }
        return user;
    }

    /**
     * 可以维护某个项目的分支绑定：系统管理员，或该项目的项目经理。
     *
     * @return 通过校验的账号。返回它而不是 {@code void}，是为了让调用方记「是谁做的」时不必再查一次库 ——
     *         也堵掉"判权那次读"与"记日志那次读"之间账号被停用的小空档（与 {@link #requireSystemAdmin} 同一形状）
     */
    public AppUser requireBranchManager(HttpServletRequest request, BizProject project) {
        AppUser user = require(request);
        if (!accountService.canManageProjectBranches(user, project)) {
            log.warn("拒绝 {} {}：调整项目 {}（ID {}）的分支绑定需要系统管理员或本项目的项目经理，"
                            + "当前账号 {}（ID {}）的角色是 {}，是否绑定该项目：{}",
                    request.getMethod(), request.getRequestURI(),
                    project.getProjectKey(), project.getId(),
                    user.getUsername(), user.getId(), accountService.roleCodesOf(user.getId()),
                    accountService.isBoundTo(user.getId(), project.getId()));
            throw new ForbiddenException("只有系统管理员或本项目的项目经理可以调整分支绑定");
        }
        return user;
    }

    /** 只读地看一眼会话属性：拒绝日志要写清"会话原本记着什么"，但不创建会话、不改动会话。 */
    private static Object peek(HttpServletRequest request, String name) {
        HttpSession session = request.getSession(false);
        return session == null ? null : session.getAttribute(name);
    }

    public static class NotLoggedInException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NotLoggedInException() {
            super("尚未登录");
        }
    }

    public static class ForbiddenException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ForbiddenException(String message) {
            super(message);
        }
    }

    /** 已登录但还没选项目（或原来选的项目没了）。 */
    public static class ProjectNotSelectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ProjectNotSelectedException() {
            super("请先选择一个项目");
        }
    }

    /** 初始口令还没改：只放行改密码相关接口。 */
    public static class PasswordChangeRequiredException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public PasswordChangeRequiredException() {
            super("请先修改初始密码");
        }
    }
}
