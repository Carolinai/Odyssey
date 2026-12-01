package org.odyssey.api;

import org.odyssey.model.GlobalConfig;
import org.odyssey.model.UserConfig;
import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.service.PreRepairService;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.PreRepairStore;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预修复单接口（spec-phase2 §3.3/§3.4）：
 * - GET  /api/tickets/prepair                  最近列表（?ticket_uuid= 按工单过滤）
 * - GET  /api/tickets/prepair/{id}             详情（Markdown 正文）
 * - GET  /api/tickets/prepair/lookup?number=   按工单号查工单（触发弹窗检索）
 * - GET  /api/tickets/prepair/gitlab-status    GitLab 是否已配置（弹窗提示粘贴模式）
 * - POST /api/tickets/prepair                  手动触发生成（AI 配置缺失提前拦截，记审计日志）
 */
@RestController
@RequestMapping("/api/tickets/prepair")
public class PreRepairController {

    private final PreRepairStore store;
    private final PreRepairService service;
    private final TicketStore ticketStore;
    private final GlobalConfigStore globalConfigStore;
    private final UserConfigStore userConfigStore;
    private final AuthService authService;
    private final AuditService auditService;

    public PreRepairController(PreRepairStore store, PreRepairService service,
                               TicketStore ticketStore, GlobalConfigStore globalConfigStore,
                               UserConfigStore userConfigStore,
                               AuthService authService, AuditService auditService) {
        this.store = store;
        this.service = service;
        this.ticketStore = ticketStore;
        this.globalConfigStore = globalConfigStore;
        this.userConfigStore = userConfigStore;
        this.authService = authService;
        this.auditService = auditService;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String ticket_uuid,
                                    @RequestParam(defaultValue = "50") int limit) {
        service.failStalePending(); // 孤儿 pending 兜底：任务行创建被打断的记录及时标 failed
        List<Map<String, Object>> rows = ticket_uuid == null || ticket_uuid.isEmpty()
                ? store.listRecentRich(Math.max(1, Math.min(limit, 200)))
                : store.listByTicketRich(ticket_uuid);
        // 主线分支 = 客户环境块的 code 分支（环境数据实时读取，不入库）
        rows.forEach(r -> r.put("main_branches",
                service.mainBranches((String) r.get("customer_name"))));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("prepairs", rows);
        return result;
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable long id) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("prepair", store.findRichById(id));
        return result;
    }

    /** 按工单号查工单（uuid/标题/客户），触发弹窗填工单号后回显确认 */
    @GetMapping("/lookup")
    public Map<String, Object> lookup(@RequestParam int number) {
        Map<String, Object> t = ticketStore.findByNumber(number);
        Map<String, Object> result = new LinkedHashMap<>();
        if (t == null) {
            result.put("found", false);
            return result;
        }
        result.put("found", true);
        result.put("uuid", t.get("uuid"));
        result.put("number", t.get("number"));
        result.put("name", t.get("name"));
        result.put("customer_name", t.get("customer_name"));
        result.put("status_name", t.get("status_name"));
        return result;
    }

    /** GitLab 是否已配置（全局配置页维护；未配置时弹窗引导粘贴 commit 模式） */
    @GetMapping("/gitlab-status")
    public Map<String, Object> gitlabStatus() {
        GlobalConfig cfg = globalConfigStore.get();
        boolean configured = cfg.getGitlabBaseUrl() != null && !cfg.getGitlabBaseUrl().trim().isEmpty()
                && cfg.getGitlabApiToken() != null && !cfg.getGitlabApiToken().trim().isEmpty();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", configured);
        return result;
    }

    /** 手动触发生成（AI 配置缺失提前拦截；paste_commits 非空走粘贴模式） */
    @PostMapping
    public Map<String, Object> start(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String user = authService.currentUser(request);
        Map<String, Object> result = new LinkedHashMap<>();

        String ticketUuid = body.get("ticket_uuid") == null ? "" : String.valueOf(body.get("ticket_uuid"));
        if (ticketUuid.isEmpty()) {
            result.put("started", false);
            result.put("message", "缺少工单参数");
            return result;
        }
        UserConfig uc = userConfigStore.get(user);
        if (uc.getAiBaseUrl() == null || uc.getAiBaseUrl().trim().isEmpty()
                || uc.getAiApiKey() == null || uc.getAiApiKey().trim().isEmpty()
                || uc.getAiModel() == null || uc.getAiModel().trim().isEmpty()) {
            result.put("started", false);
            result.put("need_ai_config", true);
            result.put("message", "您还没有配置 AI：请到「个人中心 → 工单助手配置」填写 AI Base URL、API Key 与模型名");
            return result;
        }

        String baseBranch = body.get("base_branch") == null ? null : String.valueOf(body.get("base_branch"));
        String pasteCommits = body.get("paste_commits") == null ? null : String.valueOf(body.get("paste_commits"));
        long id = service.start(user, ticketUuid, baseBranch, pasteCommits);

        auditService.record(user, authService.currentUserName(request), "工单助手", "生成",
                "预修复单", "工单助手",
                "触发预修复单生成（" + (pasteCommits == null || pasteCommits.trim().isEmpty()
                        ? "分支对比" : "粘贴 commit 模式") + "）");

        result.put("started", true);
        result.put("id", id);
        return result;
    }
}
