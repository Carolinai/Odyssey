package com.wms.analyzer.service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import lombok.Getter;
import lombok.Setter;

/**
 * 一次提问所对应的代码快照：三端各自的根目录与分支。
 *
 * <p>工具只能在这个范围内活动，越界路径会被直接拒绝。
 */
@Getter
public class ToolContext {

    private final Map<String, ProjectView> projects = new LinkedHashMap<String, ProjectView>();
    private final Long sessionId;

    public ToolContext(Long sessionId) {
        this.sessionId = sessionId;
    }

    public void add(ProjectView view) {
        projects.put(view.getKey(), view);
    }

    public ProjectView get(String key) {
        return projects.get(key);
    }

    public List<ProjectView> all() {
        return new ArrayList<ProjectView>(projects.values());
    }

    /** 按 project 参数解析出要访问的项目集合；project=all 时返回全部。 */
    public List<ProjectView> resolve(String project) {
        List<ProjectView> out = new ArrayList<ProjectView>();
        if (project == null || project.trim().isEmpty() || "all".equalsIgnoreCase(project.trim())) {
            out.addAll(projects.values());
            return out;
        }
        String key = project.trim().toLowerCase();
        ProjectView v = projects.get(key);
        if (v != null) {
            out.add(v);
        }
        return out;
    }

    public String keysJoined() {
        StringBuilder sb = new StringBuilder();
        for (String k : projects.keySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(k);
        }
        return sb.toString();
    }

    /** 单个项目的视图。 */
    @Getter
    public static class ProjectView {
        private final String key;
        private final String displayName;
        private final Path root;
        private final String branch;
        private final String headCommit;
        /** 工作副本 HEAD 的 8 位短提交（统计与日志用）。 */
        private final String headId;
        /** 工作副本是否落后于镜像里的远端：true 时提示词必须声明"结论可能基于旧代码"。 */
        private final boolean stale;
        /** 镜像里同一分支的 8 位短提交；null = 还没同步过（未知，不等于落后）。 */
        private final String remoteHead;

        /**
         * 文件清单缓存，只活在**一次提问**内。
         *
         * <p>每次 {@code search_code} / {@code find_files} 都要遍历一遍整个工作副本，一次提问
         * 几十次工具调用就是几十次全树遍历（{@code project=all} 还要 ×3）。而提问期间
         * 没人会改写这份工作副本 —— 真要有人切分支，工作副本一致性校验会直接中止本次分析
         * （内核不提供轮次边界，所以校验落在工具层：每次工具调用前一次，
         * 用的是 AnalysisService 的 {@code driftChecker}，见 WorkspaceService 的锁说明），
         * 所以遍历结果在一次提问内是稳定的：
         * 缓存到这里既省掉重复遍历，又天然不存在"过期"问题 —— ToolContext 随提问结束一起被回收。
         */
        @Setter
        private List<Path> fileListing;

        public ProjectView(String key, String displayName, Path root, String branch, String headCommit,
                           String headId, boolean stale, String remoteHead) {
            this.key = key;
            this.displayName = displayName;
            this.root = root;
            this.branch = branch;
            this.headCommit = headCommit;
            this.headId = headId;
            this.stale = stale;
            this.remoteHead = remoteHead;
        }
    }
}
