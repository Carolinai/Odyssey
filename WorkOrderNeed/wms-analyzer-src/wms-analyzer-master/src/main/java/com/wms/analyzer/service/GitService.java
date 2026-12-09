package com.wms.analyzer.service;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.util.CryptoUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * Git 只读访问层。
 *
 * <p>目录结构：
 * <pre>
 *   data/
 *     mirrors/{projectKey}.git        裸镜像仓库（唯一与 GitLab 通信的地方）
 *     workspaces/{spaceKey}/{repoKey} 项目共享工作副本（origin 指向本地镜像，永远推不出去）
 * </pre>
 *
 * <p>本类只提供 clone / fetch / checkout / reset / clean 五种能力（{@code clean -fd} 只在
 * {@code doCheckoutLatest} 里清掉未跟踪文件，让工作副本能干净对齐到目标提交），<strong>不提供</strong>
 * commit、push、tag、archive、bundle 等任何写回或打包能力。
 */
@Service
public class GitService {

    private static final Logger log = LoggerFactory.getLogger(GitService.class);

    private final AppProperties props;
    private final GitProjectRepository projectRepository;

    /**
     * 按 <b>仓库</b> 维度的锁。
     *
     * <p>镜像目录 {@code data/mirrors/{key}.git} 是按仓库唯一的，被所有绑定该仓库的项目共享；
     * 而工作副本写锁（{@code WorkspaceService.acquire}）是按 <b>项目</b> 的。所以"A 项目"和"B 项目"
     * 同时用同一个仓库时，两边各自持有一把不同的项目锁，却会同时去 clone / fetch 同一个镜像 ——
     * JGit 对同一仓库并发写会撞 {@code .lock}、ref 更新互相覆盖，克隆失败时还会
     * {@link #deleteQuietly(Path)} 掉另一个线程正在用的镜像。
     *
     * <p>因此凡是**碰镜像目录**的操作都要先拿这把锁。锁序固定为
     * 「先项目锁、后镜像锁」（镜像锁只在 GitService 内部获取，不存在反向路径），不会死锁。
     */
    private final ConcurrentHashMap<String, ReentrantLock> mirrorLocks = new ConcurrentHashMap<String, ReentrantLock>();
    /** 每个「仓库@分支」上次成功同步的时间（毫秒），用于提问路径的保鲜期判断。 */
    private final ConcurrentHashMap<String, Long> lastSyncAt = new ConcurrentHashMap<String, Long>();

    public GitService(AppProperties props, GitProjectRepository projectRepository) {
        this.props = props;
        this.projectRepository = projectRepository;
    }

    // ------------------------------------------------------------------ 路径

    public Path dataDir() {
        return Paths.get(props.getDataDir()).toAbsolutePath().normalize();
    }

    public Path mirrorsDir() {
        return dataDir().resolve("mirrors");
    }

    public Path workspacesDir() {
        return dataDir().resolve("workspaces");
    }

    public Path attachmentsDir() {
        return dataDir().resolve("attachments");
    }

    public Path mirrorDir(String projectKey) {
        return mirrorsDir().resolve(projectKey + ".git");
    }

    Path workspaceDir(String workspaceKey, String projectKey) {
        return workspacesDir().resolve(workspaceKey).resolve(projectKey);
    }

    // -------------------------------------------------------- 镜像锁（按仓库）

    /** 取得该仓库镜像的独占锁（可重入，同一线程内 syncMirror → ensureWorkspace 嵌套也安全）。 */
    private ReentrantLock mirrorLockOf(String projectKey) {
        ReentrantLock lock = mirrorLocks.get(projectKey);
        if (lock == null) {
            synchronized (mirrorLocks) {
                lock = mirrorLocks.get(projectKey);
                if (lock == null) {
                    lock = new ReentrantLock(true);
                    mirrorLocks.put(projectKey, lock);
                }
            }
        }
        return lock;
    }

