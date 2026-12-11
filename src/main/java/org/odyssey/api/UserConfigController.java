package org.odyssey.api;

import org.odyssey.model.UserConfig;
import org.odyssey.service.AuthService;
import org.odyssey.store.UserConfigStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人配置 REST 接口（工单助手配置，按当前登录用户隔离）：
 * 读取 / 整体保存（保存以请求体为准，全量覆盖）。
 * AI 配置已全局化（服务器专用 Key）；ONES Cookie 亦已全局化（三期改造，工单同步统一走
 * 全局配置 onesCookie，个人 Cookie 仅作全局未配置时的存量回退），见 {@link ConfigController}；
 * 个人配置仅剩经验提炼开关。
 */
@RestController
@RequestMapping("/api/user-config")
public class UserConfigController {

    private final UserConfigStore store;
    private final AuthService authService;

    public UserConfigController(UserConfigStore store, AuthService authService) {
        this.store = store;
        this.authService = authService;
    }

    /** 当前用户的个人配置 */
    @GetMapping
    public UserConfig get(javax.servlet.http.HttpServletRequest request) {
        return store.get(authService.currentUser(request));
    }

    /** 保存当前用户的个人配置，返回归一化后的结果供前端刷新 */
    @PutMapping
    public UserConfig update(javax.servlet.http.HttpServletRequest request,
                             @RequestBody UserConfig config) {
        store.save(authService.currentUser(request), config);
        return store.get(authService.currentUser(request));
    }
}
