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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.ProjectRepo;
import com.wms.analyzer.domain.Workspace;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.service.CleanupJob;
import com.wms.analyzer.service.ProjectService;
import com.wms.analyzer.service.WorkspaceService;
import com.wms.analyzer.util.TextUtil;

/**
 * 空间管理：查看当前项目的共享空间占用、手动清理；管理员还可以看全部并全局清理。
 *
 * <p>空间是项目共享的，所以「清空」是清这一份共用的代码副本，下次提问会自动重新拉取；
 * 因此这一步只开放给系统管理员和本项目的项目经理。
 */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceController.class);

    private final WorkspaceService workspaceService;
    private final ProjectService projectService;
    private final CleanupJob cleanupJob;
    private final SessionSupport sessionSupport;
    private final AppProperties props;
    private final GitProjectRepository gitProjectRepository;

    public WorkspaceController(WorkspaceService workspaceService,
                               ProjectService projectService,
                               CleanupJob cleanupJob,
                               SessionSupport sessionSupport,
                               AppProperties props,
                               GitProjectRepository gitProjectRepository) {
        this.workspaceService = workspaceService;
        this.projectService = projectService;
        this.cleanupJob = cleanupJob;
        this.sessionSupport = sessionSupport;
        this.props = props;
        this.gitProjectRepository = gitProjectRepository;
    }

    /** 当前项目的共享空间。 */
    @GetMapping("/me")
    public Map<String, Object> mine(HttpServletRequest request) {
        sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        Map<String, Object> usage = workspaceService.usageOf(project.getId());
        usage.put("projectKey", project.getProjectKey());
        usage.put("projectName", project.getDisplayName());
        usage.put("workspaceKey", project.getSpaceKey());
        usage.put("path", workspaceService.rootOf(project.getSpaceKey()).toString());
        return usage;
    }

    /**
     * 当前项目的代码新鲜度（**只读**：不取锁、不碰网络，读 mirror 的 ref 与工作副本 HEAD）。
     *
     * <p>页面上的「分支 · 短 sha · 最新/落后」与同步按钮那颗状态点都取这里。
     * 状态在每次提问结束后会变（提问前可能刚对齐过），所以页面进入项目、切分支、提问结束、
     * 手动拉取后各刷新一次。多仓库时 {@code state} 取最坏值：stale > missing > unknown > latest。
     */
    @GetMapping("/freshness")
    public Map<String, Object> freshness(HttpServletRequest request) {
        sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        List<Map<String, Object>> repos = new ArrayList<Map<String, Object>>();
        String overall = "latest";
        for (ProjectRepo binding : projectService.reposOf(project.getId())) {
            GitProject repo = gitProjectRepository.findByProjectKey(binding.getRepoKey()).orElse(null);
            Map<String, Object> item;
            if (repo == null) {
                item = new LinkedHashMap<String, Object>();
                item.put("repoKey", binding.getRepoKey());
                item.put("displayName", binding.getRepoKey());
                item.put("branch", null);
                item.put("localHead", null);
                item.put("remoteHead", null);
                item.put("state", "unknown");
                item.put("updatedAt", null);
            } else {
                item = workspaceService.freshnessOf(project, repo);
                // 停用 / 还没配地址的仓库读不出远端：明确是"未知"，别让页面把它显示成绿色
                if (!Boolean.TRUE.equals(repo.getEnabled()) || TextUtil.isBlank(repo.getRepoUrl())) {
                    item.put("state", "unknown");
                }
            }
            repos.add(item);
            overall = worseOf(overall, String.valueOf(item.get("state")));
        }
        if (repos.isEmpty()) {
            // 一个仓库都没绑定：不是"最新"，是"没得比"
            overall = "unknown";
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("repos", repos);
        out.put("state", overall);
        return out;
    }

    /** 多仓库取最坏值：stale > missing > unknown > latest（同步按钮颜色的口径）。 */
    private String worseOf(String a, String b) {
        return rankOf(b) > rankOf(a) ? b : a;
    }

    private int rankOf(String state) {
        if ("stale".equals(state)) {
            return 3;
        }
        if ("missing".equals(state)) {
            return 2;
        }
        if ("unknown".equals(state)) {
            return 1;
        }
        return 0;
    }

    @DeleteMapping("/me/{repoKey}")
    public Map<String, Object> deleteRepo(@PathVariable String repoKey, HttpServletRequest request) {
        BizProject project = sessionSupport.requireProject(request);
        // 权限与"是谁"一次拿到；删了什么、耗时多少由 WorkspaceService 记，这里只补"谁发起的"
        AppUser user = sessionSupport.requireBranchManager(request, project);
        workspaceService.deleteByProjectAndRepo(project.getId(), repoKey);
        log.info("账号 {}「{}」删除项目 {}「{}」里仓库 {} 的代码副本",
                user.getId(), user.getUsername(), project.getProjectKey(), project.getId(), repoKey);
        return ok("已删除该项目里「" + repoKey + "」的代码副本，下次提问会自动重新拉取");
    }

    @DeleteMapping("/me")
    public Map<String, Object> deleteMine(HttpServletRequest request) {
        BizProject project = sessionSupport.requireProject(request);
        // 同上：只补"谁发起的"，删了什么与耗时由 WorkspaceService 记
        AppUser user = sessionSupport.requireBranchManager(request, project);
        workspaceService.deleteByProject(project.getId());
        log.info("账号 {}「{}」清空项目 {}「{}」的共享空间",
                user.getId(), user.getUsername(), project.getProjectKey(), project.getId());
        return ok("已清空本项目的共享空间，下次提问会自动重新拉取");
    }

    /** 管理员：全部项目的空间。 */
    @GetMapping("/all")
    public Map<String, Object> all(HttpServletRequest request) {
        sessionSupport.requireSystemAdmin(request);
        Map<String, Object> usage = workspaceService.globalUsage();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) usage.get("items");
        for (Map<String, Object> item : items) {
            Object pid = item.get("projectId");
            BizProject p = pid == null ? null : projectService.find(((Number) pid).longValue());
            item.put("projectName", p == null ? "（项目已删除）" : p.getDisplayName());
            item.put("projectKey", p == null ? "" : p.getProjectKey());
        }
        return usage;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> deleteById(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        workspaceService.deleteById(id);
        // 删了什么、耗时多少由 WorkspaceService 记，这里只补"谁发起的"
        log.info("账号 {}「{}」删除空间 id={}", admin.getId(), admin.getUsername(), id);
        return ok("已删除");
    }

    @DeleteMapping("/all")
    public Map<String, Object> deleteAll(HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        int skipped = workspaceService.deleteAll();
        // 清了几条、跳过几个项目、耗时多少由 WorkspaceService 记，这里只补"谁发起的"
        log.info("账号 {}「{}」清空全部代码空间", admin.getId(), admin.getUsername());
        return ok(skipped == 0 ? "已清空全部代码空间"
                : "已清空；有 " + skipped + " 个项目因为有人正在提问而跳过，等他结束后再删一次");
    }

    /** 管理员：立即执行一次完整清理（TTL + LRU + 附件 + 会话）。 */
    @PostMapping("/cleanup")
    public Map<String, Object> cleanup(HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 清理明细与耗时由 CleanupJob 自己记，这里只补"谁手动触发的"
        log.info("账号 {}「{}」手动执行一次完整空间清理", admin.getId(), admin.getUsername());
        CleanupJob.CleanupReport report = cleanupJob.runCleanup();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("summary", report.summary());
        m.put("expiredSpaces", report.expiredSpaces);
        m.put("lruEvicted", report.lruEvicted);
        m.put("attachments", report.attachments);
        m.put("sessions", report.sessions);
        m.put("mirrorSizeText", TextUtil.humanSize(report.mirrorBytes));
        return m;
    }

    /** 清理策略说明，界面上直接展示给同事看。 */
    @GetMapping("/policy")
    public Map<String, Object> policy() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ttlDays", props.getWorkspace().getTtlDays());
        m.put("projectQuotaMb", props.getWorkspace().getProjectQuotaMb());
        m.put("totalQuotaMb", props.getWorkspace().getTotalQuotaMb());
        m.put("maxCount", props.getWorkspace().getMaxCount());
        m.put("cleanupCron", props.getWorkspace().getCleanupCron());
        m.put("attachmentTtlDays", props.getAttachment().getTtlDays());
        List<String> rules = new ArrayList<String>();
        rules.add("空间按「项目」共享：同一个项目下不管多少人，只有一份代码副本，不会重复占用磁盘。");
        rules.add("切换分支只是在共享副本里 checkout，不会新建空间。");
        rules.add("切分支会改写这份共享副本；提问不会 —— 提问只读，且永远不会自动切分支。");
        rules.add("有人正在提问时：切分支与「拉取代码」会被拒绝，清理任务跳过这个空间（提问不受任何排队限制，同项目可以多人同时问）。");
        rules.add("连续 " + props.getWorkspace().getTtlDays() + " 天没有访问的空间，定时任务会自动删除。");
        rules.add("空间总数量超过 " + props.getWorkspace().getMaxCount() + " 个，或总占用超过 "
                + props.getWorkspace().getTotalQuotaMb() + " MB 时，从最久未使用的开始淘汰。");
        rules.add("日志附件保留 " + props.getAttachment().getTtlDays() + " 天，到期清理。");
        rules.add("例外：提问时真的用过的那几份日志（进了某次分析）会被审计记录引用，永久保留不清理 —— "
                + "「操作审计」的详情里可以直接把它们下载回来。");
        rules.add("磁盘上存在但注册表里没有的目录会被当作垃圾一并清掉。");
        m.put("rules", rules);
        return m;
    }

    /** 当前项目共享空间的明细，方便排查问题。 */
    @GetMapping("/detail")
    public List<Map<String, Object>> raw(HttpServletRequest request) {
        sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Workspace ws : workspaceService.listByProject(project.getId())) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("repoKey", ws.getRepoKey());
            m.put("branch", ws.getBranch());
            m.put("status", ws.getStatus());
            m.put("path", ws.getPath());
            m.put("sizeBytes", ws.getSizeBytes());
            m.put("sizeText", TextUtil.humanSize(ws.getSizeBytes() == null ? 0L : ws.getSizeBytes()));
            m.put("lastAccessAt", ws.getLastAccessAt());
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> ok(String message) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        m.put("message", message);
        return m;
    }
}
