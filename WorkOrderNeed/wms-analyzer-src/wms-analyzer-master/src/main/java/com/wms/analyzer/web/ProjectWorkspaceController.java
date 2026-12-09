package com.wms.analyzer.web;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.ProjectRepo;
import com.wms.analyzer.domain.Workspace;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.service.GitService;
import com.wms.analyzer.service.ProjectService;
import com.wms.analyzer.service.WorkspaceService;
import com.wms.analyzer.util.TextUtil;

/**
 * 「当前项目」视角：这个项目绑定了哪些仓库、允许哪些分支、共享空间现在是什么状态。
 *
 * <p>用户进入项目后只在这里切分支 —— 分支选项来自项目绑定，不可能切到没被允许的分支上。
 */
@RestController
@RequestMapping("/api/project")
public class ProjectWorkspaceController {

    private static final Logger log = LoggerFactory.getLogger(ProjectWorkspaceController.class);

    private final ProjectService projectService;
    private final WorkspaceService workspaceService;
    private final GitProjectRepository gitProjectRepository;
    private final GitService gitService;
    private final SessionSupport sessionSupport;

    public ProjectWorkspaceController(ProjectService projectService,
                                      WorkspaceService workspaceService,
                                      GitProjectRepository gitProjectRepository,
                                      GitService gitService,
                                      SessionSupport sessionSupport) {
        this.projectService = projectService;
        this.workspaceService = workspaceService;
        this.gitProjectRepository = gitProjectRepository;
        this.gitService = gitService;
        this.sessionSupport = sessionSupport;
    }

    /** 当前项目总览：本项目可用仓库 + 每个仓库允许的分支 + 空间里当前所在分支。 */
    @GetMapping("/overview")
    public Map<String, Object> overview(HttpServletRequest request) {
        sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        return describe(project);
    }

    /** 切换该仓库在当前项目共享空间里的分支。 */
    @PostMapping("/repo/{repoKey}/select")
    public Map<String, Object> select(@PathVariable String repoKey,
                                      @RequestBody Map<String, String> body,
                                      HttpServletRequest request) throws Exception {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        String branch = TextUtil.trimToNull(body == null ? null : body.get("branch"));
        if (branch == null) {
            throw new IllegalArgumentException("请选择分支");
        }
        ProjectRepo bound = projectService.repoOf(project.getId(), repoKey);
        if (bound == null) {
            throw new IllegalArgumentException("本项目没有绑定仓库「" + repoKey + "」");
        }
        List<String> allowed = ProjectService.parseBranches(bound.getAllowedBranches());
        if (!allowed.contains(branch)) {
            throw new IllegalArgumentException("分支「" + branch + "」不在本项目允许的范围内，请从列表中选择");
        }
        GitProject repo = gitProjectRepository.findByProjectKey(repoKey)
                .orElseThrow(() -> new IllegalArgumentException("仓库不存在: " + repoKey));
        if (TextUtil.isBlank(repo.getRepoUrl())) {
            throw new IllegalStateException("仓库 [" + repo.getDisplayName() + "] 还没有配置 GitLab 地址，请让系统管理员处理。");
        }

        // 切分支会就地 checkout 改写工作副本：有人的分析正在读它时，明确拒绝，
        // 而不是等 30 秒再失败 —— 分析现在不持锁，判断"有没有人在读"看这里。
        requireNoActiveAsk(project.getId(), "切换分支");
        boolean locked = workspaceService.acquire(project.getId(), 30);
        if (!locked) {
            throw new IllegalStateException("有人正在同步这个项目的代码或切换分支，请稍等几秒再切"
                    + "（同一时刻只允许一个人改写共享代码副本）。");
        }
        try {
            workspaceService.checkProjectQuota(project.getId());
            gitService.syncMirror(repo);
            Workspace ws = workspaceService.prepare(project, repo, branch);
            // 谁把哪个项目的哪个仓库切到了哪个分支（改写明细与耗时由 WorkspaceService 记）
            log.info("账号 {}「{}」把项目 {}「{}」的仓库 {} 切到分支 {}",
                    user.getId(), user.getUsername(), project.getProjectKey(), project.getId(),
                    repoKey, ws.getBranch());
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("success", Boolean.TRUE);
            m.put("repoKey", repoKey);
            m.put("branch", ws.getBranch());
            m.put("status", ws.getStatus());
            m.put("statusMessage", ws.getStatusMessage());
            m.put("sizeText", TextUtil.humanSize(ws.getSizeBytes() == null ? 0L : ws.getSizeBytes()));
            return m;
        } finally {
            workspaceService.release(project.getId());
        }
    }

