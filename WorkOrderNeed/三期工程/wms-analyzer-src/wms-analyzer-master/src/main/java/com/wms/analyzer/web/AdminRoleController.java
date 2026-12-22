package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.repository.UserRoleRefRepository;
import com.wms.analyzer.service.AccountService;

/**
 * 角色管理（仅系统管理员）。
 *
 * <p>内置「系统管理员 / 项目经理 / 交付顾问 / 测试 / 产品经理 / 售后」不允许删除；其余自定义角色
 * 只是给同事打个标签，权限等价于普通使用者（权限口径见 {@link AccountService}）。
 * 其中测试 / 产品经理 / 售后与交付顾问同权限，只是负责全部项目，接口里用 {@code allProjects} 标出来
 * （前端据此提示"这些角色默认能进全部项目，不必逐个绑定"）。
 */
@RestController
@RequestMapping("/api/admin/roles")
public class AdminRoleController {

    private static final Logger log = LoggerFactory.getLogger(AdminRoleController.class);

    private final AccountService accountService;
    private final UserRoleRefRepository userRoleRefRepository;
    private final SessionSupport sessionSupport;

    public AdminRoleController(AccountService accountService,
                               UserRoleRefRepository userRoleRefRepository,
                               SessionSupport sessionSupport) {
        this.accountService = accountService;
        this.userRoleRefRepository = userRoleRefRepository;
        this.sessionSupport = sessionSupport;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Role r : accountService.allRoles()) {
            out.add(describe(r));
        }
        return out;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        Role role = accountService.createRole(WebParams.str(body, "name"), WebParams.str(body, "description"));
        log.info("管理员 {}「{}」新建角色：id={}、code={}、名称={}、说明={}",
                admin.getId(), admin.getUsername(), role.getId(), role.getCode(), role.getName(),
                role.getDescription());
        return describe(role);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 只为日志先读一眼删除的角色（删完就查不到它的名字了）；这次读不影响删除本身的行为
        Role before = null;
        for (Role r : accountService.allRoles()) {
            if (r.getId() != null && r.getId().equals(id)) {
                before = r;
                break;
            }
        }
        accountService.deleteRole(id);
        log.info("管理员 {}「{}」删除角色：id={}、code={}、名称={}",
                admin.getId(), admin.getUsername(), id,
                before == null ? "-" : before.getCode(), before == null ? "-" : before.getName());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    private Map<String, Object> describe(Role r) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", r.getId());
        m.put("code", r.getCode());
        m.put("name", r.getName());
        m.put("builtin", r.getBuiltin());
        m.put("description", r.getDescription());
        // 测试 / 产品经理 / 售后（和系统管理员）：可见并进入全部项目，不依赖逐个项目绑定
        m.put("allProjects", Boolean.valueOf(accountService.roleSeesAllProjects(r.getCode())));
        m.put("userCount", userRoleRefRepository.findByRoleId(r.getId()).size());
        return m;
    }
}
