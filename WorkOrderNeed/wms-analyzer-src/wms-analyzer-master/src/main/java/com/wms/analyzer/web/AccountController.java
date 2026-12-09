package com.wms.analyzer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.service.AccountService;

/**
 * 自己的账号：改密码。
 *
 * <p>「初始密码」是管理员发下去的，本人首次登录必须换掉，之后也可以随时在这里再改；
 * 平台不设密码有效期，用完不会过期。
 */
@RestController
@RequestMapping("/api/account")
public class AccountController {

    private static final Logger log = LoggerFactory.getLogger(AccountController.class);

    private final AccountService accountService;
    private final SessionSupport sessionSupport;

    public AccountController(AccountService accountService, SessionSupport sessionSupport) {
        this.accountService = accountService;
        this.sessionSupport = sessionSupport;
    }

    @PostMapping("/password")
    public Map<String, Object> changePassword(@RequestBody Map<String, String> body, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        try {
            accountService.changePassword(user, body.get("oldPassword"), body.get("newPassword"));
        } catch (RuntimeException e) {
            // 失败原因取 AccountService 校验分支的固定文案：原密码不正确 / 新密码不能为空 / 新密码至少 6 位 /
            // 新密码太长了 / 不能继续使用初始密码 / 新密码不能和原密码一样 / 用户不存在 —— 这些文案里不含任何口令。
            // 原样抛出同一个异常实例，异常类型与响应体完全不变
            log.warn("修改密码失败：账号 {}（ID {}，来源 IP {}）原因：{}",
                    user.getUsername(), user.getId(), request.getRemoteAddr(), e.getMessage());
            throw e;
        }
        log.info("修改密码成功：账号 {}（ID {}，来源 IP {}）",
                user.getUsername(), user.getId(), request.getRemoteAddr());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("message", "密码已修改，下次登录请使用新密码");
        return m;
    }
}
