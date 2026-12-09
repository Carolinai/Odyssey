package com.wms.analyzer.service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.ChatSession;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.ProjectRepo;
import com.wms.analyzer.domain.Workspace;
import com.wms.analyzer.repository.BizProjectRepository;
import com.wms.analyzer.repository.ChatMessageRepository;
import com.wms.analyzer.repository.ChatSessionRepository;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.repository.ProjectRepoRepository;
import com.wms.analyzer.repository.UserProjectRefRepository;
import com.wms.analyzer.repository.WorkspaceRepository;
import com.wms.analyzer.util.TextUtil;

/**
 * 业务项目的定义与「项目 ↔ 仓库 ↔ 允许分支」的绑定。
 *
 * <p>分支清单是提问的准入清单：用户进入项目后，分支下拉里只出现这里列出的项，
 * 从源头上避免有人在无关分支上提问、得出对不上号的结论。
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    private final BizProjectRepository projectRepository;
    private final ProjectRepoRepository projectRepoRepository;
    private final GitProjectRepository gitProjectRepository;
    private final UserProjectRefRepository userProjectRefRepository;
    private final WorkspaceRepository workspaceRepository;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final AttachmentService attachmentService;
    private final GitService gitService;
    private final WorkspaceService workspaceService;

    public ProjectService(BizProjectRepository projectRepository,
                          ProjectRepoRepository projectRepoRepository,
                          GitProjectRepository gitProjectRepository,
                          UserProjectRefRepository userProjectRefRepository,
                          WorkspaceRepository workspaceRepository,
                          ChatSessionRepository sessionRepository,
                          ChatMessageRepository messageRepository,
                          AttachmentService attachmentService,
                          GitService gitService,
                          WorkspaceService workspaceService) {
        this.projectRepository = projectRepository;
        this.projectRepoRepository = projectRepoRepository;
        this.gitProjectRepository = gitProjectRepository;
        this.userProjectRefRepository = userProjectRefRepository;
        this.workspaceRepository = workspaceRepository;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.attachmentService = attachmentService;
        this.gitService = gitService;
        this.workspaceService = workspaceService;
    }

    // ------------------------------------------------------------ 项目

    public List<BizProject> list() {
        return projectRepository.findAllByOrderBySortOrderAscIdAsc();
    }

    public BizProject find(Long id) {
        return id == null ? null : projectRepository.findById(id).orElse(null);
    }

    public BizProject require(Long id) {
        BizProject p = find(id);
        if (p == null) {
            throw new IllegalArgumentException("项目不存在或已被删除");
        }
        return p;
    }

    @Transactional
    public BizProject create(String projectKey, String displayName, String description) {
        String key = TextUtil.trimToNull(projectKey);
        if (key == null) {
            throw new IllegalArgumentException("项目标识不能为空（例如 wms-prod）");
        }
        if (key.length() > 64) {
            throw new IllegalArgumentException("项目标识太长了（最多 64 个字符）");
        }
        if (projectRepository.findByProjectKey(key).isPresent()) {
            throw new IllegalArgumentException("项目标识「" + key + "」已存在");
        }
        Date now = new Date();
        BizProject p = new BizProject();
        p.setProjectKey(key);
        p.setDisplayName(TextUtil.trimToNull(displayName) == null ? key : displayName.trim());
        p.setDescription(hintOf(description));
        p.setSpaceKey(spaceKeyOf(key));
        p.setEnabled(Boolean.TRUE);
        p.setSortOrder((int) (projectRepository.count() + 1));
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        return projectRepository.save(p);
    }

    @Transactional
    public BizProject update(Long id, String displayName, String description, Boolean enabled, Integer sortOrder) {
        BizProject p = require(id);
        if (displayName != null) {
            p.setDisplayName(TextUtil.trimToNull(displayName) == null ? p.getProjectKey() : displayName.trim());
        }
        if (description != null) {
            p.setDescription(hintOf(description));
        }
        if (enabled != null) {
            p.setEnabled(enabled);
        }
        if (sortOrder != null) {
            p.setSortOrder(sortOrder);
        }
        if (TextUtil.isBlank(p.getSpaceKey())) {
            p.setSpaceKey(spaceKeyOf(p.getProjectKey()));
        }
        p.setUpdatedAt(new Date());
        return projectRepository.save(p);
    }

    /**
     * 项目说明 = 「本项目常用套路」，会整段注入系统提示词（见 {@code PromptFactory}）。
     *
     * <p>列宽 512 是既定 schema，{@code ddl-auto: update} 不会去改已有列的宽度，
     * 所以这里直接按 512 截断：宁可存下前半段，也不要让用户多写几十个字就撞上数据库报错（500）。
     */
    private static String hintOf(String description) {
        String text = TextUtil.trimToNull(description);
        if (text == null) {
            return null;
        }
        // 不用 TextUtil.truncate：它会在末尾追加"已截断"提示，反而把长度又顶过列宽
        return text.length() > 512 ? text.substring(0, 511) + "…" : text;
    }

    /** 删除项目：连同它的仓库绑定、用户绑定、共享空间与历史会话一起清掉。 */
    @Transactional
    public void delete(Long id) {
        BizProject p = require(id);
        requireNoActiveAsk(id, "删除项目");
        deleteSessionsOfProject(id);
        for (Workspace ws : workspaceRepository.findByProjectId(id)) {
            GitService.deleteQuietly(java.nio.file.Paths.get(ws.getPath()));
            workspaceRepository.delete(ws);
        }
        GitService.deleteQuietly(gitService.workspacesDir().resolve(p.getSpaceKey()));
        projectRepoRepository.deleteByProjectId(id);
        userProjectRefRepository.deleteByProjectId(id);
        projectRepository.delete(p);
        log.info("已删除项目 {} 及其共享空间 {}", p.getProjectKey(), p.getSpaceKey());
    }

    private void deleteSessionsOfProject(Long projectId) {
        for (ChatSession s : sessionRepository.findByProjectId(projectId)) {
            attachmentService.deleteBySession(s.getId());
            messageRepository.deleteBySessionId(s.getId());
            sessionRepository.delete(s);
        }
    }

    /** 空间目录名：可读部分 + 稳定 hash，保证同名项目永远指向同一个目录。 */
    private String spaceKeyOf(String projectKey) {
        String safe = TextUtil.safeName(projectKey, "project");
        if (safe.length() > 40) {
            safe = safe.substring(0, 40);
        }
        String base = safe + "_" + Integer.toHexString(projectKey.toLowerCase().hashCode());
        String candidate = base;
        int i = 2;
        while (projectRepository.findBySpaceKey(candidate).isPresent()) {
            candidate = base + "_" + i++;
        }
        return candidate;
    }

    // ------------------------------------------------------------ 仓库与分支绑定

    public List<ProjectRepo> reposOf(Long projectId) {
        return projectRepoRepository.findByProjectIdOrderBySortOrderAscIdAsc(projectId);
    }

    public ProjectRepo repoOf(Long projectId, String repoKey) {
        return projectRepoRepository.findByProjectIdAndRepoKey(projectId, repoKey).orElse(null);
    }

    /**
     * 新增或更新「项目用了哪个仓库、允许哪些分支」。
     *
     * @param allowedBranches 分支清单，换行/逗号/分号分隔
     */
    @Transactional
    public ProjectRepo saveRepo(Long projectId, String repoKey, String allowedBranches, String defaultBranch) {
        require(projectId);
        String key = TextUtil.trimToNull(repoKey);
        if (key == null) {
            throw new IllegalArgumentException("请选择要绑定的仓库");
        }
        GitProject repo = gitProjectRepository.findByProjectKey(key).orElse(null);
        if (repo == null) {
            throw new IllegalArgumentException("仓库「" + key + "」还没在「仓库注册」里配置过");
        }
        List<String> branches = parseBranches(allowedBranches);
        if (branches.isEmpty()) {
            throw new IllegalArgumentException("请至少绑定一个分支（可以从仓库的实际分支里挑）");
        }
        String def = TextUtil.trimToNull(defaultBranch);
        if (def == null || !branches.contains(def)) {
            def = branches.get(0);
        }
        ProjectRepo pr = repoOf(projectId, key);
        boolean isNew = pr == null;
        if (isNew) {
            pr = new ProjectRepo();
            pr.setProjectId(projectId);
            pr.setRepoKey(key);
            pr.setSortOrder((int) (reposOf(projectId).size() + 1));
        }
        pr.setAllowedBranches(joinBranches(branches));
        pr.setDefaultBranch(def);
        return projectRepoRepository.save(pr);
    }

    @Transactional
    public void deleteRepo(Long projectId, String repoKey) {
        ProjectRepo pr = repoOf(projectId, repoKey);
        if (pr == null) {
            return;
        }
        requireNoActiveAsk(projectId, "解绑仓库");
        BizProject p = require(projectId);
        workspaceRepository.findByProjectIdAndRepoKey(projectId, repoKey).ifPresent(ws -> {
            GitService.deleteQuietly(java.nio.file.Paths.get(ws.getPath()));
            workspaceRepository.delete(ws);
        });
        GitService.deleteQuietly(gitService.workspacesDir().resolve(p.getSpaceKey()).resolve(repoKey));
        projectRepoRepository.delete(pr);
    }

    /**
     * 有人正在这个项目上提问时，不许做"会删掉他的代码副本"的操作。
     *
     * <p>提问是只读、不持锁的（同项目可以多人并行），所以这些破坏性动作必须自己让路，
     * 否则正在跑的分析会直接断在半路。
     */
    private void requireNoActiveAsk(Long projectId, String action) {
        if (workspaceService.isAskActive(projectId)) {
            throw new IllegalStateException("这个项目上有人正在提问，" + action
                    + "会删掉他正在读的代码。请等这次分析结束后再操作（他可以在问答页点「停止」提前结束）。");
        }
    }

    /**
     * 一次性保存多个仓库的绑定（后端 / PC / PDA 通常是同一批配好的）。
     *
     * <p>语义：{@code bindings} 里的每个仓库按新配置保存；{@code removeRepoKeys} 里的解绑，
     * 但如果同一个仓库既在 bindings 里又在删除清单里，以 bindings 为准（保存优先）。
     * 整体一个事务：任何一个仓库的分支不合法，整批都不落库。
     */
    @Transactional
    public void saveBindings(Long projectId, List<RepoBinding> bindings, List<String> removeRepoKeys) {
        require(projectId);
        if (bindings != null) {
            for (RepoBinding b : bindings) {
                if (b == null) {
                    continue;
                }
                List<String> branches = b.getBranches() == null ? new ArrayList<String>() : b.getBranches();
                if (parseBranches(joinBranches(branches)).isEmpty()) {
                    throw new IllegalArgumentException("仓库「" + labelOf(b.getRepoKey()) + "」还没有勾选任何分支");
                }
                saveRepo(projectId, b.getRepoKey(), joinBranches(branches), b.getDefaultBranch());
            }
        }
        if (removeRepoKeys != null) {
            for (String key : removeRepoKeys) {
                String k = TextUtil.trimToNull(key);
                if (k == null || containsRepoKey(bindings, k)) {
                    continue;
                }
                deleteRepo(projectId, k);
            }
        }
    }

    private boolean containsRepoKey(List<RepoBinding> bindings, String repoKey) {
        if (bindings == null) {
            return false;
        }
        for (RepoBinding b : bindings) {
            if (b != null && repoKey.equals(b.getRepoKey())) {
                return true;
            }
        }
        return false;
    }

    /** 报错时用给人看的名字（仓库没登记过就退回 key 本身）。 */
    private String labelOf(String repoKey) {
        if (TextUtil.isBlank(repoKey)) {
            return "（未选择）";
        }
        GitProject repo = gitProjectRepository.findByProjectKey(repoKey.trim()).orElse(null);
        return repo == null ? repoKey.trim() : repo.getDisplayName();
    }

    /** 一次批量绑定里单个仓库的目标状态。 */
    public static final class RepoBinding {

        private final String repoKey;
        private final List<String> branches;
        private final String defaultBranch;

        public RepoBinding(String repoKey, List<String> branches, String defaultBranch) {
            this.repoKey = repoKey;
            this.branches = branches;
            this.defaultBranch = defaultBranch;
        }

        public String getRepoKey() {
            return repoKey;
        }

        public List<String> getBranches() {
            return branches;
        }

        public String getDefaultBranch() {
            return defaultBranch;
        }
    }

    /** 分支清单：换行、逗号、分号、空格都算分隔符；去重且保持书写顺序。 */
    public static List<String> parseBranches(String raw) {
        List<String> out = new ArrayList<String>();
        if (TextUtil.isBlank(raw)) {
            return out;
        }
        String[] parts = raw.split("[\\s,，;；]+");
        Set<String> seen = new LinkedHashSet<String>();
        for (String p : parts) {
            String b = TextUtil.trimToNull(p);
            if (b != null && seen.add(b)) {
                out.add(b);
            }
        }
        return out;
    }

    public static String joinBranches(List<String> branches) {
        StringBuilder sb = new StringBuilder();
        for (String b : branches) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(b);
        }
        return sb.toString();
    }

    /** 某个项目允许提问的全部分支（各仓库并集），用于界面提示。 */
    public List<String> branchesOf(Long projectId) {
        List<String> all = new ArrayList<String>();
        for (ProjectRepo pr : reposOf(projectId)) {
            for (String b : parseBranches(pr.getAllowedBranches())) {
                if (!all.contains(b)) {
                    all.add(b);
                }
            }
        }
        return all;
    }
}
