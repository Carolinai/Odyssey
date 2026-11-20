package org.odyssey.model;

import java.util.ArrayList;
import java.util.List;

/** GitLab 两分支对比结果：commit 列表（全量）+ 涉及的文件路径（GitLab compare 的 diffs 会截断到 1000 个文件） */
public class GitCompare {

    /** 在 to 分支有、from 分支没有的提交（即 from 侧缺失的修复） */
    private List<GitCommit> commits = new ArrayList<>();

    /** 涉及的文件路径（new_path 去重；不含 diff 正文，正文按需走单 commit 接口） */
    private List<String> diffPaths = new ArrayList<>();

    public List<GitCommit> getCommits() {
        return commits;
    }

    public void setCommits(List<GitCommit> commits) {
        this.commits = commits;
    }

    public List<String> getDiffPaths() {
        return diffPaths;
    }

    public void setDiffPaths(List<String> diffPaths) {
        this.diffPaths = diffPaths;
    }
}
