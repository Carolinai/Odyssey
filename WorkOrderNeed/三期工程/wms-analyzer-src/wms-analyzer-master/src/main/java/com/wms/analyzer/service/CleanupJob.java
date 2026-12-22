package com.wms.analyzer.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.domain.ChatSession;
import com.wms.analyzer.repository.AttachmentRepository;
import com.wms.analyzer.repository.ChatMessageRepository;
import com.wms.analyzer.repository.ChatSessionRepository;

/**
 * 定时清理任务。解决“空间/附件/会话只增不减”的问题。
 *
 * <p>每天按 {@code app.workspace.cleanup-cron}（默认 03:10）执行三步：
 * <ol>
 *   <li>TTL：删除空闲超过 {@code ttl-days} 天的代码空间；</li>
 *   <li>LRU：空间数量/总容量超限时，淘汰最久未使用的；</li>
 *   <li>附件与会话：清理过期日志附件与孤儿会话记录（被审计记录引用过的附件不在此列，见 {@link #purgeAttachments}）。</li>
 * </ol>
 */
@Component
public class CleanupJob {

    private static final Logger log = LoggerFactory.getLogger(CleanupJob.class);

    private final AppProperties props;
    private final WorkspaceService workspaceService;
    private final AttachmentRepository attachmentRepository;
    private final ChatSessionRepository chatSessionRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final GitService gitService;

    public CleanupJob(AppProperties props,
                      WorkspaceService workspaceService,
                      AttachmentRepository attachmentRepository,
                      ChatSessionRepository chatSessionRepository,
                      ChatMessageRepository chatMessageRepository,
                      GitService gitService) {
        this.props = props;
        this.workspaceService = workspaceService;
        this.attachmentRepository = attachmentRepository;
        this.chatSessionRepository = chatSessionRepository;
        this.chatMessageRepository = chatMessageRepository;
        this.gitService = gitService;
    }

    @Scheduled(cron = "${app.workspace.cleanup-cron:0 10 3 * * ?}")
    public void scheduledCleanup() {
        log.info("===== 空间清理任务开始 =====");
        try {
            CleanupReport report = runCleanup();
            log.info("===== 空间清理任务结束：{} =====", report.summary());
        } catch (Exception e) {
            log.error("空间清理任务异常", e);
        }
    }

    /** 供管理员手动触发的完整清理。 */
    public CleanupReport runCleanup() {
        // 定时任务与管理员点「立即清理」可能同时进来：同一批 victim 会被两个线程各删一次，
        // 对已经删掉的行再 delete 会抛异常并中断整轮（后面的步骤就都不跑了）。所以整轮串行。
        if (!running.tryLock()) {
            CleanupReport busy = new CleanupReport();
            log.info("已有清理任务在跑，本次跳过");
            return busy;
        }
        try {
            return doRunCleanup();
        } finally {
            running.unlock();
        }
    }

    private final java.util.concurrent.locks.ReentrantLock running =
            new java.util.concurrent.locks.ReentrantLock();

    private CleanupReport doRunCleanup() {
        CleanupReport report = new CleanupReport();
        try {
            workspaceService.refreshSizes();
        } catch (Exception e) {
            log.warn("重算空间占用失败: {}", e.getMessage());
        }
        report.expiredSpaces = safeInt(new CallableInt() {
            @Override
            public int call() {
                return workspaceService.purgeExpired();
            }
        });
        report.lruEvicted = safeInt(new CallableInt() {
            @Override
            public int call() {
                return workspaceService.enforceQuota();
            }
        });
        report.attachments = purgeAttachments(report);
        report.sessions = purgeSessions();
        report.mirrorBytes = GitService.directorySize(gitService.mirrorsDir(), false);
        return report;
    }

    private interface CallableInt {
        int call();
    }

    private int safeInt(CallableInt c) {
        try {
            return c.call();
        } catch (Exception e) {
            log.warn("清理步骤失败: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 清理过期日志附件（磁盘 + 数据库）。
     *
     * <p><b>被审计记录引用过的（{@code pinned}）不清理</b>：审计是永久保留的底账，
     * 审计详情里挂着这些日志的下载入口，文件一删那条记录就再也补不回来。
     * 代价是这部分日志会一直占磁盘 —— 这是刻意的取舍，别在这里"顺手把它们也清了"。
     *
     * @param report 顺手把"跳过几个"记进清理结果，界面上要说清楚有哪些是故意留下的
     * @return 真的删掉几个
     */
    private int purgeAttachments(CleanupReport report) {
        long ttlMs = props.getAttachment().getTtlDays() * 24L * 3600L * 1000L;
        Date deadline = new Date(System.currentTimeMillis() - ttlMs);
        List<Attachment> list = attachmentRepository.findByCreatedAtBefore(deadline);
        int removed = 0;
        int pinned = 0;
        for (Attachment a : list) {
            if (Boolean.TRUE.equals(a.getPinned())) {
                pinned++;
                continue;
            }
            try {
                if (a.getStoredPath() != null) {
                    Files.deleteIfExists(java.nio.file.Paths.get(a.getStoredPath()));
                }
            } catch (IOException ignore) {
                // ignore
            }
            attachmentRepository.delete(a);
            removed++;
        }
        if (pinned > 0) {
            report.attachmentPinnedKept = pinned;
            log.info("附件清理：{} 个到期删除，{} 个被审计记录引用、保留不删", removed, pinned);
        }
        // 清理磁盘上没有任何数据库记录认领的附件目录
        // （被保留的附件目录非空，本来就不会被收走；这里只管真正的空目录）
        Path root = gitService.attachmentsDir();
        if (Files.isDirectory(root)) {
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path dir : stream) {
                    if (!Files.isDirectory(dir)) {
                        continue;
                    }
                    boolean empty;
                    try (java.util.stream.Stream<Path> s = Files.list(dir)) {
                        empty = !s.findFirst().isPresent();
                    }
                    if (empty) {
                        GitService.deleteQuietly(dir);
                    }
                }
            } catch (IOException ignore) {
                // ignore
            }
        }
        return removed;
    }

    /** 清理过期会话（连带消息）。 */
    private int purgeSessions() {
        long ttlMs = props.getAttachment().getTtlDays() * 24L * 3600L * 1000L;
        Date deadline = new Date(System.currentTimeMillis() - ttlMs);
        List<ChatSession> list = chatSessionRepository.findByUpdatedAtBefore(deadline);
        for (ChatSession s : list) {
            chatMessageRepository.deleteBySessionId(s.getId());
            chatSessionRepository.delete(s);
        }
        return list.size();
    }

    /** 清理结果，用于界面回显。 */
    public static class CleanupReport {
        public int expiredSpaces;
        public int lruEvicted;
        public int attachments;
        /** 这一轮里"到期了但被审计记录引用、故意留下"的日志附件数（不为 0 时界面上要说明）。 */
        public int attachmentPinnedKept;
        public int sessions;
        public long mirrorBytes;

        public String summary() {
            // 只有真的留下过日志才提这一句：平时这句不出现，免得每次清理都念一遍无关的话
            String kept = attachmentPinnedKept > 0
                    ? " 个（另有 " + attachmentPinnedKept + " 个被审计记录引用、保留不删）"
                    : " 个";
            return "TTL 删除空间 " + expiredSpaces
                    + " 个, LRU 淘汰 " + lruEvicted
                    + " 个, 清理附件 " + attachments + kept
                    + ", 清理会话 " + sessions + " 个";
        }
    }
}
