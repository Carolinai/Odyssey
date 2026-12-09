package com.wms.analyzer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.service.AskStatsService;

/**
 * 管理员：提问量统计报表（每个项目、每个人分别问了多少次）。
 *
 * <p>数据来自 {@code t_ask_record}（每次提问落一行的结构化记录，见 {@link AskStatsService}），
 * 聚合全部走 SQL；审计日志文件是原始底账，历史数据可以用「从审计日志导入」补进来。
 *
 * <p>与「操作审计」页一样只对系统管理员开放：这里能看到"谁在哪个项目问了多少次"，
 * 属于统计口径而非业务数据，没必要对普通账号开放。
 */
@RestController
@RequestMapping("/api/admin/stats")
public class AskStatsController {

    private final AskStatsService statsService;
    private final SessionSupport sessionSupport;

    public AskStatsController(AskStatsService statsService, SessionSupport sessionSupport) {
        this.statsService = statsService;
        this.sessionSupport = sessionSupport;
    }

    /**
     * 提问量报表。
     *
     * @param from      起始日期 {@code yyyy-MM-dd}（含），空则默认最近 30 天
     * @param to        结束日期 {@code yyyy-MM-dd}（含），空则默认今天
     * @param all       是否统计全部时间（为 true 时忽略 from，从统计表最早一天开始）
     * @param projectId 只看某个项目，可空
     * @param userId    只看某个人，可空
     * @param user      用户名关键字（模糊），可空
     */
    @GetMapping("/asks")
    public Map<String, Object> asks(@RequestParam(required = false) String from,
                                    @RequestParam(required = false) String to,
                                    @RequestParam(required = false) Boolean all,
                                    @RequestParam(required = false) Long projectId,
                                    @RequestParam(required = false) Long userId,
                                    @RequestParam(required = false) String user,
                                    HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.putAll(statsService.report(from, to, projectId, userId, user, Boolean.TRUE.equals(all)));
        return m;
    }

    /**
     * 把审计日志文件里的历史提问导入统计表（幂等，重复点不会翻倍）。
     *
     * <p>这个表上线之前的提问只存在于 {@code data/audit/*.log} 里，点一次就能补齐；
     * 逐天处理，几天到几年的量都在可接受范围内，导入过程不锁任何东西。
     */
    @PostMapping("/asks/import")
    public Map<String, Object> importHistory(HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.putAll(statsService.importFromAudit());
        return m;
    }
}
