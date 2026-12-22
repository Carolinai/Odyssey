package com.wms.analyzer.web;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.ProjectRepo;
import com.wms.analyzer.domain.Role;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.service.AccountService;
import com.wms.analyzer.service.AuditService;
import com.wms.analyzer.service.BranchInfo;
import com.wms.analyzer.service.GitService;
import com.wms.analyzer.service.ProjectMemberPolicy;
import com.wms.analyzer.service.ProjectService;
import com.wms.analyzer.util.TextUtil;

/**
 * 业务项目与「项目 ↔ 仓库 ↔ 允许分支 ↔ 成员」的绑定管理。
 *
 * <p>能做什么：
 * <ul>
 *   <li><b>系统管理员</b>：新建 / 修改 / 删除项目，绑定仓库与分支，调整任何项目的成员；</li>
 *   <li><b>项目经理</b>：调整<b>自己名下项目</b>绑定的分支与成员（改不了系统管理员账号的绑定，也不能把自己移出去）；</li>
 *   <li>其他人：只能读到自己被绑定的项目。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private static final Logger log = LoggerFactory.getLogger(ProjectController.class);

    private final ProjectService projectService;
    private final AccountService accountService;
    private final GitProjectRepository gitProjectRepository;
    private final GitService gitService;
    private final AuditService auditService;
    private final SessionSupport sessionSupport;

    public ProjectController(ProjectService projectService,
                             AccountService accountService,
                             GitProjectRepository gitProjectRepository,
                             GitService gitService,
                             AuditService auditService,
                             SessionSupport sessionSupport) {
        this.projectService = projectService;
        this.accountService = accountService;
        this.gitProjectRepository = gitProjectRepository;
        this.gitService = gitService;
        this.auditService = auditService;
        this.sessionSupport = sessionSupport;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (BizProject p : accountService.projectsOf(user)) {
            out.add(describeBrief(p));
        }
        return out;
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable Long id, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        BizProject p = projectService.require(id);
        if (!accountService.canEnter(user, id)) {
            throw new SessionSupport.ForbiddenException("你没有被绑定到这个项目");
        }
        return describeFull(p);
    }

    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        Long id = WebParams.id(body, "id");
        BizProject p;
        if (id == null) {
            p = projectService.create(WebParams.str(body, "projectKey"), WebParams.str(body, "displayName"),
                    WebParams.str(body, "description"));
            log.info("账号 {}「{}」新建项目：id={}、标识={}、名称={}、启用={}",
                    admin.getId(), admin.getUsername(), p.getId(), p.getProjectKey(),
                    p.getDisplayName(), p.getEnabled());
        } else {
            // update 只改请求体里出现的那几项，这里先把"提交了哪几项"记下来（读请求体，不额外查库）
            String newName = WebParams.str(body, "displayName");
            String newDesc = WebParams.str(body, "description");
            Boolean newEnabled = WebParams.bool(body, "enabled");
            Integer newSort = WebParams.integer(body, "sortOrder");
            p = projectService.update(id, newName, newDesc, newEnabled, newSort);
            log.info("账号 {}「{}」修改项目：id={}、标识={}、名称={}、启用={}、排序={}"
                            + "（本次提交的字段：名称 {}、说明 {}、启用 {}、排序 {}）",
                    admin.getId(), admin.getUsername(), p.getId(), p.getProjectKey(), p.getDisplayName(),
                    p.getEnabled(), p.getSortOrder(),
                    newName != null, newDesc != null, newEnabled != null, newSort != null);
        }
        return describeFull(p);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 只为日志先读一眼删除对象（删完就查不到它的标识与名称了）；这次读不影响删除本身的行为
        BizProject before = projectService.find(id);
        projectService.delete(id);
        log.info("账号 {}「{}」删除项目：id={}、标识={}、名称={}",
                admin.getId(), admin.getUsername(), id,
                before == null ? "（库里没有这条记录）" : before.getProjectKey(),
                before == null ? "-" : before.getDisplayName());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    // ------------------------------------------------------------ 仓库与分支绑定

    /** 绑定/更新「项目用了哪个仓库、允许哪些分支」。 */
    @PostMapping("/{id}/repos")
    public Map<String, Object> saveRepo(@PathVariable Long id,
                                        @RequestBody Map<String, Object> body,
                                        HttpServletRequest request) {
        BizProject p = projectService.require(id);
        // 权限与"是谁"一次拿到：requireBranchManager 返回的正是判权时读到的那个账号
        AppUser me = sessionSupport.requireBranchManager(request, p);
        String repoKey = WebParams.str(body, "repoKey");
        String allowedRaw = WebParams.str(body, "allowedBranches");
        List<String> before = boundBranches(id, repoKey); // 只为日志读一眼绑定前的分支集合
        projectService.saveRepo(id, repoKey, allowedRaw, WebParams.str(body, "defaultBranch"));
        log.info("账号 {}「{}」{}项目 {}「{}」的仓库绑定：仓库 {}、允许分支 {} → {}",
                me.getId(), me.getUsername(), before.isEmpty() ? "新增" : "更新",
                p.getProjectKey(), p.getId(), repoKey, before, ProjectService.parseBranches(allowedRaw));
        return describeFull(p);
    }

    @DeleteMapping("/{id}/repos/{repoKey}")
    public Map<String, Object> deleteRepo(@PathVariable Long id, @PathVariable String repoKey,
                                          HttpServletRequest request) {
        BizProject p = projectService.require(id);
        // 权限与"是谁"一次拿到（见 SessionSupport.requireBranchManager 的返回值说明）
        AppUser me = sessionSupport.requireBranchManager(request, p);
        List<String> before = boundBranches(id, repoKey); // 只为日志读一眼解绑前的分支集合
        projectService.deleteRepo(id, repoKey);
        if (!before.isEmpty()) {
            log.info("账号 {}「{}」解绑项目 {}「{}」的仓库：仓库 {}、允许分支 {} → 已解绑",
                    me.getId(), me.getUsername(), p.getProjectKey(), p.getId(), repoKey, before);
        }
        return describeFull(p);
    }

    /**
     * 一次性保存多个仓库的分支绑定：后端 / PC / PDA 在同一个弹窗里配好、一次提交。
     *
     * <p>请求体形如 {@code {"repos":[{"repoKey":"backend","allowedBranches":["master","dev"],
     * "defaultBranch":"master"}],"removeRepoKeys":["pda"]}}。
     */
    @PostMapping("/{id}/repos/batch")
    public Map<String, Object> saveReposBatch(@PathVariable Long id,
                                              @RequestBody(required = false) Map<String, Object> body,
                                              HttpServletRequest request) {
        BizProject p = projectService.require(id);
        // 权限与"是谁"一次拿到（同上）
        AppUser me = sessionSupport.requireBranchManager(request, p);

        List<ProjectService.RepoBinding> bindings = new ArrayList<ProjectService.RepoBinding>();
        Object rawRepos = body == null ? null : body.get("repos");
        if (rawRepos instanceof List) {
            for (Object o : (List<?>) rawRepos) {
                if (!(o instanceof Map)) {
                    continue;
                }
                Map<?, ?> item = (Map<?, ?>) o;
                bindings.add(new ProjectService.RepoBinding(
                        str(item.get("repoKey")),
                        strList(item.get("allowedBranches")),
                        str(item.get("defaultBranch"))));
            }
        }
        List<String> removeKeys = strList(body == null ? null : body.get("removeRepoKeys"));
        if (bindings.isEmpty() && removeKeys.isEmpty()) {
            throw new IllegalArgumentException("没有任何要保存的改动");
        }
        // 只为日志先读一眼改动前的分支集合（saveBindings 落库后就读不到旧值了）；只是读，不影响保存行为
        Map<String, List<String>> before = new LinkedHashMap<String, List<String>>();
        Set<String> savedKeys = new LinkedHashSet<String>();
        for (ProjectService.RepoBinding b : bindings) {
            savedKeys.add(b.getRepoKey());
            before.put(b.getRepoKey(), boundBranches(id, b.getRepoKey()));
        }
        for (String key : removeKeys) {
            if (!savedKeys.contains(key) && !before.containsKey(key)) {
                before.put(key, boundBranches(id, key));
            }
        }
        projectService.saveBindings(id, bindings, removeKeys);
        for (ProjectService.RepoBinding b : bindings) {
            log.info("账号 {}「{}」项目 {}「{}」的仓库 {} 允许分支 {} → {}",
                    me.getId(), me.getUsername(), p.getProjectKey(), p.getId(), b.getRepoKey(),
                    before.get(b.getRepoKey()), b.getBranches());
        }
        for (String key : removeKeys) {
            List<String> old = before.get(key);
            // 既在 bindings 里又在删除清单里的以 bindings 为准（与服务层同一口径），那种情况不算解绑
            if (savedKeys.contains(key) || old == null || old.isEmpty()) {
                continue;
            }
            log.info("账号 {}「{}」解绑项目 {}「{}」的仓库：仓库 {}、允许分支 {} → 已解绑",
                    me.getId(), me.getUsername(), p.getProjectKey(), p.getId(), key, old);
        }
        return describeFull(p);
    }

    /** 某个仓库在项目里当前绑定的分支集合，只给上面的日志用（纯读，不改任何状态）。 */
    private List<String> boundBranches(Long projectId, String repoKey) {
        String key = TextUtil.trimToNull(repoKey);
        if (key == null) {
            return new ArrayList<String>();
        }
        ProjectRepo pr = projectService.repoOf(projectId, key);
        return pr == null ? new ArrayList<String>() : ProjectService.parseBranches(pr.getAllowedBranches());
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static List<String> strList(Object o) {
        List<String> out = new ArrayList<String>();
        if (o instanceof List) {
            for (Object item : (List<?>) o) {
                if (item != null) {
                    out.add(String.valueOf(item));
                }
            }
        } else if (o != null) {
            // 也接受逗号 / 换行分隔的字符串写法
            out.addAll(ProjectService.parseBranches(String.valueOf(o)));
        }
        return out;
    }

    /** 仓库的真实分支清单，供管理员勾选要绑定的分支。 */
    @GetMapping("/{id}/repos/{repoKey}/branches")
    public Map<String, Object> repoBranches(@PathVariable Long id, @PathVariable String repoKey,
                                            @RequestParam(value = "keyword", required = false) String keyword,
                                            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit,
                                            HttpServletRequest request) throws Exception {
        BizProject p = projectService.require(id);
        sessionSupport.requireBranchManager(request, p);
        GitProject repo = gitProjectRepository.findByProjectKey(repoKey)
                .orElseThrow(() -> new IllegalArgumentException("仓库不存在: " + repoKey));

        ProjectRepo bound = projectService.repoOf(id, repoKey);
        List<String> allowed = ProjectService.parseBranches(bound == null ? null : bound.getAllowedBranches());

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        boolean mirrorReady = Files.exists(gitService.mirrorDir(repoKey).resolve("HEAD"));
        result.put("hasLocalMirror", mirrorReady);
        result.put("allowedBranches", allowed);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        if (mirrorReady) {
            for (BranchInfo b : gitService.listBranches(repoKey, keyword, limit)) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("name", b.getName());
                m.put("selected", allowed.contains(b.getName()));
                m.put("commitId", b.getShortCommitId());
                m.put("commitTime", b.getCommitTime());
                m.put("author", b.getAuthor());
                m.put("subject", b.getSubject());
                m.put("defaultBranch", b.isDefaultBranch());
                items.add(m);
            }
        }
        result.put("items", items);
        result.put("repoName", repo.getDisplayName());
        result.put("defaultBranch", repo.getDefaultBranch());
        return result;
    }

    // ------------------------------------------------------------ 项目成员
    //
    // 权限与「项目 ↔ 仓库 ↔ 分支」完全一致：系统管理员，或本项目的项目经理（requireBranchManager）。
    // 两条边界在服务端拦：项目经理改不了系统管理员账号的绑定，也不能把自己移出项目。

    /**
     * 成员名单 + 可加入的人。
     *
     * <p>{@code canRemove / removeHint} 由服务端算好，前端照着显示；保存时还会再校验一次。
     */
    @GetMapping("/{id}/members")
    public Map<String, Object> members(@PathVariable Long id, HttpServletRequest request) {
        AppUser me = requireMemberManager(id, request);
        return describeMembers(me, projectService.require(id));
    }

    /** 把一个或多个账号加入这个项目（只加这个项目，他们在别的项目的绑定不动）。 */
    @PostMapping("/{id}/users")
    public Map<String, Object> bindUsers(@PathVariable Long id,
                                         @RequestBody Map<String, Object> body,
                                         HttpServletRequest request) {
        AppUser me = requireMemberManager(id, request);
        BizProject p = projectService.require(id);
        List<Long> userIds = WebParams.longList(body, "userIds");
        if (userIds.isEmpty()) {
            throw new IllegalArgumentException("没有指明要加入哪个账号");
        }
        boolean meAdmin = accountService.isSystemAdmin(me.getId());

        // 先把这一批全部校验完再落库：不允许"加一半报错一半"
        List<AppUser> targets = new ArrayList<AppUser>();
        for (Long userId : new LinkedHashSet<Long>(userIds)) {
            AppUser target = accountService.requireUser(userId);
            ProjectMemberPolicy.Verdict verdict = ProjectMemberPolicy.checkAdd(meAdmin,
                    accountService.isSystemAdmin(target.getId()),
                    Boolean.TRUE.equals(target.getEnabled()));
            if (!verdict.isAllowed()) {
                if (verdict.isByAuthority()) {
                    throw new SessionSupport.ForbiddenException(verdict.getMessage());
                }
                throw new IllegalArgumentException("账号「" + target.getUsername() + "」" + verdict.getMessage());
            }
            targets.add(target);
        }

        List<String> added = new ArrayList<String>();
        for (AppUser target : targets) {
            if (accountService.isBoundTo(target.getId(), p.getId())) {
                continue;
            }
            accountService.setMembership(target.getId(), p.getId(), true);
            added.add(target.getDisplayName() + "（" + target.getUsername() + "）");
            auditService.recordSetting(me.getDisplayName(), me.getId(),
                    "项目「" + p.getDisplayName() + "」加入成员：" + target.getDisplayName()
                            + "（" + target.getUsername() + "）",
                    "项目成员变更");
            // 审计表之外再在运行日志留一行：谁把谁加进了哪个项目
            log.info("账号 {}「{}」把账号 {}「{}」加入项目 {}「{}」",
                    me.getId(), me.getUsername(), target.getId(), target.getUsername(),
                    p.getProjectKey(), p.getId());
        }

        Map<String, Object> out = describeMembers(me, p);
        out.put("success", Boolean.TRUE);
        out.put("message", added.isEmpty()
                ? "选中的账号本来就在这个项目里，没有变化"
                : "已加入本项目：" + join(added));
        return out;
    }

    /** 把一个账号移出这个项目（只解除这一个项目的绑定）。 */
    @DeleteMapping("/{id}/users/{userId}")
    public Map<String, Object> unbindUser(@PathVariable Long id, @PathVariable Long userId,
                                          HttpServletRequest request) {
        AppUser me = requireMemberManager(id, request);
        BizProject p = projectService.require(id);
        AppUser target = accountService.requireUser(userId);
        boolean meAdmin = accountService.isSystemAdmin(me.getId());

        ProjectMemberPolicy.Verdict verdict = ProjectMemberPolicy.checkRemove(meAdmin,
                accountService.isSystemAdmin(target.getId()), target.getId().equals(me.getId()));
        if (!verdict.isAllowed()) {
            throw new SessionSupport.ForbiddenException(verdict.getMessage());
        }

        accountService.setMembership(target.getId(), p.getId(), false);
        auditService.recordSetting(me.getDisplayName(), me.getId(),
                "项目「" + p.getDisplayName() + "」移出成员：" + target.getDisplayName()
                        + "（" + target.getUsername() + "）",
                "项目成员变更");
        // 审计表之外再在运行日志留一行：谁把谁移出了哪个项目
        log.info("账号 {}「{}」把账号 {}「{}」移出项目 {}「{}」",
                me.getId(), me.getUsername(), target.getId(), target.getUsername(),
                p.getProjectKey(), p.getId());

        Map<String, Object> out = describeMembers(me, p);
        out.put("success", Boolean.TRUE);
        out.put("message", "已把「" + target.getDisplayName() + "」移出本项目「" + p.getDisplayName() + "」");
        return out;
    }

    /** 必须是系统管理员或本项目的项目经理。 */
    private AppUser requireMemberManager(Long projectId, HttpServletRequest request) {
        // 判权与"是谁"一次拿到（requireBranchManager 的返回值就是判权时读到的账号）
        return sessionSupport.requireBranchManager(request, projectService.require(projectId));
    }

    private Map<String, Object> describeMembers(AppUser me, BizProject project) {
        boolean meAdmin = accountService.isSystemAdmin(me.getId());
        Set<Long> memberIds = new LinkedHashSet<Long>();
        List<Map<String, Object>> members = new ArrayList<Map<String, Object>>();
        for (AppUser u : accountService.usersOfProject(project.getId())) {
            memberIds.add(u.getId());
            Map<String, Object> item = briefUser(u);
            boolean targetAdmin = accountService.isSystemAdmin(u.getId());
            boolean isSelf = u.getId().equals(me.getId());
            item.put("isAdmin", Boolean.valueOf(targetAdmin));
            item.put("isSelf", Boolean.valueOf(isSelf));
            item.put("canRemove", Boolean.valueOf(ProjectMemberPolicy.canRemove(meAdmin, targetAdmin, isSelf)));
            item.put("removeHint", ProjectMemberPolicy.removeHint(meAdmin, targetAdmin, isSelf));
            members.add(item);
        }

        List<Map<String, Object>> candidates = new ArrayList<Map<String, Object>>();
        for (AppUser u : accountService.allUsers()) {
            if (memberIds.contains(u.getId())) {
                continue;
            }
            if (accountService.isSystemAdmin(u.getId())) {
                continue; // 系统管理员本来就能进全部项目，不需要绑定
            }
            if (!Boolean.TRUE.equals(u.getEnabled())) {
                continue; // 已停用的账号先启用再说
            }
            candidates.add(briefUser(u));
        }

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("projectId", project.getId());
        m.put("projectName", project.getDisplayName());
        m.put("selfId", me.getId());
        m.put("isAdmin", Boolean.valueOf(meAdmin));
        m.put("members", members);
        m.put("candidates", candidates);
        return m;
    }

    private Map<String, Object> briefUser(AppUser u) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("id", u.getId());
        item.put("username", u.getUsername());
        item.put("displayName", u.getDisplayName() == null ? u.getUsername() : u.getDisplayName());
        List<String> roleNames = new ArrayList<String>();
        for (Role r : accountService.rolesOf(u.getId())) {
            roleNames.add(r.getName());
        }
        item.put("roleNames", join(roleNames));
        item.put("enabled", u.getEnabled());
        return item;
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(part);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 视图

    private Map<String, Object> describeBrief(BizProject p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", p.getId());
        m.put("projectKey", p.getProjectKey());
        m.put("displayName", p.getDisplayName());
        m.put("description", p.getDescription());
        m.put("enabled", p.getEnabled());
        m.put("spaceKey", p.getSpaceKey());
        m.put("repoCount", projectService.reposOf(p.getId()).size());
        m.put("branchCount", projectService.branchesOf(p.getId()).size());
        return m;
    }

    private Map<String, Object> describeFull(BizProject p) {
        Map<String, Object> m = describeBrief(p);
        List<Map<String, Object>> repos = new ArrayList<Map<String, Object>>();
        for (ProjectRepo pr : projectService.reposOf(p.getId())) {
            GitProject repo = gitProjectRepository.findByProjectKey(pr.getRepoKey()).orElse(null);
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("repoKey", pr.getRepoKey());
            item.put("displayName", repo == null ? pr.getRepoKey() : repo.getDisplayName());
            item.put("repoUrl", repo == null ? "" : repo.getRepoUrl());
            item.put("repoConfigured", repo != null && !TextUtil.isBlank(repo.getRepoUrl()));
            item.put("allowedBranches", ProjectService.parseBranches(pr.getAllowedBranches()));
            item.put("defaultBranch", pr.getDefaultBranch());
            item.put("mirrorReady", Files.exists(gitService.mirrorDir(pr.getRepoKey()).resolve("HEAD")));
            repos.add(item);
        }
        m.put("repos", repos);

        List<Map<String, Object>> users = new ArrayList<Map<String, Object>>();
        for (AppUser u : accountService.usersOfProject(p.getId())) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", u.getId());
            item.put("username", u.getUsername());
            item.put("displayName", u.getDisplayName());
            users.add(item);
        }
        m.put("users", users);
        return m;
    }
}
