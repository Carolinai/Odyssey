package com.wms.analyzer.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.domain.UserProjectRef;
import com.wms.analyzer.domain.UserRoleRef;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.repository.BizProjectRepository;
import com.wms.analyzer.repository.RoleRepository;
import com.wms.analyzer.repository.UserProjectRefRepository;
import com.wms.analyzer.repository.UserRoleRefRepository;
import com.wms.analyzer.util.PasswordUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 账号、角色、项目绑定与口令。
 *
 * <h3>权限口径</h3>
 * <ul>
 *   <li><b>系统管理员</b>（角色 code = {@code SYSTEM_ADMIN}）：用户 / 角色 / 项目 / 绑定全部可管，且能进入任意项目；</li>
 *   <li><b>项目经理</b>（角色 code = {@code PROJECT_MANAGER}）：可以维护自己名下项目的允许分支，不能建项目、建用户、建角色、给别人绑项目；</li>
 *   <li><b>测试 / 产品经理 / 售后</b>（{@code TESTER} / {@code PRODUCT_MANAGER} / {@code AFTER_SALES}）：
 *       权限与交付顾问相同，区别是他们负责全部项目，因此能进入<b>全部启用项目</b>（见 {@link #seesAllProjects}）；</li>
 *   <li><b>其他角色</b>（含自定义角色和交付顾问）：只能提问、看自己的会话和本项目空间，项目限于被绑定的那些。</li>
 * </ul>
 * 角色权限按 code 推导，不做可编辑的权限位矩阵 —— 自定义角色只是「换了个标签的普通角色」。
 */
@Service
public class AccountService {

    private final AppUserRepository userRepository;
    private final RoleRepository roleRepository;
    private final UserRoleRefRepository userRoleRefRepository;
    private final UserProjectRefRepository userProjectRefRepository;
    private final BizProjectRepository projectRepository;
    private final AppProperties props;

    public AccountService(AppUserRepository userRepository,
                          RoleRepository roleRepository,
                          UserRoleRefRepository userRoleRefRepository,
                          UserProjectRefRepository userProjectRefRepository,
                          BizProjectRepository projectRepository,
                          AppProperties props) {
        this.userRepository = userRepository;
        this.roleRepository = roleRepository;
        this.userRoleRefRepository = userRoleRefRepository;
        this.userProjectRefRepository = userProjectRefRepository;
        this.projectRepository = projectRepository;
        this.props = props;
    }

    // ------------------------------------------------------------ 角色

    public List<Role> allRoles() {
        return roleRepository.findAllByOrderBySortOrderAscIdAsc();
    }

    public Set<String> roleCodesOf(Long userId) {
        Set<String> codes = new LinkedHashSet<String>();
        for (UserRoleRef ref : userRoleRefRepository.findByUserId(userId)) {
            Role r = roleRepository.findById(ref.getRoleId()).orElse(null);
            if (r != null) {
                codes.add(r.getCode());
            }
        }
        return codes;
    }

    public List<Role> rolesOf(Long userId) {
        List<Role> out = new ArrayList<Role>();
        for (UserRoleRef ref : userRoleRefRepository.findByUserId(userId)) {
            Role r = roleRepository.findById(ref.getRoleId()).orElse(null);
            if (r != null) {
                out.add(r);
            }
        }
        return out;
    }

    public boolean isSystemAdmin(Long userId) {
        return roleCodesOf(userId).contains(Role.SYSTEM_ADMIN);
    }

    public boolean isProjectManager(Long userId) {
        return roleCodesOf(userId).contains(Role.PROJECT_MANAGER);
    }

    /** 系统管理员，或者该项目的项目经理 —— 可以调整这个项目绑定的分支。 */
    public boolean canManageProjectBranches(AppUser user, BizProject project) {
        if (isSystemAdmin(user.getId())) {
            return true;
        }
        return isProjectManager(user.getId()) && isBoundTo(user.getId(), project.getId());
    }

    /**
     * 是不是"负责所有项目"的账号：系统管理员，以及测试 / 产品经理 / 售后这三个角色。
     *
     * <p>这三类角色的权限与交付顾问完全一致（不能建项目、不能建用户、不能管成员与分支），
     * 差别只在项目可见范围：他们负责全部项目，所以在"能进哪些项目"上按"全部"算，
     * 不依赖 {@code t_user_project} 里的逐条绑定（也就不必给每个项目都手工加一遍成员）。
     *
     * <p>权限只在 {@link #projectsOf} 与 {@link #canEnter} 这两处收口 ——
     * 全平台的"能看到/能进入哪些项目"都走它们（含 {@code SessionSupport.requireProject}）。
     */
    public boolean seesAllProjects(Long userId) {
        for (String code : roleCodesOf(userId)) {
            if (roleSeesAllProjects(code)) {
                return true;
            }
        }
        return false;
    }

    /** 单个角色是不是"负责全部项目"：系统管理员 / 测试 / 产品经理 / 售后。 */
    public boolean roleSeesAllProjects(String code) {
        return Role.SYSTEM_ADMIN.equals(code)
                || Role.TESTER.equals(code)
                || Role.PRODUCT_MANAGER.equals(code)
                || Role.AFTER_SALES.equals(code);
    }

    /** 新建一个自定义角色（内置角色由初始化逻辑负责，这里只做普通角色）。 */
    @Transactional
    public Role createRole(String name, String description) {
        String clean = TextUtil.trimToNull(name);
        if (clean == null) {
            throw new IllegalArgumentException("角色名称不能为空");
        }
        if (clean.length() > 32) {
            throw new IllegalArgumentException("角色名称太长了（最多 32 个字）");
        }
        for (Role r : allRoles()) {
            if (r.getName().equals(clean)) {
                throw new IllegalArgumentException("角色「" + clean + "」已存在");
            }
        }
        Role role = new Role();
        role.setCode("ROLE_" + System.currentTimeMillis());
        role.setName(clean);
        role.setBuiltin(Boolean.FALSE);
        role.setDescription(TextUtil.trimToNull(description));
        role.setCreatedAt(new Date());
        role.setSortOrder(100);
        return roleRepository.save(role);
    }

    @Transactional
    public void deleteRole(Long roleId) {
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new IllegalArgumentException("角色不存在"));
        if (Boolean.TRUE.equals(role.getBuiltin())) {
            throw new IllegalArgumentException("内置角色「" + role.getName() + "」不能删除");
        }
        for (UserRoleRef ref : userRoleRefRepository.findByRoleId(roleId)) {
            userRoleRefRepository.delete(ref);
        }
        roleRepository.delete(role);
    }

    /**
     * 把「用户 ↔ 角色」改成给定的一组。
     *
     * <p><b>不能写成"先按 user 全删、再全插"</b>：{@code t_user_role} 上 (userId, roleId) 有唯一约束，
     * 而主键是 {@code GenerationType.IDENTITY} —— 每次 {@code save} 都要立刻发 INSERT 去取自增 id，
     * 同一个事务里这些 INSERT 会跑在还没刷盘的 DELETE 前面。于是"保留不变的角色"会直接撞唯一索引：
     * <pre>Unique index or primary key violation: UK_USER_ROLE_INDEX_3 ON t_user_role(user_id, role_id)</pre>
     * 表现就是「新建用户能成功，编辑已有用户一保存就 500」。
     *
     * <p>所以按差集来：只删多出来的、只插缺少的（两边键必然不重叠），最后再 flush 一次把 DELETE 落到库里，
     * 顺序上就彻底没有重叠的可能。
     */
    @Transactional
    public void setRoles(Long userId, List<Long> roleIds) {
        Set<Long> wanted = new LinkedHashSet<Long>();
        if (roleIds != null) {
            for (Long roleId : roleIds) {
                if (roleId != null && roleRepository.findById(roleId).isPresent()) {
                    wanted.add(roleId);
                }
            }
        }
        Set<Long> existing = new LinkedHashSet<Long>();
        for (UserRoleRef ref : userRoleRefRepository.findByUserId(userId)) {
            existing.add(ref.getRoleId());
            if (!wanted.contains(ref.getRoleId())) {
                userRoleRefRepository.delete(ref);
            }
        }
        userRoleRefRepository.flush();
        for (Long roleId : wanted) {
            if (!existing.contains(roleId)) {
                UserRoleRef ref = new UserRoleRef();
                ref.setUserId(userId);
                ref.setRoleId(roleId);
                userRoleRefRepository.save(ref);
            }
        }
    }

    // ------------------------------------------------------------ 项目绑定

    public boolean isBoundTo(Long userId, Long projectId) {
        for (UserProjectRef ref : userProjectRefRepository.findByUserId(userId)) {
            if (ref.getProjectId().equals(projectId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把某个用户加入/移出某个项目。
     *
     * <p>只动「这个用户 ↔ 这个项目」一条关系，该用户在其他项目上的绑定不受影响 ——
     * 所以项目经理被允许调成员时，也没法顺手把人从别的项目里踢出去。
     * 权限在调用方收口（{@code ProjectMemberController}：系统管理员，或本项目的项目经理）。
     *
     * <p>调用方（{@code ProjectController} 的加/移成员）已经带着操作者记了运行日志与审计，
     * 所以这一层不再各记一行 —— 同一个动作两条日志只会让人多花时间判断哪条才算数。
     */
    @Transactional
    public void setMembership(Long userId, Long projectId, boolean member) {
        if (!member) {
            userProjectRefRepository.deleteByUserIdAndProjectId(userId, projectId);
            return;
        }
        if (!isBoundTo(userId, projectId)) {
            UserProjectRef ref = new UserProjectRef();
            ref.setUserId(userId);
            ref.setProjectId(projectId);
            userProjectRefRepository.save(ref);
        }
    }

    /** 全部账号（按 id 排序），用于「可以加入项目的人」候选。 */
    public List<AppUser> allUsers() {
        return userRepository.findAllByOrderByIdAsc();
    }

    /** 按 id 取账号，取不到就报错。 */
    public AppUser requireUser(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
    }

    /**
     * 该账号能进入的项目：系统管理员、以及测试 / 产品经理 / 售后（负责所有项目）是全部启用的项目，
     * 其他人只看到被绑定的。
     */
    public List<BizProject> projectsOf(AppUser user) {
        if (seesAllProjects(user.getId())) {
            return projectRepository.findByEnabledTrueOrderBySortOrderAscIdAsc();
        }
        List<BizProject> out = new ArrayList<BizProject>();
        for (UserProjectRef ref : userProjectRefRepository.findByUserId(user.getId())) {
            BizProject p = projectRepository.findById(ref.getProjectId()).orElse(null);
            if (p != null && Boolean.TRUE.equals(p.getEnabled())) {
                out.add(p);
            }
        }
        return out;
    }

    public boolean canEnter(AppUser user, Long projectId) {
        BizProject p = projectRepository.findById(projectId).orElse(null);
        if (p == null) {
            return false;
        }
        if (seesAllProjects(user.getId())) {
            return true;
        }
        return Boolean.TRUE.equals(p.getEnabled()) && isBoundTo(user.getId(), projectId);
    }

    /**
     * 把「用户 ↔ 项目」改成给定的一组。写法与 {@link #setRoles} 同理：
     * {@code t_user_project} 上 (userId, projectId) 也有唯一约束，"全删再全插"会撞索引，
     * 所以按差集只删多出来的、只插缺少的。
     */
    @Transactional
    public void setProjects(Long userId, List<Long> projectIds) {
        Set<Long> wanted = new LinkedHashSet<Long>();
        if (projectIds != null) {
            for (Long pid : projectIds) {
                if (pid != null && projectRepository.findById(pid).isPresent()) {
                    wanted.add(pid);
                }
            }
        }
        Set<Long> existing = new LinkedHashSet<Long>();
        for (UserProjectRef ref : userProjectRefRepository.findByUserId(userId)) {
            existing.add(ref.getProjectId());
            if (!wanted.contains(ref.getProjectId())) {
                userProjectRefRepository.delete(ref);
            }
        }
        userProjectRefRepository.flush();
        for (Long pid : wanted) {
            if (!existing.contains(pid)) {
                UserProjectRef ref = new UserProjectRef();
                ref.setUserId(userId);
                ref.setProjectId(pid);
                userProjectRefRepository.save(ref);
            }
        }
    }

    public List<Long> projectIdsOf(Long userId) {
        List<Long> ids = new ArrayList<Long>();
        for (UserProjectRef ref : userProjectRefRepository.findByUserId(userId)) {
            ids.add(ref.getProjectId());
        }
        return ids;
    }

    public List<AppUser> usersOfProject(Long projectId) {
        List<AppUser> out = new ArrayList<AppUser>();
        for (UserProjectRef ref : userProjectRefRepository.findByProjectId(projectId)) {
            AppUser u = userRepository.findById(ref.getUserId()).orElse(null);
            if (u != null) {
                out.add(u);
            }
        }
        return out;
    }

    // ------------------------------------------------------------ 用户与口令

    public String initialPassword() {
        String configured = TextUtil.trimToNull(props.getSecurity().getInitialPassword());
        return configured == null ? "123456" : configured;
    }

    public AppUser findByUsername(String username) {
        return username == null ? null : userRepository.findByUsername(username).orElse(null);
    }

    @Transactional
    public AppUser createUser(String username, String displayName) {
        String name = TextUtil.trimToNull(username);
        if (name == null) {
            throw new IllegalArgumentException("登录名不能为空");
        }
        if (name.length() > 64) {
            throw new IllegalArgumentException("登录名太长了（最多 64 个字符）");
        }
        if (findByUsername(name) != null) {
            throw new IllegalArgumentException("登录名「" + name + "」已经被占用");
        }
        Date now = new Date();
        AppUser user = new AppUser();
        user.setUsername(name);
        user.setDisplayName(TextUtil.trimToNull(displayName) == null ? name : displayName.trim());
        user.setPasswordHash(PasswordUtil.hash(initialPassword()));
        user.setMustChangePassword(Boolean.TRUE);
        user.setEnabled(Boolean.TRUE);
        user.setCreatedAt(now);
        user.setLoginCount(0L);
        return userRepository.save(user);
    }

    /** 管理员重置口令：回到初始口令，并要求本人下次登录先改掉。 */
    @Transactional
    public void resetPassword(Long userId) {
        AppUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        user.setPasswordHash(PasswordUtil.hash(initialPassword()));
        user.setMustChangePassword(Boolean.TRUE);
        userRepository.save(user);
    }

    /** 本人改口令：必须验证旧口令。 */
    @Transactional
    public void changePassword(AppUser user, String oldPassword, String newPassword) {
        if (!PasswordUtil.matches(oldPassword == null ? "" : oldPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException("原密码不正确");
        }
        validateNewPassword(newPassword);
        if (PasswordUtil.matches(newPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException("新密码不能和原密码一样");
        }
        AppUser fresh = userRepository.findById(user.getId())
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        fresh.setPasswordHash(PasswordUtil.hash(newPassword));
        fresh.setMustChangePassword(Boolean.FALSE);
        fresh.setLastPasswordChangeAt(new Date());
        userRepository.save(fresh);
    }

    public void validateNewPassword(String newPassword) {
        String pwd = TextUtil.trimToNull(newPassword);
        if (pwd == null) {
            throw new IllegalArgumentException("新密码不能为空");
        }
        if (pwd.length() < 6) {
            throw new IllegalArgumentException("新密码至少 6 位");
        }
        if (pwd.length() > 64) {
            throw new IllegalArgumentException("新密码太长了（最多 64 位）");
        }
        if (pwd.equals(initialPassword())) {
            throw new IllegalArgumentException("不能继续使用初始密码，请换一个");
        }
    }

    @Transactional
    public AppUser updateProfile(Long userId, String displayName, Boolean enabled) {
        AppUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        if (displayName != null) {
            user.setDisplayName(TextUtil.trimToNull(displayName) == null ? user.getUsername() : displayName.trim());
        }
        if (enabled != null) {
            if (!enabled && isSystemAdmin(userId)) {
                throw new IllegalArgumentException("系统管理员账号不能被停用");
            }
            user.setEnabled(enabled);
        }
        return userRepository.save(user);
    }

    @Transactional
    public void deleteUser(Long userId) {
        AppUser user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("用户不存在"));
        if (isSystemAdmin(userId)) {
            throw new IllegalArgumentException("系统管理员账号「" + user.getUsername() + "」不能删除");
        }
        userRoleRefRepository.deleteByUserId(userId);
        userProjectRefRepository.deleteByUserId(userId);
        userRepository.delete(user);
    }

    @Transactional
    public AppUser recordLogin(AppUser user) {
        user.setLastLoginAt(new Date());
        user.setLoginCount((user.getLoginCount() == null ? 0L : user.getLoginCount()) + 1L);
        return userRepository.save(user);
    }

    /**
     * 内置角色清单，初始化时用（启动时按 code 补建缺失的角色，所以老库升级也会自动多出新的三个）。
     *
     * <p>顺序即界面上的排序：先是管理类，再是项目类，最后是"权限同交付顾问、但负责全部项目"的三类。
     */
    public static List<String[]> builtinRoles() {
        return Arrays.asList(
                new String[]{Role.SYSTEM_ADMIN, "系统管理员", "可管理项目、用户、角色与全部绑定，能进入任意项目"},
                new String[]{Role.PROJECT_MANAGER, "项目经理", "可维护自己参与项目的分支绑定与成员，能进入所绑定的项目"},
                new String[]{Role.DELIVERY_CONSULTANT, "交付顾问", "在绑定的项目里提问、查看自己的会话与项目空间"},
                new String[]{Role.TESTER, "测试", "权限同交付顾问；负责全部项目，能进入全部启用项目（无需逐个绑定）"},
                new String[]{Role.PRODUCT_MANAGER, "产品经理", "权限同交付顾问；负责全部项目，能进入全部启用项目（无需逐个绑定）"},
                new String[]{Role.AFTER_SALES, "售后", "权限同交付顾问；负责全部项目，能进入全部启用项目（无需逐个绑定）"});
    }
}