    private void lockMirror(String projectKey) throws IOException {
        ReentrantLock lock = mirrorLockOf(projectKey);
        boolean got;
        try {
            got = lock.tryLock(props.getGit().getTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待仓库镜像锁时被中断: " + projectKey, e);
        }
        if (!got) {
            throw new IOException("等待仓库镜像锁超时（另一个项目正在同步同一个仓库）: " + projectKey);
        }
    }

    private void unlockMirror(String projectKey) {
        ReentrantLock lock = mirrorLocks.get(projectKey);
        if (lock != null && lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }

    // -------------------------------------------------------------- 凭据

    private CredentialsProvider credentialsOf(GitProject project) {
        String user = TextUtil.trimToNull(project.getUsername());
        if (user == null) {
            user = props.getGit().getDefaultUsername();
        }
        String password = CryptoUtil.decrypt(props.getSecurity().getSecret(), project.getPasswordEnc());
        if (password == null) {
            password = "";
        }
        return new UsernamePasswordCredentialsProvider(user, password);
    }

    // ---------------------------------------------------------- 镜像仓库

    /**
     * 校验仓库地址：本平台只支持 <b>HTTPS + 账号/Token</b> 的 HTTP 基本认证。
     *
     * <p>不支持 SSH（{@code git@host:group/repo.git}）：平台没有存放私钥的地方，也不管理
     * known_hosts，填 SSH 地址只会在拉取时以难懂的错误失败。同样拒绝明文 {@code http://}，
     * 因为凭据会以明文经网络传输。
     *
     * <p>保存配置时校验一次（早点拦住填错），实际拉取前再校验一次（兜住历史遗留配置）。
     */
    public static void validateRepoUrl(String repoUrl) {
        String url = repoUrl == null ? "" : repoUrl.trim();
        if (url.isEmpty()) {
            throw new IllegalArgumentException("GitLab 仓库地址不能为空");
        }
        String lower = url.toLowerCase();
        if (lower.startsWith("git@") || (!lower.contains("://") && lower.contains("@"))) {
            throw new IllegalArgumentException("本平台只支持 HTTPS 地址（https://…）+ Access Token，"
                    + "不支持 SSH 私钥方式（git@…）：没有存放私钥的地方。请改用 https 地址。");
        }
        if (lower.startsWith("http://")) {
            throw new IllegalArgumentException("不支持 http:// 地址（凭据会明文传输）。请改用 https://。");
        }
        if (!lower.startsWith("https://")) {
            throw new IllegalArgumentException("仓库地址必须以 https:// 开头，收到: " + url);
        }
    }

    /** 确保镜像存在；首次执行浅克隆，之后执行 fetch。返回本次同步到的分支数。 */
    public int syncMirror(GitProject project) throws GitAPIException, IOException {
        return syncMirror(project, null);
    }

    /**
     * 确保镜像存在并同步；{@code branch} 非空时<b>只取这一个分支</b>。
     *
     * <p>为什么要有单分支这条路径：提问/切分支只关心一个分支，而全量 fetch 会把远端
     * 所有分支的增量对象都下载一遍（大仓库上几秒到几十秒，纯属白花）。
     * 语义上仍然是"这个分支一定是最新的"，只是镜像里其他分支的 refs 停在上次同步的状态。
     * 代价是分支下拉框可能看到旧分支名 —— 所以"同步仓库"和"手动拉取代码"仍然走全量。
     *
     * <p>镜像跨项目共享，这里必须按仓库串行化（可重入：ensureWorkspace 里再调一次不会自锁）。
     */
    public int syncMirror(GitProject project, String branch) throws GitAPIException, IOException {
        lockMirror(project.getProjectKey());
        try {
            return doSyncMirror(project, branch);
        } finally {
            unlockMirror(project.getProjectKey());
        }
    }

    /**
     * 提问路径用的同步：同一个「仓库@分支」在保鲜期内不重复拉远端，直接复用镜像。
     *
     * <p>提问是高频动作，而 60 秒内连问两句时，第二句几乎不可能需要新的提交；
     * 省下的每次 1~2 秒远端往返比"绝对最新"更值钱。切分支、手动拉取这类显式动作
     * 仍然走 {@link #syncMirror(GitProject, String)}，不受保鲜期影响。
     *
     * @return true 表示这次真的同步了；false 表示在保鲜期内复用了镜像
     */
    public boolean syncMirrorIfStale(GitProject project, String branch, int windowSeconds)
            throws GitAPIException, IOException {
        String key = project.getProjectKey() + "@" + (branch == null ? "" : branch);
        long now = System.currentTimeMillis();
        Long last = lastSyncAt.get(key);
        if (windowSeconds > 0 && last != null && now - last < windowSeconds * 1000L) {
            log.info("镜像 {} 在 {} 秒保鲜期内，跳过同步（距上次 {} 秒）",
                    key, windowSeconds, (now - last) / 1000);
            return false;
        }
        syncMirror(project, branch);
        lastSyncAt.put(key, System.currentTimeMillis());
        return true;
    }

    private int doSyncMirror(GitProject project, String branch) throws GitAPIException, IOException {
        if (TextUtil.isBlank(project.getRepoUrl())) {
            throw new IllegalStateException("项目 [" + project.getDisplayName() + "] 还没有配置 GitLab 仓库地址");
        }
        validateRepoUrl(project.getRepoUrl());
        Path dir = mirrorDir(project.getProjectKey());
        Files.createDirectories(mirrorsDir());

        if (!Files.exists(dir.resolve("HEAD"))) {
            log.info("首次克隆镜像 {} -> {}", project.getRepoUrl(), dir);
            CloneCommand clone = Git.cloneRepository()
                    .setURI(project.getRepoUrl())
                    .setDirectory(dir.toFile())
                    .setBare(true)
                    .setMirror(true)
                    .setCredentialsProvider(credentialsOf(project))
                    .setTimeout(props.getGit().getTimeoutSeconds())
                    .setCloneAllBranches(true);
            try (Git git = clone.call()) {
                log.info("镜像克隆完成 {}", project.getProjectKey());
            } catch (GitAPIException e) {
                deleteQuietly(dir);
                throw new IllegalStateException("克隆仓库失败(" + project.getRepoUrl() + "): " + rootMessage(e), e);
            }
            // 兜底：确保 fetch refspec 存在，便于后续增量同步
            try (Git git = Git.open(dir.toFile())) {
                ensureMirrorRefSpec(git.getRepository());
            }
            return countBranches(dir);
        }

        String b = TextUtil.trimToNull(branch);
        log.info("增量同步镜像 {}{}", project.getProjectKey(), b == null ? "（全部分支）" : ("（仅分支 " + b + "）"));
        try (Git git = Git.open(dir.toFile())) {
            ensureMirrorRefSpec(git.getRepository());
            try {
                fetch(git, project, b);
            } catch (GitAPIException e) {
                if (b == null) {
                    throw e;
                }
                // 单分支取不到（分支被删了、或者远端把它挪走了）时退回全量：
                // 全量带 setRemoveDeletedRefs，会把已经不存在的分支从镜像里清掉，
                // 后面的 checkoutLatest 就能给出"分支不存在"这个原本的报错，而不是让人看不懂的 fetch 失败。
                log.warn("仅同步分支 {} 失败，退回全量同步: {}", b, rootMessage(e));
                fetch(git, project, null);
            }
        }
        return countBranches(dir);
    }

    /** 执行一次 fetch：branch 为空 = 全部分支 + 标签（并清理已删除的 refs），非空 = 只取该分支。 */
    private void fetch(Git git, GitProject project, String branch) throws GitAPIException {
        FetchCommand f = git.fetch()
                .setRemote("origin")
                .setCredentialsProvider(credentialsOf(project))
                .setTimeout(props.getGit().getTimeoutSeconds());
        if (branch == null) {
            f.setRefSpecs(new RefSpec("+refs/heads/*:refs/heads/*"), new RefSpec("+refs/tags/*:refs/tags/*"))
                    .setRemoveDeletedRefs(true);
        } else {
            // 注意：单分支时绝不能开 setRemoveDeletedRefs —— 那会把镜像里其他分支全删掉
            f.setRefSpecs(new RefSpec("+refs/heads/" + branch + ":refs/heads/" + branch));
        }
        f.call();
    }

    private void ensureMirrorRefSpec(Repository repo) throws IOException {
        org.eclipse.jgit.lib.StoredConfig cfg = repo.getConfig();
        String remote = "origin";
        if (cfg.getString("remote", remote, "url") == null) {
            return;
        }
        cfg.setString("remote", remote, "fetch", "+refs/heads/*:refs/heads/*");
        cfg.setBoolean("remote", remote, "mirror", true);
        cfg.save();
    }

    private int countBranches(Path mirror) throws IOException, GitAPIException {
        try (Git git = Git.open(mirror.toFile())) {
            return git.branchList().setListMode(ListBranchCommand.ListMode.ALL).call().size();
        }
    }

    /**
     * 分支模糊搜索。
     *
     * @param keyword 关键字，支持多段空格分隔（全部命中才算匹配），为空则返回默认分支与前若干分支
     */
    public List<BranchInfo> listBranches(String projectKey, String keyword, int limit)
            throws IOException, GitAPIException {
        Path dir = mirrorDir(projectKey);
        if (!Files.exists(dir.resolve("HEAD"))) {
            return Collections.emptyList();
        }
        GitProject project = projectRepository.findByProjectKey(projectKey).orElse(null);
        String defaultBranch = project == null ? null : TextUtil.trimToNull(project.getDefaultBranch());

        List<String> names = new ArrayList<String>();
        try (Git git = Git.open(dir.toFile())) {
            List<Ref> refs = git.branchList().setListMode(ListBranchCommand.ListMode.ALL).call();
            for (Ref ref : refs) {
                String n = ref.getName();
                if (n.startsWith("refs/heads/")) {
                    names.add(n.substring("refs/heads/".length()));
                } else if (n.startsWith("refs/remotes/origin/") && !n.endsWith("/HEAD")) {
                    names.add(n.substring("refs/remotes/origin/".length()));
                }
            }
        }
        Set<String> unique = new LinkedHashSet<String>(names);

        List<String> matched = new ArrayList<String>();
        String[] terms = TextUtil.isBlank(keyword)
                ? new String[0]
                : keyword.trim().toLowerCase().split("\\s+");
        for (String name : unique) {
            if (matchesAll(name, terms)) {
                matched.add(name);
            }
        }
        // 排序：完全相等 > 前缀 > 越短越靠前 > 字典序
        final String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        Collections.sort(matched, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int sa = score(a, kw);
                int sb = score(b, kw);
                if (sa != sb) {
                    return sb - sa;
                }
                if (a.length() != b.length()) {
                    return a.length() - b.length();
                }
                return a.compareTo(b);
            }
        });

        int max = limit <= 0 ? 50 : limit;
        List<BranchInfo> result = new ArrayList<BranchInfo>();
        Map<String, RevCommit> commitCache = new HashMap<String, RevCommit>();
        try (Git git = Git.open(dir.toFile()); RevWalk walk = new RevWalk(git.getRepository())) {
            for (String name : matched) {
                if (result.size() >= max) {
                    break;
                }
                BranchInfo info = new BranchInfo(name);
                info.setDefaultBranch(name.equals(defaultBranch));
                try {
                    Ref ref = git.getRepository().findRef("refs/heads/" + name);
                    if (ref == null) {
                        ref = git.getRepository().findRef("refs/remotes/origin/" + name);
                    }
                    if (ref != null && ref.getObjectId() != null) {
                        info.setCommitId(ref.getObjectId().getName());
                        info.setShortCommitId(ref.getObjectId().abbreviate(8).name());
                        RevCommit commit = commitCache.get(info.getCommitId());
                        if (commit == null) {
                            commit = walk.parseCommit(ref.getObjectId());
                            commitCache.put(info.getCommitId(), commit);
                        }
                        info.setCommitTime(commit.getCommitTime() * 1000L);
                        info.setAuthor(commit.getAuthorIdent() == null ? null : commit.getAuthorIdent().getName());
                        info.setSubject(commit.getShortMessage());
                    }
                } catch (Exception ignore) {
                    // 单个分支解析失败不影响整体列表
                }
                result.add(info);
            }
        }
        return result;
    }

