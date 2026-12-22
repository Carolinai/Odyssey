package com.wms.analyzer.config;

import java.util.Date;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.domain.UserRoleRef;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.repository.RoleRepository;
import com.wms.analyzer.repository.UserRoleRefRepository;
import com.wms.analyzer.service.AccountService;
import com.wms.analyzer.util.PasswordUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 首次启动时把「账号体系」的地基铺好：
 * <ol>
 *   <li>六个内置角色：系统管理员 / 项目经理 / 交付顾问 / 测试 / 产品经理 / 售后
 *       （按 code 补建，所以老库重启一次就会自动多出新加的三个角色）；</li>
 *   <li>{@code app.security.admins} 名单里的账号 —— 口令取 {@code admin-password}，
 *       并授予系统管理员角色（它们是用来「开门」的账号，不强制首次改密，可随时在界面上改）；</li>
 *   <li>backend / pc / pda 三个仓库占位记录，等管理员填 GitLab 地址。</li>
 * </ol>
 * 这些操作都是「缺什么补什么」，重启不会覆盖已经改过的内容。
 */
@Component
public class DataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);

    private final RoleRepository roleRepository;
    private final AppUserRepository userRepository;
    private final UserRoleRefRepository userRoleRefRepository;
    private final GitProjectRepository projectRepository;
    private final AccountService accountService;
    private final AppProperties props;

    public DataInitializer(RoleRepository roleRepository,
                           AppUserRepository userRepository,
                           UserRoleRefRepository userRoleRefRepository,
                           GitProjectRepository projectRepository,
                           AccountService accountService,
                           AppProperties props) {
        this.roleRepository = roleRepository;
        this.userRepository = userRepository;
        this.userRoleRefRepository = userRoleRefRepository;
        this.projectRepository = projectRepository;
        this.accountService = accountService;
        this.props = props;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seedRoles();
        seedAdmins();
        seedRepos();
    }

    private void seedRoles() {
        int order = 1;
        for (String[] def : AccountService.builtinRoles()) {
            if (roleRepository.findByCode(def[0]).isPresent()) {
                order++;
                continue;
            }
            Role role = new Role();
            role.setCode(def[0]);
            role.setName(def[1]);
            role.setDescription(def[2]);
            role.setBuiltin(Boolean.TRUE);
            role.setSortOrder(order++);
            role.setCreatedAt(new Date());
            roleRepository.save(role);
            log.info("已创建内置角色 {}（{}）", def[1], def[0]);
        }
    }

    /** 配置里的管理员名单：建号（用配置里的口令）并授予系统管理员角色。 */
    private void seedAdmins() {
        Role admin = roleRepository.findByCode(Role.SYSTEM_ADMIN).orElse(null);
        if (admin == null) {
            return;
        }
        String admins = props.getSecurity().getAdmins();
        if (TextUtil.isBlank(admins)) {
            return;
        }
        for (String name : admins.split(",")) {
            String username = TextUtil.trimToNull(name);
            if (username == null) {
                continue;
            }
            AppUser user = userRepository.findByUsername(username).orElse(null);
            if (user == null) {
                user = new AppUser();
                user.setUsername(username);
                user.setDisplayName(username);
                user.setPasswordHash(PasswordUtil.hash(
                        TextUtil.trimToNull(props.getSecurity().getAdminPassword()) == null
                                ? accountService.initialPassword() : props.getSecurity().getAdminPassword()));
                // 这个口令来自配置文件、不是管理员发的初始口令，所以不强制首次改密
                user.setMustChangePassword(Boolean.FALSE);
                user.setEnabled(Boolean.TRUE);
                user.setCreatedAt(new Date());
                user.setLoginCount(0L);
                user.setLastPasswordChangeAt(new Date());
                user = userRepository.save(user);
                log.info("已创建系统管理员账号 {}，初始口令取 app.security.admin-password", username);
            }
            boolean granted = false;
            for (UserRoleRef ref : userRoleRefRepository.findByUserId(user.getId())) {
                if (ref.getRoleId().equals(admin.getId())) {
                    granted = true;
                    break;
                }
            }
            if (!granted) {
                UserRoleRef ref = new UserRoleRef();
                ref.setUserId(user.getId());
                ref.setRoleId(admin.getId());
                userRoleRefRepository.save(ref);
                log.info("已给账号 {} 授予系统管理员角色", username);
            }
        }
    }

    private void seedRepos() {
        if (projectRepository.count() > 0) {
            return;
        }
        createRepo("backend", "后端服务", 1, "master");
        createRepo("pc", "PC 端", 2, "master");
        createRepo("pda", "PDA 端", 3, "master");
        log.info("已初始化 backend / pc / pda 三个仓库占位配置，请到界面填写 GitLab 地址");
    }

    private void createRepo(String key, String name, int order, String defaultBranch) {
        GitProject p = new GitProject();
        p.setProjectKey(key);
        p.setDisplayName(name);
        p.setRepoUrl("");
        p.setUsername(props.getGit().getDefaultUsername());
        p.setDefaultBranch(defaultBranch);
        p.setEnabled(Boolean.TRUE);
        p.setSortOrder(order);
        p.setLastSyncMessage("尚未配置仓库地址");
        p.setLastSyncTime(new Date());
        projectRepository.save(p);
    }
}
