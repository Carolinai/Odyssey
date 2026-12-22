package com.wms.analyzer.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.Workspace;
import com.wms.analyzer.repository.WorkspaceRepository;
import com.wms.analyzer.util.TextUtil;

/**
 * 项目共享空间管理。
 *
 * <h3>为什么空间不会膨胀</h3>
 * 空间目录由 <b>项目</b> 唯一决定（{@code data/workspaces/{spaceKey}/{repoKey}}），而不是由「人」决定：
 * <ul>
 *   <li>同一个项目下不管有多少人，永远只有一份代码副本，空间数量上界 = 项目数 × 项目绑定的仓库数；</li>
 *   <li>切换分支不新建目录，只是在这份副本里 checkout；</li>
 *   <li>再叠加 TTL、LRU 配额、孤儿目录清理三道闸（见 {@link CleanupJob}）。</li>
 * </ul>
 *
 * <h3>并发：工作副本写锁</h3>
 * 空间是共享的，但**提问是只读的**：同一个项目里多个人可以同时提问，谁也不用等谁。
 * 只有会「就地改写工作副本」的动作才需要独占 —— 首次 clone、切分支、强制对齐、清理删目录；
 * 而且它们必须给提问让路（有人在读时拒绝改写），提问侧每轮再用 {@link #liveBranch} 校验一次。
 * 锁按项目粒度，不同项目互不影响。见 {@code docs/adr/0003-concurrent-readonly-asks.md}。
 */