    /**
     * 有人正在这个项目上提问吗？有就拒绝"会改写工作副本"的操作。
     *
     * <p>提问现在是只读且不持锁的（同项目可以多人并行），所以改写工作副本的动作必须自己让路：
     * 否则正在跑的分析会读到被换掉一半的代码。等几秒钟再点一次，或让对方在问答页点「停止」。
     */
    private void requireNoActiveAsk(Long projectId, String action) {
        if (workspaceService.isAskActive(projectId)) {
            throw new IllegalStateException("这个项目上有人正在提问，" + action
                    + "会把他正在读的代码换掉。请等这次分析结束后再操作（他可以在问答页点「停止」提前结束）。");
        }
    }

    /**
     * 用户手动「拉取代码」：把本项目绑定的仓库都从 GitLab 拉一次，并把共享代码副本硬对齐到最新提交。
     *
     * <p>和提问时的自动同步的区别：提问只保证镜像是最新的（工作副本沿用现有那份），
     * 这里连工作副本一起强制重新 fetch + reset，所以点完之后下一次提问读到的就是最新代码。
     */
    @PostMapping("/sync")
    public Map<String, Object> sync(HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        List<ProjectRepo> bound = projectService.reposOf(project.getId());
        if (bound.isEmpty()) {
            throw new IllegalStateException("这个项目还没有绑定仓库与分支，请让系统管理员到「项目与分支」里配置。");
        }

        requireNoActiveAsk(project.getId(), "拉取代码");
        boolean locked;
        try {
            locked = workspaceService.acquire(project.getId(), 30);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("拉取代码被中断（服务可能正在停止），请稍后重试。");
        }
        if (!locked) {
            throw new IllegalStateException("有人正在同步这个项目的代码或切换分支，请稍等几秒再拉取"
                    + "（同一时刻只允许一个人改写共享代码副本）。");
        }
        long t0 = System.currentTimeMillis();
        int okCount = 0;
        int failedCount = 0;
        int skippedCount = 0;
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        try {
            workspaceService.checkProjectQuota(project.getId());
            for (ProjectRepo pr : bound) {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("repoKey", pr.getRepoKey());
                GitProject repo = gitProjectRepository.findByProjectKey(pr.getRepoKey()).orElse(null);
                item.put("displayName", repo == null ? pr.getRepoKey() : repo.getDisplayName());

                List<String> allowed = ProjectService.parseBranches(pr.getAllowedBranches());
                String branch = pickBranch(project, pr, allowed);
                if (repo == null || !Boolean.TRUE.equals(repo.getEnabled()) || TextUtil.isBlank(repo.getRepoUrl())) {
                    item.put("ok", Boolean.FALSE);
                    item.put("skipped", Boolean.TRUE);
                    item.put("message", "仓库没配置 GitLab 地址或已停用，跳过");
                    skippedCount++;
                    results.add(item);
                    continue;
                }
                if (branch == null) {
                    item.put("ok", Boolean.FALSE);
                    item.put("skipped", Boolean.TRUE);
                    item.put("message", "本项目还没给它绑定任何分支，跳过");
                    skippedCount++;
                    results.add(item);
                    continue;
                }
                item.put("branch", branch);
                try {
                    gitService.syncMirror(repo);
                    Workspace ws = workspaceService.prepare(project, repo, branch, true);
                    item.put("ok", Boolean.TRUE);
                    item.put("head", gitService.headCommitInfo(Paths.get(ws.getPath())));
                    item.put("message", "已更新到最新");
                    okCount++;
                } catch (Exception e) {
                    item.put("ok", Boolean.FALSE);
                    item.put("message", GitService.rootMessage(e));
                    failedCount++;
                }
                results.add(item);
            }
        } finally {
            workspaceService.release(project.getId());
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        // 谁拉了哪个项目的代码、这次结果如何（逐个仓库的同步明细由 GitService / WorkspaceService 各自记）
        log.info("账号 {}「{}」拉取项目 {}「{}」的代码：成功 {} 个仓库、失败 {} 个、跳过 {} 个、耗时 {} ms",
                user.getId(), user.getUsername(), project.getProjectKey(), project.getId(),
                okCount, failedCount, skippedCount, System.currentTimeMillis() - t0);
        out.put("repos", results);
        out.put("okCount", okCount);
        out.put("failedCount", failedCount);
        out.put("skippedCount", skippedCount);
        out.put("message", "已更新 " + okCount + " 个仓库"
                + (failedCount > 0 ? "，" + failedCount + " 个失败" : "")
                + (skippedCount > 0 ? "，" + skippedCount + " 个跳过" : ""));
        return out;
    }

    /** 这次拉取用哪个分支：共享副本所在的分支优先，其次项目里给它配的默认分支，最后允许列表的第一个。 */
    private String pickBranch(BizProject project, ProjectRepo pr, List<String> allowed) {
        if (allowed.isEmpty()) {
            return null;
        }
        Workspace ws = workspaceService.find(project.getId(), pr.getRepoKey());
        String current = ws == null ? null : TextUtil.trimToNull(ws.getBranch());
        if (current != null && allowed.contains(current)) {
            return current;
        }
        String def = TextUtil.trimToNull(pr.getDefaultBranch());
        if (def != null && allowed.contains(def)) {
            return def;
        }
        return allowed.get(0);
    }

    /** 某个仓库在共享空间里的状态。 */
    @GetMapping("/repo/{repoKey}/status")
    public Map<String, Object> status(@PathVariable String repoKey, HttpServletRequest request) {
        sessionSupport.require(request);
        BizProject project = sessionSupport.requireProject(request);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        Workspace ws = workspaceService.find(project.getId(), repoKey);
        if (ws == null) {
            m.put("ready", Boolean.FALSE);
            m.put("message", "尚未切换到任何分支");
            return m;
        }
        boolean exists = ws.getPath() != null && Files.exists(Paths.get(ws.getPath()));
        m.put("ready", exists && WorkspaceService.STATUS_READY.equals(ws.getStatus()));
        m.put("branch", ws.getBranch());
        m.put("status", ws.getStatus());
        m.put("statusMessage", ws.getStatusMessage());
        m.put("sizeText", TextUtil.humanSize(ws.getSizeBytes() == null ? 0L : ws.getSizeBytes()));
        m.put("lastAccessAt", ws.getLastAccessAt());
        return m;
    }

    private Map<String, Object> describe(BizProject project) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", project.getId());
        m.put("projectKey", project.getProjectKey());
        m.put("displayName", project.getDisplayName());
        m.put("description", project.getDescription());
        m.put("spaceKey", project.getSpaceKey());

        List<Map<String, Object>> repos = new ArrayList<Map<String, Object>>();
        for (ProjectRepo pr : projectService.reposOf(project.getId())) {
            GitProject repo = gitProjectRepository.findByProjectKey(pr.getRepoKey()).orElse(null);
            Workspace ws = workspaceService.find(project.getId(), pr.getRepoKey());
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("repoKey", pr.getRepoKey());
            item.put("displayName", repo == null ? pr.getRepoKey() : repo.getDisplayName());
            item.put("allowedBranches", ProjectService.parseBranches(pr.getAllowedBranches()));
            item.put("defaultBranch", pr.getDefaultBranch());
            item.put("configured", repo != null && !TextUtil.isBlank(repo.getRepoUrl()));
            item.put("mirrorReady", repo != null && Files.exists(gitService.mirrorDir(pr.getRepoKey()).resolve("HEAD")));
            item.put("currentBranch", ws == null ? null : ws.getBranch());
            item.put("status", ws == null ? null : ws.getStatus());
            item.put("statusMessage", ws == null ? null : ws.getStatusMessage());
            item.put("sizeText", ws == null ? null
                    : TextUtil.humanSize(ws.getSizeBytes() == null ? 0L : ws.getSizeBytes()));
            repos.add(item);
        }
        m.put("repos", repos);
        m.put("branchPool", projectService.branchesOf(project.getId()));
        return m;
    }
}
