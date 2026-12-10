package org.odyssey.api;

import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.service.SupportTopicClusterService;
import org.odyssey.store.SupportStatsStore;
import org.odyssey.store.UserNameStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能支持 M3 统计看板接口（spec-smart-support-m3 Task 4，Task 6 前端契约的 HTTP 层）。
 *
 * 口径引用 spec 统计纪律（详见 SupportStatsStore 类注释）：纯 SQL 聚合、无 AI 参与；
 * 比率分母 0 → null（JSON 输出 null，前端显示「—」）；时间统一 Unix 毫秒。
 *
 * 五端点共用一套筛选参数（均可选）：
 * - from/to：毫秒时间戳字符串（非数字 400）；
 * - user/customer/product：提问维度筛选。overview/distribution/consumption 按 ask 行直接命中；
 *   transform 为会话级，按「该会话存在满足条件的提问」的 EXISTS 口径命中，时间按会话创建时间；
 * - options 不受筛选影响。
 *
 * 登录校验由 AuthInterceptor 统一处理（/api/**），本控制器不重复鉴权。
 * 展示名：分布/消耗的 name 先为账号，控制器每请求经 UserNameStore.all() 一次取全映射换
 * 中文姓名，映射缺失回显账号（与 SupportController.displayName 同口径）。
 *
 * 端点全景：
 * - GET /api/support/stats/overview?from&to&user&customer&product&granularity → Task 3 overview 输出
 * - GET /api/support/stats/transform?...    → 转化（totalSessions/escalatedSessions/ticketSessions/escalateRate/ticketRate/statusDist）
 * - GET /api/support/stats/distribution?... → 分布（byUser/byCustomer/byProduct）
 * - GET /api/support/stats/consumption?...  → 消耗（byUserToken/byModel）
 * - GET /api/support/stats/options          → 筛选下拉（users/customers/products）
 *
 * 热门问题主题（spec-smart-support-m3 Task 5，AI 聚类维度，与五端点纯 SQL 口径互不掺和）：
 * - POST /api/support/stats/topics/recluster?days=30 → 手动重聚类（记审计）→ {taskId}
 * - GET  /api/support/stats/topics/latest            → 最新一次聚类结果（无记录空 map）
 */
@RestController
@RequestMapping("/api/support/stats")
public class SupportStatsController {

    private final SupportStatsStore statsStore;
    private final UserNameStore userNameStore;
    private final SupportTopicClusterService topicClusterService;
    private final AuthService authService;
    private final AuditService auditService;

    public SupportStatsController(SupportStatsStore statsStore, UserNameStore userNameStore,
                                  SupportTopicClusterService topicClusterService,
                                  AuthService authService, AuditService auditService) {
        this.statsStore = statsStore;
        this.userNameStore = userNameStore;
        this.topicClusterService = topicClusterService;
        this.authService = authService;
        this.auditService = auditService;
    }

    /** 流量 + 效果总览（granularity ∈ day/week，非法按 day） */
    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to,
                                        @RequestParam(required = false) String user,
                                        @RequestParam(required = false) String customer,
                                        @RequestParam(required = false) String product,
                                        @RequestParam(required = false) String granularity) {
        return statsStore.overview(filter(from, to, user, customer, product), granularity);
    }

    /** 转化聚合（M2.1 新状态机口径，见 SupportStatsStore.transform） */
    @GetMapping("/transform")
    public Map<String, Object> transform(@RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(required = false) String user,
                                         @RequestParam(required = false) String customer,
                                         @RequestParam(required = false) String product) {
        return statsStore.transform(filter(from, to, user, customer, product));
    }

    /** 分布聚合（byUser 行 name 换展示名，并保留账号供前端下钻/筛选） */
    @GetMapping("/distribution")
    public Map<String, Object> distribution(@RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to,
                                            @RequestParam(required = false) String user,
                                            @RequestParam(required = false) String customer,
                                            @RequestParam(required = false) String product) {
        Map<String, Object> out = statsStore.distribution(filter(from, to, user, customer, product));
        attachDisplayNames(out.get("byUser"));
        return out;
    }

    /** 消耗聚合（byUserToken 行 name 换展示名，并保留账号供前端下钻/筛选） */
    @GetMapping("/consumption")
    public Map<String, Object> consumption(@RequestParam(required = false) String from,
                                           @RequestParam(required = false) String to,
                                           @RequestParam(required = false) String user,
                                           @RequestParam(required = false) String customer,
                                           @RequestParam(required = false) String product) {
        Map<String, Object> out = statsStore.consumption(filter(from, to, user, customer, product));
        attachDisplayNames(out.get("byUserToken"));
        return out;
    }

    /** 筛选下拉数据源（users 为账号——筛选值口径；展示名由前端经 /api/support/users/names 兜底渲染） */
    @GetMapping("/options")
    public Map<String, Object> options() {
        return statsStore.options();
    }

    /**
     * 手动触发热门问题主题重聚类（M3 Task 5）：days 缺省 30、范围 7-90 截断（服务内钳制）；
     * AI 未配置时服务抛可读异常（IllegalStateException → 400）。任务进度照 ticket-reports
     * 前端轮询 TaskController 既有设施，本端点只返回 {taskId}；写操作记审计。
     */
    @PostMapping("/topics/recluster")
    public Map<String, Object> topicsRecluster(@RequestParam(required = false, defaultValue = "30") int days,
                                               HttpServletRequest request) {
        String user = authService.currentUser(request);
        // 审计留痕须与实际执行口径一致：先按服务的 clampDays 规则钳制，文案记钳制后的
        // 天数（传 5000 时实际按 90 跑，审计若记 5000 会误导回溯），服务内再钳一次无副作用
        int clampedDays = SupportTopicClusterService.clampDays(days);
        long taskId = topicClusterService.runNow(user, clampedDays);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_CREATE, "#" + taskId, "主题聚类",
                "手动触发近 " + clampedDays + " 天问答主题重聚类");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", taskId);
        return out;
    }

    /** 最新一次主题聚类结果（无记录空 map；只读不记审计） */
    @GetMapping("/topics/latest")
    public Map<String, Object> topicsLatest() {
        return topicClusterService.latest();
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 从 request param 组装筛选条件：from/to 为毫秒时间戳字符串，可空（空白视为不过滤） */
    private static SupportStatsStore.Filter filter(String from, String to, String user,
                                                   String customer, String product) {
        return SupportStatsStore.Filter.of(parseMillis(from, "from"), parseMillis(to, "to"),
                user, customer, product);
    }

    /** 毫秒时间戳字符串解析：空 → null；非数字 → 400「xx 应为毫秒时间戳」 */
    private static Long parseMillis(String s, String name) {
        if (s == null || s.trim().isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " 应为毫秒时间戳：" + s);
        }
    }

    /**
     * 分布/消耗的按人行换展示名：name 先为账号（Store 返回），这里查 UserNameStore 全量映射
     * 换中文姓名，映射缺失（从未登录过）回显账号兜底；原账号保留在 user 键供前端筛选/下钻。
     */
    private void attachDisplayNames(Object rows) {
        if (!(rows instanceof List)) {
            return;
        }
        Map<String, String> names = userNameStore.all();
        for (Object o : (List<?>) rows) {
            if (!(o instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> row = (Map<String, Object>) o;
            String account = row.get("name") == null ? null : String.valueOf(row.get("name"));
            if (account == null) {
                continue;
            }
            row.put("user", account);
            String name = names.get(account);
            row.put("name", name == null || name.trim().isEmpty() ? account : name);
        }
    }
}