@Service
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);

    /** git 同步期间的状态值。 */
    public static final String STATUS_READY = "READY";
    public static final String STATUS_SYNCING = "SYNCING";
    public static final String STATUS_ERROR = "ERROR";

    private final AppProperties props;
    private final GitService gitService;
    private final WorkspaceRepository workspaceRepository;
    private final Map<Long, ReentrantLock> projectLocks = new ConcurrentHashMap<Long, ReentrantLock>();

    public WorkspaceService(AppProperties props, GitService gitService, WorkspaceRepository workspaceRepository) {
        this.props = props;
        this.gitService = gitService;
        this.workspaceRepository = workspaceRepository;
    }

    // ------------------------------------------------------------ 并发控制

    public ReentrantLock lockOf(Long projectId) {
        ReentrantLock lock = projectLocks.get(projectId);
        if (lock == null) {
            synchronized (projectLocks) {
                lock = projectLocks.get(projectId);
                if (lock == null) {
                    lock = new ReentrantLock(true);
                    projectLocks.put(projectId, lock);
                }
            }
        }
        return lock;
    }

    /**
     * 取得该项目的**工作副本写锁**：只有会「就地改写工作副本」的动作才需要它
     * —— 首次 clone、切分支、强制对齐（{@link #prepare}）、清理删目录。
     *
     * <p>AI 分析阶段**不再**持有这把锁：分析只读工作副本，所以同一个分支上多个人可以同时提问
     * （以前整个提问期间独占，第二个人等满 2 分钟然后失败）。
     *
     * <p>代价是分析期间工作副本可能被别人切走，因此提问开始时会记下「分支 + HEAD」，
     * 之后反复用 {@link #liveBranch} 校验，发现被切走就中止并说明原因
     * （内核不提供轮次边界，所以校验落在工具层：每次工具调用前一次，用的是
     * AnalysisService 的 {@code driftChecker}）。清理任务另用 {@link #isAskActive} 跳过正在被读的空间。
     */
    public boolean acquire(Long projectId, long timeoutSeconds) throws InterruptedException {
        return lockOf(projectId).tryLock(timeoutSeconds, TimeUnit.SECONDS);
    }

    public void release(Long projectId) {
        ReentrantLock lock = projectLocks.get(projectId);
        if (lock != null && lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }

    /**
     * 取写锁，但**不抛受检异常**：等待期间被中断时恢复中断标记并返回 false。
     *
     * <p>删除类操作用它：拿不到锁就当"没轮到"，由调用方抛出说明性异常 ——
     * 绝不能因为"被中断"就当成拿到锁直接删目录（删的是别人正在读的副本）。
     * 需要把中断往上抛的路径（提问/切分支）继续用 {@link #acquire}。
     */
    private boolean acquireForDelete(Long projectId) {
        try {
            return acquire(projectId, WRITE_LOCK_WAIT_SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 等「工作副本写锁」的上限（秒）。这把锁现在只在同步/切分支时短暂持有，正常等不到几秒。 */
    private static final int WRITE_LOCK_WAIT_SECONDS = 120;

    /**
     * 正在提问的项目**计数**（同一项目可以多人同时提问，所以必须是计数而不是布尔）。
     *
     * <p>AI 阶段不再持锁，所以"有没有人在用这个空间"不能靠锁判断了。清理任务删目录之前先看这里：
     * 正在被分析读取的工作副本不能被删（删了那次分析会中途失败）。
     */
    private final java.util.concurrent.ConcurrentMap<Long, java.util.concurrent.atomic.AtomicInteger> activeAsks =
            new ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger>();

    private java.util.concurrent.atomic.AtomicInteger counterOf(Long projectId) {
        java.util.concurrent.atomic.AtomicInteger c = activeAsks.get(projectId);
        if (c != null) {
            return c;
        }
        java.util.concurrent.atomic.AtomicInteger created = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger prev = activeAsks.putIfAbsent(projectId, created);
        return prev == null ? created : prev;
    }

    public void markAskActive(Long projectId) {
        if (projectId != null) {
            counterOf(projectId).incrementAndGet();
        }
    }

    public void markAskIdle(Long projectId) {
        if (projectId == null) {
            return;
        }
        java.util.concurrent.atomic.AtomicInteger c = activeAsks.get(projectId);
        // 没登记过（例如同步就失败了）就不要减：计数变成负数会让后面真正在跑的分析被清理任务误判成空闲
        if (c != null && c.get() > 0) {
            c.decrementAndGet();
            if (c.get() == 0) {
                // 归零就顺手清掉，别让这张表随着项目数只涨不落
                activeAsks.remove(projectId, c);
            }
        }
    }

    public boolean isAskActive(Long projectId) {
        if (projectId == null) {
            return false;
        }
        java.util.concurrent.atomic.AtomicInteger c = activeAsks.get(projectId);
        return c != null && c.get() > 0;
    }

    /** 本项目当前**其他**提问的活跃数（提问侧在准备代码之后才登记自己，所以对齐时看到的都是别人）。 */
    public int activeAskCount(Long projectId) {
        if (projectId == null) {
            return 0;
        }
        java.util.concurrent.atomic.AtomicInteger c = activeAsks.get(projectId);
        return c == null ? 0 : c.get();
    }

    /** 清理专用：拿不到就跳过、不等待 —— 有人正在同步或切分支时这轮先不删。 */
    private boolean tryLockForCleanup(Long projectId) {
        return projectId != null && lockOf(projectId).tryLock();
    }

    /**
     * 清理前判断这个空间现在能不能删。
     *
     * <p>返回 {@code true} = 跳过（正在被提问读取，或有人正在同步/切分支）；
     * 返回 {@code false} = 已经拿到写锁，调用方删完必须 {@link #release}。
     */
    private boolean skipForCleanup(Workspace ws) {
        if (isAskActive(ws.getProjectId())) {
            log.info("跳过清理 {}（该项目正在提问中）", ws.getWorkspaceKey());
            return true;
        }
        if (!tryLockForCleanup(ws.getProjectId())) {
            log.info("跳过清理 {}（该项目正在同步或切换分支）", ws.getWorkspaceKey());
            return true;
        }
        return false;
    }

    /**
     * 工作副本**当前实际**检出的分支（读 .git，不信任数据库里的记录）。
     *
     * <p>返回 {@code null} 表示读不到（目录已被清理、或正被别的线程切换中）——
     * 调用方应当按"工作副本已经变了"处理。
     */
    public String liveBranch(BizProject project, String repoKey) {
        return gitService.currentBranch(dirOf(project.getSpaceKey(), repoKey));
    }

    // ------------------------------------------------------------ 空间准备

    /**
     * 保证项目共享空间里的这个仓库已存在，并且处于指定分支的最新代码。
     *
     * <p>需要改写工作副本时，本方法**自己**会短暂取得 {@link #acquire 工作副本写锁}，
     * 调用方不需要先加锁。
     *
     * <p>允许把副本切到指定分支 —— 只给「切分支」这个显式动作（ProjectWorkspaceController）用；
     * 提问请走 {@link #prepareForAsk}。
     */
    public Workspace prepare(BizProject project, GitProject repo, String branch) throws Exception {
        return prepare(project, repo, branch, false);
    }

    /**
     * 同上，但可以强制重新对齐。
     *
     * <p>不强制时，只要「同分支 + 状态已就绪」就直接复用现有工作副本（省一次 fetch/reset，
     * 也因此完全不碰锁、可以多人同时提问）；{@code force = true} 时无视这个短路，
     * 一定 fetch 并把工作副本硬对齐到镜像里的最新提交 —— 用户在问答页手动点「拉取代码」时走这条路。
     *
     * <p>需要改写时自己拿锁，调用方不需要先加锁。另外改写前请先用
     * {@link #isAskActive} 确认没人在读这份工作副本（见 ProjectWorkspaceController）。
     */
    public Workspace prepare(BizProject project, GitProject repo, String branch, boolean force) throws Exception {
        return prepareInternal(project, repo, branch, force, true);
    }

    /**
     * **提问专用**：只"准备"已有的工作副本，永不把它切到别的分支。
     *
     * <p>分支不对就抛异常让人去点「切换分支」，副本读不出分支也抛异常（绝不 reset）——
     * 因为提问是只读的，同项目里可能有同事正在读同一份副本。
     */
    public Workspace prepareForAsk(BizProject project, GitProject repo, String branch) throws Exception {
        return prepareInternal(project, repo, branch, false, false);
    }

    /**
     * 提问前**尝试**把工作副本对齐到镜像里的远端最新（见 {@code docs/adr/0018-align-workspace-before-ask.md}）。
     *
     * <p>三个前提缺一不可：本项目没有别的提问正在读、立刻拿得到写锁、工作副本已经存在且就停在这个分支上。
     * 任一不满足就**跳过**（不等待、不报错），本轮继续用现有副本 —— 对齐只是"顺手把旧的换成新的"，
     * 不是提问的前置条件。真正改写工作副本的动作仍然只有「切分支 / 拉取代码 / 提问前这一次」三种。
     *
     * @return true 表示这次真的改写了工作副本
     */
    public boolean alignForAsk(BizProject project, GitProject repo, String branch) {
        if (project == null || repo == null || TextUtil.isBlank(branch)) {
            return false;
        }
        Long projectId = project.getId();
        if (activeAskCount(projectId) > 0) {
            log.info("跳过提问前对齐：项目 {} 上有别的提问正在进行，本轮沿用现有工作副本", project.getProjectKey());
            return false;
        }
        // 0 等待：对齐是顺手做的，不能把提问启动拖成不确定时长
        if (!lockOf(projectId).tryLock()) {
            log.info("跳过提问前对齐：工作副本 {} 的写锁被占用（正在同步或切换分支），本轮沿用现有工作副本",
                    repo.getProjectKey());
            return false;
        }
        try {
            // 拿锁后复查：判定到这里之间可能有人刚好开始提问
            if (activeAskCount(projectId) > 0) {
                log.info("跳过提问前对齐：项目 {} 刚有人开始提问，本轮沿用现有工作副本", project.getProjectKey());
                return false;
            }
            Path dir = dirOf(project.getSpaceKey(), repo.getProjectKey());
            if (!Files.exists(dir.resolve(".git"))) {
                // 还没有工作副本：交给 prepareForAsk 走首次 clone，那条路本来就会取最新
                return false;
            }
            String live = liveBranch(project, repo.getProjectKey());
            if (live == null || !branch.equals(live)) {
                // 分支不对不在这里改：prepareForAsk 会明确拒绝并让用户去点「切换分支」
                return false;
            }
            String local = gitService.headCommitId(dir);
            String remote = gitService.mirrorBranchCommitId(repo, branch);
            if (remote == null || remote.equals(local)) {
                return false;
            }
            long t0 = System.currentTimeMillis();
            try {
                gitService.checkoutLatest(repo, dir, branch);
            } catch (Exception e) {
                log.warn("提问前对齐失败，本轮沿用现有工作副本 {}: {}", dir, GitService.rootMessage(e));
                return false;
            }
            log.info("提问前对齐：工作副本 {} 从 {} 更新到 {}（分支 {}），耗时 {} ms",
                    repo.getProjectKey(), GitService.shortId(local), GitService.shortId(remote), branch,
                    System.currentTimeMillis() - t0);
            return true;
        } finally {
            release(projectId);
        }
    }

    /**
     * 一个仓库的代码新鲜度（**只读**：不取锁、不碰网络，读 mirror 的 ref 与工作副本 HEAD）。
     *
     * <p>{@code state} 只有四种：{@code latest}（与镜像里的远端一致）、{@code stale}（落后）、
     * {@code missing}（还没有工作副本）、{@code unknown}（读不出分支 / 镜像还没同步过）。
     */
    public Map<String, Object> freshnessOf(BizProject project, GitProject repo) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("repoKey", repo.getProjectKey());
        m.put("displayName", repo.getDisplayName());
        Workspace ws = find(project.getId(), repo.getProjectKey());
        Path dir = dirOf(project.getSpaceKey(), repo.getProjectKey());
        boolean hasGit = Files.exists(dir.resolve(".git"));
        String branch = ws == null ? null : TextUtil.trimToNull(ws.getBranch());
        if (hasGit) {
            String live = gitService.currentBranch(dir);
            if (live != null) {
                branch = live;
            }
        }
        String local = hasGit ? gitService.headCommitId(dir) : null;
        String remote = branch == null ? null : gitService.mirrorBranchCommitId(repo, branch);
        String state;
        if (branch == null) {
            state = "unknown";
        } else if (local == null) {
            state = "missing";
        } else if (remote == null) {
            state = "unknown";
        } else {
            state = remote.equals(local) ? "latest" : "stale";
        }
        m.put("branch", branch);
        m.put("localHead", GitService.shortId(local));
        m.put("remoteHead", GitService.shortId(remote));
        m.put("state", state);
        m.put("updatedAt", ws == null || ws.getUpdatedAt() == null ? null : ws.getUpdatedAt().getTime());
        return m;
    }

    private Workspace prepareInternal(BizProject project, GitProject repo, String branch, boolean force,
                                      boolean allowSwitch) throws Exception {
        Workspace ws = workspaceRepository.findByProjectIdAndRepoKey(project.getId(), repo.getProjectKey())
                .orElseGet(Workspace::new);
        Path dir = dirOf(project.getSpaceKey(), repo.getProjectKey());

        boolean isNew = ws.getId() == null;
        if (isNew) {
            ws.setProjectId(project.getId());
            ws.setWorkspaceKey(project.getSpaceKey());
            ws.setRepoKey(repo.getProjectKey());
            ws.setPath(dir.toString());
            ws.setCreatedAt(new Date());
            ws.setAccessCount(0L);
        }

        boolean usable = Files.exists(dir.resolve(".git"));
        String live = usable ? liveBranch(project, repo.getProjectKey()) : null;

        // ── 提问路径（allowSwitch = false）的硬约束 ──────────────────────────────
        // 共享副本只要**已经同步好**（登记为 READY、.git 在、能读出分支），提问就一个字都不改它：
        // 不 checkout、不 clean、不 reset、连状态都不重写。分支不对就明确拒绝，
        // 绝不替用户把整个项目的副本切走 —— 那会把正在看代码的同事读到一半换掉。
        // 这样"提问期间工作副本不会被改写"才是一条真不变量，AnalysisService 的每轮校验只是兜底。
        //
        // 为什么要看 READY：首次 clone 是"先建 .git、再慢慢拉对象"的，中途 .git 已经存在但文件不全，
        // 此时放行会让第二次提问拿到半份代码。状态不是 READY 就退到下面那条会等锁的路上去排队，
        // 等真正在同步的人弄完，再由锁内的磁盘实况判断决定"其实不用再动"。
        if (!allowSwitch && !force && usable && STATUS_READY.equals(ws.getStatus())) {
            if (live == null) {
                // 读不出分支：可能是 .git 一时被占用（Windows 文件锁），也可能仓库真的坏了。
                // 这种情况绝不能去 reset（会把别人正在读的目录推平），让用户重试或先清空间。
                throw new IllegalStateException("这个项目的共享代码副本暂时读不出分支（可能正被占用或已损坏）："
                        + "请稍后重试；如果一直这样，到「空间与清理」删掉这个空间后重新提问。");
            }
            if (!branch.equals(live)) {
                throw new IllegalStateException("这个项目的共享代码副本现在在分支 " + live + " 上，"
                        + "本次提问要的是 " + branch + "。提问不会自动切换分支（切了会让正在看代码的同事读到一半被换掉）："
                        + "请先在页面顶部的分支里切到 " + branch + "，再提问。");
            }
            return finishReady(ws, dir, branch, false);
        }

        boolean needSync = needsSync(ws, dir, branch, force);
        if (!needSync) {
            return finishReady(ws, dir, branch, false);
        }

        // ── 从这里开始可能要就地改写工作副本（首次 clone / 切分支 / 强制对齐）────
        // 先登记"正在同步"（只是给人看的状态），再独占，再动手。
        // 这次想做什么：下面几条拒绝/改写日志都要说清动作，管理员才能对上是点了切分支还是拉取代码
        String action = force ? "强制对齐（拉取代码）" : (live == null ? "首次克隆（或副本已损坏需重建）" : "切换分支");
        ws.setStatus(STATUS_SYNCING);
        ws.setStatusMessage("正在同步 " + repo.getDisplayName() + " @ " + branch);
        ws.setLastAccessAt(new Date());
        ws = workspaceRepository.save(ws);

        // 有人正在按别的分支提问时，这次改写会把副本 checkout 走、把他读的代码换掉：拒绝并说明。
        // （提问路径在上面已经不可能走到这里，这里兜的是"显式切分支/拉取代码"与刚检查完就有人开始提问的窗口）
        if (isAskActive(project.getId()) && live != null && !branch.equals(live)) {
            // “为什么我切不了分支/拉不了代码”最常见的答案：记下副本现在在哪个分支、被谁的提问占着
            log.warn("拒绝{}：工作副本 {} 现在在分支 {}，该项目上有人正在按分支 {} 提问，改写会把他读的代码换掉",
                    action, ws.getWorkspaceKey(), branch, live);
            throw new IllegalStateException("这个项目上有人正在按分支 " + live + " 提问，切到 "
                    + branch + " 会把他正在读的代码换掉。请等这次分析结束后再问，或改用分支 " + live + "。");
        }
        if (!acquire(project.getId(), WRITE_LOCK_WAIT_SECONDS)) {
            log.warn("拒绝{}：等待 {} 秒仍未取得工作副本 {} 的写锁（该项目正在同步代码或切换分支）",
                    action, WRITE_LOCK_WAIT_SECONDS, ws.getWorkspaceKey());
            throw new IllegalStateException("同一个项目正在同步代码或切换分支，等待 "
                    + WRITE_LOCK_WAIT_SECONDS + " 秒仍未轮到，请稍后再试。");
        }
        boolean mutated = false;
        try {
            // 拿到锁后再判一次：可能别人刚把这份副本同步好了（同分支、.git 在），那就不必再动。
            // 注意这里**不能**看 status —— 它可能是我们刚写进去的 SYNCING（或是别人留下的 ERROR），
            // 只看磁盘实况：force / 读不出分支 / 分支不对，三者都不成立就一个字都不改。
            String nowLive = Files.exists(dir.resolve(".git")) ? liveBranch(project, repo.getProjectKey()) : null;
            boolean stillNeed = force || nowLive == null || !branch.equals(nowLive);
            if (stillNeed) {
                long syncStart = System.currentTimeMillis();
                try {
                    gitService.ensureWorkspace(repo, dir, branch);
                    mutated = true;
                    // 真改写了工作副本才记 INFO：这是“谁在什么时候把哪个项目的副本切到了哪、花了多久”的唯一线索
                    log.info("{}：工作副本 {} 已按分支 {} 改写完成，耗时 {} ms",
                            action, ws.getWorkspaceKey(), branch, System.currentTimeMillis() - syncStart);
                } catch (Exception e) {
                    // 只有"真的同步失败"才记 ERROR；等锁超时、被拒绝之类不算
                    log.error("{}失败：工作副本 {} 同步到分支 {} 出错，耗时 {} ms",
                            action, ws.getWorkspaceKey(), branch, System.currentTimeMillis() - syncStart, e);
                    ws.setStatus(STATUS_ERROR);
                    ws.setStatusMessage("同步失败: " + GitService.rootMessage(e));
                    ws.setUpdatedAt(new Date());
                    workspaceRepository.save(ws);
                    throw e;
                }
            }
        } finally {
            release(project.getId());
        }
        return finishReady(ws, dir, branch, mutated);
    }

    /**
     * 补齐登记信息并保存（**不碰文件**）。
     *
     * @param recomputeSize 本次是否真的动过工作副本。没动过就不重算体积：全量遍历几十万个文件
     *                      要数百毫秒到数秒，而同一个分支上反复追问时目录根本没变
     *                      （要精确值走 refreshSizes / 清理任务那条路）
     */
    private Workspace finishReady(Workspace ws, Path dir, String branch, boolean recomputeSize) {
        ws.setBranch(branch);
        ws.setPath(dir.toString());
        ws.setStatus(STATUS_READY);
        ws.setStatusMessage(buildStatusMessage(dir, branch));
        if (recomputeSize || ws.getSizeBytes() == null) {
            ws.setSizeBytes(GitService.directorySize(dir, false));
        }
        ws.setUpdatedAt(new Date());
        ws.setLastAccessAt(new Date());
        ws.setAccessCount((ws.getAccessCount() == null ? 0L : ws.getAccessCount()) + 1L);
        return workspaceRepository.save(ws);
    }

    /**
     * 是否需要"就地改写工作副本"：首次 clone、目录没了、状态不是 READY、或者分支对不上。
     *
     * <p>注意它只看登记信息，用于**决定要不要去排队取写锁**；真正动手之前还会在锁内按磁盘实况
     * （{@code .git} 在不在、实际检出哪个分支）再判一次，见 {@link #prepareInternal}。
     */
    private boolean needsSync(Workspace ws, Path dir, String branch, boolean force) {
        return force
                || ws.getId() == null
                || !Files.exists(dir.resolve(".git"))
                || !STATUS_READY.equals(ws.getStatus())
                || !branch.equals(ws.getBranch());
    }

    private String buildStatusMessage(Path dir, String branch) {
        String head = gitService.headCommitInfo(dir);
        return "分支 " + branch + (head == null ? "" : " · " + head);
    }

    public Path dirOf(String spaceKey, String repoKey) {
        return gitService.workspacesDir().resolve(spaceKey).resolve(repoKey).toAbsolutePath().normalize();
    }

    public Path rootOf(String spaceKey) {
        return gitService.workspacesDir().resolve(spaceKey).toAbsolutePath().normalize();
    }

    /** 取出已存在的空间（不触发同步）。 */
    public Workspace find(Long projectId, String repoKey) {
        return workspaceRepository.findByProjectIdAndRepoKey(projectId, repoKey).orElse(null);
    }

    public List<Workspace> listByProject(Long projectId) {
        return workspaceRepository.findByProjectId(projectId);
    }

    /** 刷新 lastAccess —— 用于「只是切了个分支但没提问」的场景。 */
    public void touch(Long projectId, String repoKey) {
        Workspace ws = find(projectId, repoKey);
        if (ws != null) {
            ws.setLastAccessAt(new Date());
            ws.setAccessCount((ws.getAccessCount() == null ? 0L : ws.getAccessCount()) + 1L);
            workspaceRepository.save(ws);
        }
    }

    // ------------------------------------------------------------ 盘点

    /** 列出某个项目共享空间里的各个仓库副本及占用。 */
    public Map<String, Object> usageOf(Long projectId) {
        List<Workspace> list = listByProject(projectId);
        long total = 0L;
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (Workspace ws : list) {
            long size = ws.getSizeBytes() == null ? 0L : ws.getSizeBytes();
            total += size;
            Map<String, Object> m = new HashMap<String, Object>();
            m.put("repoKey", ws.getRepoKey());
            m.put("branch", ws.getBranch());
            m.put("status", ws.getStatus());
            m.put("statusMessage", ws.getStatusMessage());
            m.put("sizeBytes", size);
            m.put("sizeText", TextUtil.humanSize(size));
            m.put("lastAccessAt", ws.getLastAccessAt());
            m.put("accessCount", ws.getAccessCount());
            m.put("path", ws.getPath());
            items.add(m);
        }
        Map<String, Object> result = new HashMap<String, Object>();
        result.put("items", items);
        result.put("totalBytes", total);
        result.put("totalText", TextUtil.humanSize(total));
        result.put("projectQuotaMb", props.getWorkspace().getProjectQuotaMb());
        result.put("ttlDays", props.getWorkspace().getTtlDays());
        result.put("count", items.size());
        return result;
    }

    /** 全部项目的空间总览，管理员视图。 */
    public Map<String, Object> globalUsage() {
        List<Workspace> all = workspaceRepository.findAllByOrderByLastAccessAtAsc();
        long total = 0L;
        for (Workspace ws : all) {
            total += ws.getSizeBytes() == null ? 0L : ws.getSizeBytes();
        }
        Map<String, Object> result = new HashMap<String, Object>();
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (Workspace ws : all) {
            Map<String, Object> m = new HashMap<String, Object>();
            m.put("id", ws.getId());
            m.put("projectId", ws.getProjectId());
            m.put("workspaceKey", ws.getWorkspaceKey());
            m.put("repoKey", ws.getRepoKey());
            m.put("branch", ws.getBranch());
            m.put("status", ws.getStatus());
            m.put("sizeText", TextUtil.humanSize(ws.getSizeBytes() == null ? 0L : ws.getSizeBytes()));
            m.put("lastAccessAt", ws.getLastAccessAt());
            items.add(m);
        }
        result.put("items", items);
        result.put("count", all.size());
        result.put("totalBytes", total);
        result.put("totalText", TextUtil.humanSize(total));
        result.put("maxCount", props.getWorkspace().getMaxCount());
        result.put("totalQuotaMb", props.getWorkspace().getTotalQuotaMb());
        result.put("ttlDays", props.getWorkspace().getTtlDays());
        return result;
    }

    // ------------------------------------------------------------ 清理

    /** 检查项目配额，超了直接拒绝新的同步，避免把机器撑爆。 */
    public void checkProjectQuota(Long projectId) {
        Map<String, Object> usage = usageOf(projectId);
        long total = (Long) usage.get("totalBytes");
        long quota = props.getWorkspace().getProjectQuotaMb() * 1024L * 1024L;
        if (quota > 0 && total > quota) {
            // 配额拒绝是“为什么同步不了”最常见的一条：上限与当前值都记下来才能直接定位
            log.warn("项目 {} 的共享空间配额已满：当前占用 {}，上限 {} MB，拒绝本次同步",
                    projectId, TextUtil.humanSize(total), props.getWorkspace().getProjectQuotaMb());
            throw new IllegalStateException("项目共享空间已占用 " + TextUtil.humanSize(total)
                    + "，超过配额 " + props.getWorkspace().getProjectQuotaMb() + " MB。"
                    + "请在「项目空间」里清理不需要的仓库副本后重试。");
        }
    }

    public void deleteByProjectAndRepo(Long projectId, String repoKey) {
        Workspace ws = find(projectId, repoKey);
        if (ws == null) {
            return;
        }
        long t0 = System.currentTimeMillis();
        requireIdleForDelete(projectId, "删除「" + repoKey + "」的代码副本");
        if (!acquireForDelete(projectId)) {
            log.warn("删除项目空间 {} / {} 被拒绝：等待 {} 秒仍未取得写锁（该项目正在同步代码或切换分支，或本次等待被中断）",
                    ws.getWorkspaceKey(), repoKey, WRITE_LOCK_WAIT_SECONDS);
            throw new IllegalStateException("这个项目的空间正在被同步或切换分支，请稍后再删。");
        }
        try {
            GitService.deleteQuietly(dirOf(ws.getWorkspaceKey(), ws.getRepoKey()));
            workspaceRepository.delete(ws);
        } finally {
            release(projectId);
        }
        log.info("已删除项目空间 {} / {}（分支 {}），耗时 {} ms",
                ws.getWorkspaceKey(), repoKey, ws.getBranch(), System.currentTimeMillis() - t0);
    }

    /** 删除某个项目的整个共享空间目录。 */
    public void deleteByProject(Long projectId) {
        List<Workspace> list = listByProject(projectId);
        if (list.isEmpty()) {
            return;
        }
        long t0 = System.currentTimeMillis();
        requireIdleForDelete(projectId, "清空本项目的共享空间");
        String key = list.get(0).getWorkspaceKey();
        if (!acquireForDelete(projectId)) {
            log.warn("清空项目空间 {} 被拒绝：等待 {} 秒仍未取得写锁（该项目正在同步代码或切换分支，或本次等待被中断）",
                    key, WRITE_LOCK_WAIT_SECONDS);
            throw new IllegalStateException("这个项目的空间正在被同步或切换分支，请稍后再删。");
        }
        try {
            for (Workspace ws : list) {
                workspaceRepository.delete(ws);
            }
            GitService.deleteQuietly(rootOf(key));
        } finally {
            release(projectId);
        }
        log.info("已删除项目空间 {}（{} 个仓库副本），耗时 {} ms",
                key, list.size(), System.currentTimeMillis() - t0);
    }

    public void deleteById(Long id) {
        Workspace ws = workspaceRepository.findById(id).orElse(null);
        if (ws == null) {
            return;
        }
        long t0 = System.currentTimeMillis();
        requireIdleForDelete(ws.getProjectId(), "删除这个空间");
        if (!acquireForDelete(ws.getProjectId())) {
            log.warn("删除空间 {} / {} 被拒绝：等待 {} 秒仍未取得写锁（该项目正在同步代码或切换分支，或本次等待被中断）",
                    ws.getWorkspaceKey(), ws.getRepoKey(), WRITE_LOCK_WAIT_SECONDS);
            throw new IllegalStateException("这个项目的空间正在被同步或切换分支，请稍后再删。");
        }
        try {
            GitService.deleteQuietly(dirOf(ws.getWorkspaceKey(), ws.getRepoKey()));
            workspaceRepository.delete(ws);
        } finally {
            release(ws.getProjectId());
        }
        log.info("已删除空间 {} / {}（分支 {}），耗时 {} ms",
                ws.getWorkspaceKey(), ws.getRepoKey(), ws.getBranch(), System.currentTimeMillis() - t0);
    }

    /**
     * 管理员清空全部空间。正在被提问读取的项目会**跳过**（不能把别人正在读的副本删掉），
     * 返回被跳过的项目数，调用方据此提示用户。
     */
    public int deleteAll() {
        long t0 = System.currentTimeMillis();
        List<Workspace> all = workspaceRepository.findAll();
        List<Workspace> removable = new ArrayList<Workspace>();
        java.util.Set<Long> skippedProjects = new java.util.HashSet<Long>();
        for (Workspace ws : all) {
            if (isAskActive(ws.getProjectId()) || !tryLockForCleanup(ws.getProjectId())) {
                skippedProjects.add(ws.getProjectId());
                continue;
            }
            try {
                removable.add(ws);
                GitService.deleteQuietly(dirOf(ws.getWorkspaceKey(), ws.getRepoKey()));
            } finally {
                release(ws.getProjectId());
            }
        }
        if (!removable.isEmpty()) {
            workspaceRepository.deleteAll(removable);
        }
        log.info("已清空空间 {} 条，跳过 {} 个正在提问的项目，耗时 {} ms",
                removable.size(), skippedProjects.size(), System.currentTimeMillis() - t0);
        return skippedProjects.size();
    }

    /** 有人正在这个项目上提问时不许删空间 —— 那会让他的分析直接断在半路。 */
    private void requireIdleForDelete(Long projectId, String action) {
        if (isAskActive(projectId)) {
            // “为什么删不掉空间”：记下是哪个项目被谁的提问占着、想做的动作是什么
            log.warn("{}被拒绝：项目 {} 上有人正在提问（工作副本正被读取），等他结束或点「停止」后再操作",
                    action, projectId);
            throw new IllegalStateException("这个项目上有人正在提问，" + action
                    + "会删掉他正在读的代码。请等这次分析结束后再操作（他可以在问答页点「停止」提前结束）。");
        }
    }

    /** TTL 清理：删除超过 {@code ttl-days} 未被访问的空间。 */
    public int purgeExpired() {
        long ttlMs = props.getWorkspace().getTtlDays() * 24L * 3600L * 1000L;
        Date deadline = new Date(System.currentTimeMillis() - ttlMs);
        List<Workspace> expired = workspaceRepository.findByLastAccessAtBefore(deadline);
        int n = 0;
        for (Workspace ws : expired) {
            if (skipForCleanup(ws)) {
                continue;
            }
            try {
                GitService.deleteQuietly(dirOf(ws.getWorkspaceKey(), ws.getRepoKey()));
                workspaceRepository.delete(ws);
                n++;
            } finally {
                release(ws.getProjectId());
            }
        }
        if (n > 0) {
            log.info("TTL 清理：删除 {} 个空闲超过 {} 天的空间", n, props.getWorkspace().getTtlDays());
        }
        removeOrphanDirs();
        return n;
    }

    /** LRU 淘汰：空间数量或总占用超限时，从最久未使用的开始删。 */
    public int enforceQuota() {
        List<Workspace> all = workspaceRepository.findAllByOrderByLastAccessAtAsc();
        int maxCount = props.getWorkspace().getMaxCount();
        long maxBytes = props.getWorkspace().getTotalQuotaMb() * 1024L * 1024L;

        long total = 0L;
        for (Workspace ws : all) {
            total += ws.getSizeBytes() == null ? 0L : ws.getSizeBytes();
        }
        int removed = 0;
        int skipped = 0;
        int idx = 0;
        int count = all.size();
        while (idx < all.size() && ((maxCount > 0 && count > maxCount) || (maxBytes > 0 && total > maxBytes))) {
            Workspace victim = all.get(idx++);
            if (skipForCleanup(victim)) {
                // 正在被提问读取、或有人正在同步：跳过这个，继续找下一个可淘汰的。
                // 注意 count/total 只在真删掉时才减，所以被跳过的"超额部分"会让这轮提前正常结束 ——
                // 那属于"暂时删不动"，要留一条日志，否则管理员只看得到"配额还超着但清理什么都没干"。
                skipped++;
                continue;
            }
            total -= victim.getSizeBytes() == null ? 0L : victim.getSizeBytes();
            count--;
            try {
                GitService.deleteQuietly(dirOf(victim.getWorkspaceKey(), victim.getRepoKey()));
                workspaceRepository.delete(victim);
                removed++;
            } finally {
                release(victim.getProjectId());
            }
        }
        if (removed > 0) {
            log.info("LRU 淘汰：删除 {} 个最久未使用的空间", removed);
        }
        if (skipped > 0 || (maxCount > 0 && count > maxCount) || (maxBytes > 0 && total > maxBytes)) {
            log.warn("LRU 淘汰：本轮有 {} 个空间因正在被使用而跳过；清理后仍超限（数量 {}/{}，占用 {} MB/{} MB），"
                            + "等这些提问结束后下一轮清理会继续",
                    skipped, count, maxCount, total / (1024 * 1024), props.getWorkspace().getTotalQuotaMb());
        }
        return removed;
    }

    /** 删除磁盘上存在、注册表里没有的项目空间目录。 */
    public int removeOrphanDirs() {
        Path workspaces = gitService.workspacesDir();
        if (!Files.isDirectory(workspaces)) {
            return 0;
        }
        List<Workspace> all = workspaceRepository.findAll();
        Map<String, Boolean> known = new HashMap<String, Boolean>();
        for (Workspace ws : all) {
            known.put(ws.getWorkspaceKey(), Boolean.TRUE);
        }
        int removed = 0;
        // DirectoryStream 必须关：Windows 上没关的目录句柄会让这个目录删不掉、改不了名，
        // 而 deleteQuietly 是"删不掉就算了"，于是注册表里的行删了、磁盘目录还在
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(workspaces)) {
            for (Path child : stream) {
                if (!Files.isDirectory(child)) {
                    continue;
                }
                String name = child.getFileName().toString();
                if (!known.containsKey(name)) {
                    GitService.deleteQuietly(child);
                    removed++;
                    log.info("清理孤儿目录 {}", child);
                }
            }
        } catch (IOException e) {
            log.warn("扫描空间目录失败: {}", e.getMessage());
        }
        return removed;
    }

    /** 重算全部空间占用（定时任务里调用，供配额判断使用）。 */
    public void refreshSizes() {
        List<Workspace> all = workspaceRepository.findAll();
        for (Workspace ws : all) {
            Path dir = dirOf(ws.getWorkspaceKey(), ws.getRepoKey());
            if (!Files.exists(dir)) {
                ws.setStatus(STATUS_ERROR);
                ws.setStatusMessage("目录已被清理，下次提问会自动重建");
                ws.setSizeBytes(0L);
            } else {
                ws.setSizeBytes(GitService.directorySize(dir, false));
            }
            workspaceRepository.save(ws);
        }
    }

    /** 按最后访问时间倒序返回（管理员页面用）。 */
    public List<Workspace> listAllOrderByLastAccessDesc() {
        List<Workspace> all = new ArrayList<Workspace>(workspaceRepository.findAll());
        Collections.sort(all, new Comparator<Workspace>() {
            @Override
            public int compare(Workspace a, Workspace b) {
                Date da = a.getLastAccessAt();
                Date db = b.getLastAccessAt();
                if (da == null && db == null) {
                    return 0;
                }
                if (da == null) {
                    return 1;
                }
                if (db == null) {
                    return -1;
                }
                return db.compareTo(da);
            }
        });
        return all;
    }
}