    private boolean matchesAll(String name, String[] terms) {
        if (terms.length == 0) {
            return true;
        }
        String lower = name.toLowerCase();
        for (String t : terms) {
            if (!lower.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private int score(String name, String keyword) {
        if (keyword.isEmpty()) {
            return 0;
        }
        String lower = name.toLowerCase();
        if (lower.equals(keyword)) {
            return 100;
        }
        if (lower.startsWith(keyword)) {
            return 60;
        }
        int idx = lower.indexOf(keyword);
        if (idx > 0) {
            return 30 - Math.min(idx, 20);
        }
        return 0;
    }

    /** 分支是否存在（本地镜像中）。 */
    public boolean branchExists(String projectKey, String branch) throws IOException {
        Path dir = mirrorDir(projectKey);
        if (!Files.exists(dir.resolve("HEAD"))) {
            return false;
        }
        try (Git git = Git.open(dir.toFile())) {
            Repository repo = git.getRepository();
            return repo.findRef("refs/heads/" + branch) != null
                    || repo.findRef("refs/remotes/origin/" + branch) != null;
        }
    }

    // ---------------------------------------------------------- 工作副本

    /**
     * 保证工作副本存在且处于指定分支的最新代码。
     *
     * <p>这是唯一会写磁盘的 Git 操作，且写入范围严格限制在 {@code wsDir} 内，
     * 远端只有本地镜像，因此无法对外产生任何推送。
     */
    public void ensureWorkspace(GitProject project, Path wsDir, String branch) throws Exception {
        String projectKey = project.getProjectKey();
        // 从镜像 clone 的整个过程也要独占镜像：否则另一个项目正在 fetch 时，
        // 我们可能克隆到"refs 正在被删"的中间态。锁可重入，里面的 syncMirror 不会自锁。
        lockMirror(projectKey);
        try {
            Path mirror = mirrorDir(projectKey);
            if (!Files.exists(mirror.resolve("HEAD"))) {
                syncMirror(project);
            }
            if (!Files.exists(mirror.resolve("HEAD"))) {
                throw new IllegalStateException("本地镜像不存在，请先同步仓库：" + project.getDisplayName());
            }

            boolean fresh = !isUsableWorkspace(wsDir);
            if (fresh) {
                Files.createDirectories(wsDir.getParent());
                deleteQuietly(wsDir);
                log.info("创建工作副本 {} @ {}", wsDir, branch);
                CloneCommand clone = Git.cloneRepository()
                        .setURI(mirror.toUri().toString())
                        .setDirectory(wsDir.toFile())
                        .setBranch(branch)
                        .setCloneAllBranches(true)
                        .setTimeout(props.getGit().getTimeoutSeconds());
                try (Git git = clone.call()) {
                    afterClone(git, project);
                }
            }
            checkoutLatest(project, wsDir, branch);
        } finally {
            unlockMirror(projectKey);
        }
    }

    private void afterClone(Git git, GitProject project) throws IOException {
        // 工作副本的远端固定为本地镜像，物理上无法把代码推回 GitLab
        org.eclipse.jgit.lib.StoredConfig cfg = git.getRepository().getConfig();
        cfg.setString("remote", "origin", "url", mirrorDir(project.getProjectKey()).toUri().toString());
        cfg.setString("remote", "origin", "pushurl", mirrorDir(project.getProjectKey()).toUri().toString());
        // 关掉任何提交钩子，避免工作副本里存在可执行脚本
        cfg.setString("core", null, "hooksPath", git.getRepository().getDirectory().getAbsolutePath()
                + File.separator + "no-hooks");
        cfg.setBoolean("core", null, "fileMode", false);
        cfg.setBoolean("user", null, "useConfigOnly", true);
        cfg.save();
    }

    /**
     * 这份工作副本能不能当"已经克隆好了"用：{@code .git} 在，而且**真的打得开**。
     *
     * <p>只看 {@code .git} 存不存在是不够的 —— 删目录失败（Windows 只读属性）、杀掉进程、磁盘写满，
     * 都会留下一个空壳 {@code .git}（对象库没了）。此时 JGit 一律报
     * {@code RepositoryNotFoundException}，而"拉取代码"因为"以为已经有副本"永远不去 clone，
     * 结果就是**这份副本再也修不回来**：提问报"读不出分支"、拉取代码每次都失败。
     * 实测踩过：注册表里的行被清理任务删掉、磁盘目录没删掉，之后这一整天全是这种失败。
     */
    private static boolean isUsableWorkspace(Path wsDir) {
        if (!Files.exists(wsDir.resolve(".git"))) {
            return false;
        }
        try (Git git = Git.open(wsDir.toFile())) {
            git.getRepository().getBranch();
            return true;
        } catch (org.eclipse.jgit.errors.RepositoryNotFoundException e) {
            // 对象库没了 = 这份副本已经不可用，交给上面那条 fresh 分支删掉重克隆
            log.warn("工作副本 {} 的 .git 里没有对象库（副本已损坏），按「需重建」处理", wsDir);
            return false;
        } catch (Exception e) {
            // 其它原因（一时被占用等）不当成损坏：照旧走 checkoutLatest，失败信息原样报给用户
            log.warn("工作副本 {} 打不开（{}），仍按已有副本处理", wsDir, rootMessage(e));
            return true;
        }
    }

    /** 从本地镜像拉取最新，并强制对齐到远端同名分支（等价于 fetch + reset --hard origin/x）。 */
    public void checkoutLatest(GitProject project, Path wsDir, String branch) throws Exception {
        if (TextUtil.isBlank(branch)) {
            throw new IllegalArgumentException("分支不能为空");
        }
        // 这里要从本地镜像 fetch，同样得独占镜像（从 ensureWorkspace 进来时是同线程重入）
        lockMirror(project.getProjectKey());
        try {
            doCheckoutLatest(project, wsDir, branch);
        } finally {
            unlockMirror(project.getProjectKey());
        }
    }

    private void doCheckoutLatest(GitProject project, Path wsDir, String branch) throws Exception {
        try (Git git = Git.open(wsDir.toFile())) {
            Repository repo = git.getRepository();
            try {
                git.fetch()
                        .setRemote("origin")
                        .setRefSpecs(new RefSpec("+refs/heads/*:refs/remotes/origin/*"))
                        .setRemoveDeletedRefs(true)
                        .setTimeout(props.getGit().getTimeoutSeconds())
                        .call();
            } catch (GitAPIException e) {
                log.warn("工作副本 fetch 失败（继续使用本地已有提交）: {}", rootMessage(e));
            }

            String target = "refs/remotes/origin/" + branch;
            if (repo.findRef(target) == null) {
                if (repo.findRef("refs/heads/" + branch) == null) {
                    throw new IllegalStateException("分支不存在或尚未同步到本地镜像: " + branch);
                }
                target = "refs/heads/" + branch;
            }

            CheckoutCommand checkout = git.checkout().setForced(true).setName(branch);
            if (repo.findRef("refs/heads/" + branch) == null) {
                checkout.setCreateBranch(true).setStartPoint(target);
            }
            checkout.call();

            // 清理上一个分支遗留的未跟踪文件，保证“当前就是远端那份代码”
            try {
                git.clean().setCleanDirectories(true).setIgnore(false).setDryRun(false).setForce(true).call();
            } catch (Exception e) {
                log.warn("clean 失败: {}", rootMessage(e));
            }
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(target).call();
        }
    }

    /** 读取工作副本当前分支。读不到返回 {@code null}（调用方按"副本已经变了"处理）。 */
    public String currentBranch(Path wsDir) {
        try (Git git = Git.open(wsDir.toFile())) {
            return git.getRepository().getBranch();
        } catch (Exception e) {
            // null 本身是调用方的正常输入，但"为什么读不出"（对象库没了 / 被占用 / 半个仓库）
            // 只有这里看得见 —— 别吞成一声不响的 null，提问路径那句"共享代码副本暂时读不出分支"就靠它定位
            log.debug("读取工作副本分支失败 {}: {}", wsDir, rootMessage(e));
            return null;
        }
    }

    /** 读取工作副本 HEAD 提交，形如 {@code abc1234 [2026-01-01 10:00:00] 提交说明}。 */
    public String headCommitInfo(Path wsDir) {
        try (Git git = Git.open(wsDir.toFile()); RevWalk walk = new RevWalk(git.getRepository())) {
            Ref head = git.getRepository().findRef("HEAD");
            if (head == null || head.getObjectId() == null) {
                return null;
            }
            RevCommit commit = walk.parseCommit(head.getObjectId());
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                    .format(new Date(commit.getCommitTime() * 1000L));
            return head.getObjectId().abbreviate(8).name() + " [" + time + "] " + commit.getShortMessage();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 镜像里这个分支当前指向的提交（也就是"已知的远端最新"）。
     *
     * <p>镜像还没克隆、分支名不存在、对象库一时读不出来都返回 {@code null} —— 调用方按"未知"处理，
     * 不要当成"没有更新"。纯本地读取，不碰网络，提问前拿它跟工作副本 HEAD 比一下即可。
     */
    public String mirrorBranchCommitId(GitProject project, String branch) {
        if (project == null || TextUtil.isBlank(branch)) {
            return null;
        }
        try (Git git = Git.open(mirrorDir(project.getProjectKey()).toFile())) {
            Ref ref = git.getRepository().findRef("refs/heads/" + branch);
            return ref == null || ref.getObjectId() == null ? null : ref.getObjectId().getName();
        } catch (Exception e) {
            log.debug("读取镜像分支失败 {}@{}: {}", project.getProjectKey(), branch, rootMessage(e));
            return null;
        }
    }

    /** 8 位短提交：页面与日志里只认这个长度（不要拿 40 位去撞格子）。 */
    public static String shortId(String commitId) {
        return commitId == null ? null : commitId.substring(0, Math.min(8, commitId.length()));
    }

    public String headCommitId(Path wsDir) {
        try (Git git = Git.open(wsDir.toFile())) {
            Ref head = git.getRepository().findRef("HEAD");
            return head == null || head.getObjectId() == null ? null : head.getObjectId().getName();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------- 工具

    /**
     * 尽力删除一棵目录树，**失败不抛**。
     *
     * <p>两条踩过的坑都落在这里：
     * <ul>
     *   <li>Windows 上只读文件删不掉（{@code Files.deleteIfExists} 直接抛 IOException），而 {@code .git}
     *       里的对象文件常常带只读属性 —— 不清只读就删，会出现"注册表里的行删了、磁盘目录还在"，
     *       第二天清理任务又把它当成孤儿目录，日志里同几个 {@code project_xxx} 天天出现；</li>
     *   <li>{@code Files.walk} 的流必须关：没关的目录句柄在 Windows 上会让这个目录删不掉、改不了名。</li>
     * </ul>
     */
    public static void deleteQuietly(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (java.util.stream.Stream<Path> tree = Files.walk(path)) {
            tree.sorted(Comparator.<Path>reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException first) {
                            // 只读属性导致的删除失败在 Windows 上常见：清掉只读再删一次
                            try {
                                p.toFile().setWritable(true);
                                Files.deleteIfExists(p);
                            } catch (IOException ignore) {
                                // 还是删不掉（可能正被别的进程占着）：尽力而为，
                                // 留在磁盘上的目录由 removeOrphanDirs 下一轮再试
                            }
                        }
                    });
        } catch (IOException e) {
            log.warn("删除目录失败 {}: {}", path, e.getMessage());
        }
    }

    /** 统计目录占用字节数（跳过 .git，避免体积统计失真）。 */
    /**
     * 递归统计目录占用，跳过 {@code .git}。
     *
     * @see #directorySize(java.nio.file.Path, boolean)
     */
    public static long directorySize(Path path) {
        return directorySize(path, true);
    }

    /**
     * 递归统计目录占用。
     *
     * <p>用 {@link Files#walkFileTree} 而不是 {@code Files.walk}：后者<strong>无法剪枝</strong>——
     * 即使只想跳过 {@code .git}，里面每一个 git 对象文件还是会被枚举一遍（几十万次目录项读取），
     * 只是不加进总数而已。对工作副本/镜像这种动辄数万到数十万文件的目录，代价是数百毫秒到数秒。
     * 这里在 {@code preVisitDirectory} 直接返回 {@code SKIP_SUBTREE}，整棵子树一个都不进。
     *
     * <p>顺带修掉原来两个开销：{@code Files.walk} 的 Stream 没有关闭（目录句柄泄漏，Windows 上更明显），
     * 以及每个文件都做一次 {@code path.relativize} + 路径段遍历。
     *
     * @param skipGitDir 是否跳过 {@code .git}。工作副本里的 {@code .git} 常常和工作区一样大，
     *                   只看代码体积时该跳过；裸镜像没有这一层，传 false 即可
     */
    public static long directorySize(Path path, boolean skipGitDir) {
        if (path == null || !Files.exists(path)) {
            return 0L;
        }
        final long[] total = new long[]{0L};
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(path) && skipGitDir) {
                        Path name = dir.getFileName();
                        if (name != null && ".git".equals(name.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        // 直接用遍历时已经拿到的属性，不再多发一次 stat
                        total[0] += attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 单个文件读不到（权限/占用）不该影响整体统计
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignore) {
            // ignore
        }
        return total[0];
    }

    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = t.getClass().getSimpleName();
        }
        return m.length() > 400 ? m.substring(0, 400) : m;
    }
}
