package com.wms.analyzer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.service.CodeGuardSettingsService;

/**
 * 「代码防套取」的配置接口 —— <b>只有系统管理员</b>能读能改。
 *
 * <p>这些参数存在库里的 {@code t_sys_config}，改完立即生效、不需要重启服务，也不需要碰 application.yml；
 * 每次修改都会往「操作审计」写一条变更摘要（谁把哪一项从多少改成了多少）。
 */
@RestController
@RequestMapping("/api/admin/code-guard")
public class CodeGuardController {

    private static final Logger log = LoggerFactory.getLogger(CodeGuardController.class);

    private final CodeGuardSettingsService settings;
    private final SessionSupport sessionSupport;

    public CodeGuardController(CodeGuardSettingsService settings, SessionSupport sessionSupport) {
        this.settings = settings;
        this.sessionSupport = sessionSupport;
    }

    /** 当前值 + 推荐值 + 各字段上限，页面表单直接用。 */
    @GetMapping
    public Map<String, Object> get(HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("settings", settings.current().toMap());
        m.put("defaults", settings.defaults().toMap());
        m.put("limits", settings.limits());
        m.put("lastChange", settings.lastChangeText());
        return m;
    }

    /** 保存配置（整表单提交）。校验不过会返回 400 和中文原因。 */
    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        boolean enabled = !Boolean.FALSE.equals(WebParams.bool(body, "enabled"));
        int linesPerAsk = require(body, "linesPerAsk", "单次回答的代码行数上限");
        int linesPerDay = require(body, "linesPerDay", "每天的代码行数额度");
        int asksPer10Min = require(body, "asksPer10Min", "10 分钟提问次数阈值");
        int filesPer10Min = require(body, "filesPer10Min", "10 分钟精读文件数阈值");
        int blockMinutes = require(body, "blockMinutes", "熔断时长");

        CodeGuardSettingsService.Settings saved = settings.save(enabled, linesPerAsk, linesPerDay,
                asksPer10Min, filesPer10Min, blockMinutes, admin);
        // 改了哪几项、从多少改成多少由 CodeGuardSettingsService 记（那里也写操作审计），这里只补"是谁改的"
        log.info("管理员 {}「{}」保存了代码防套取配置", admin.getId(), admin.getUsername());

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("settings", saved.toMap());
        m.put("message", "已保存，立即生效（无需重启）");
        return m;
    }

    private int require(Map<String, Object> body, String key, String label) {
        Integer v = WebParams.integer(body, key);
        if (v == null) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        return v.intValue();
    }
}
