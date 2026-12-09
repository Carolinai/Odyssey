package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.dsh.DshAskRegistry;
import com.wms.analyzer.repository.AppUserRepository;
import com.wms.analyzer.repository.BizProjectRepository;
import com.wms.analyzer.service.AccountService;
import com.wms.analyzer.service.PresenceService;

/**
 * 「在线用户」（仅系统管理员）：此刻谁开着页面、谁正在提问。
 *
 * <p>数据只来自内存（{@link PresenceService}）与正在跑的提问（{@link DshAskRegistry}），
 * 不读审计、不查统计表，也就没有任何历史语义。判定口径：最近
 * {@link PresenceService#ONLINE_WINDOW_MS} 内有过活动（页面每 45 秒一次心跳）算在线。
 *
 * <p>只读端点：没有参数、没有写口，够不到工作副本与工具结果。
 */
@RestController
@RequestMapping("/api/admin/online")
public class PresenceController {

    private final PresenceService presence;
    private final DshAskRegistry askRegistry;
    private final AppUserRepository userRepository;
    private final BizProjectRepository projectRepository;
    private final AccountService accountService;
    private final SessionSupport sessionSupport;

    public PresenceController(PresenceService presence,
                              DshAskRegistry askRegistry,
                              AppUserRepository userRepository,
                              BizProjectRepository projectRepository,
                              AccountService accountService,
                              SessionSupport sessionSupport) {
        this.presence = presence;
        this.askRegistry = askRegistry;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.accountService = accountService;
        this.sessionSupport = sessionSupport;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        // /api/admin/** 那道拦截器已经兜过底，这里再判一次（与 AdminUserController 同一形状）
        sessionSupport.requireSystemAdmin(request);

        long now = System.currentTimeMillis();
        Set<Long> asking = askRegistry.askingUserIds();

        // 项目名一次查全：在线的人是小数量级，但没必要按人各查一次库
        Map<Long, String> projectNames = new HashMap<Long, String>();
        for (BizProject p : projectRepository.findAll()) {
            projectNames.put(p.getId(), p.getDisplayName());
        }

        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        int askingCount = 0;
        for (PresenceService.Entry entry : presence.online()) {
            AppUser user = userRepository.findById(entry.getUserId()).orElse(null);
            // 账号被删掉或刚被停用：不再算在线（他的下一次真实请求会被 SessionSupport 拒掉）
            if (user == null || Boolean.FALSE.equals(user.getEnabled())) {
                continue;
            }
            boolean isAsking = asking.contains(entry.getUserId());
            if (isAsking) {
                askingCount++;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("username", user.getUsername());
            m.put("displayName", user.getDisplayName());
            m.put("roles", roleNamesOf(entry.getUserId()));
            m.put("project", entry.getProjectId() == null ? null : projectNames.get(entry.getProjectId()));
            m.put("ip", entry.getIp());
            m.put("loginAt", entry.getLoginAt());
            m.put("lastSeen", entry.getLastSeen());
            m.put("onlineSeconds", (now - entry.getLoginAt()) / 1000);
            m.put("idleSeconds", (now - entry.getLastSeen()) / 1000);
            m.put("asking", Boolean.valueOf(isAsking));
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("windowSeconds", Long.valueOf(PresenceService.ONLINE_WINDOW_MS / 1000));
        out.put("onlineCount", Integer.valueOf(items.size()));
        out.put("askingCount", Integer.valueOf(askingCount));
        out.put("items", items);
        return out;
    }

    private List<String> roleNamesOf(Long userId) {
        List<String> names = new ArrayList<String>();
        for (Role r : accountService.rolesOf(userId)) {
            names.add(r.getName());
        }
        return names;
    }
}
