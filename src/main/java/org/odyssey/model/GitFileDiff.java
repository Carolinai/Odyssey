package org.odyssey.model;

/** GitLab 单条文件差异（commits/:sha 详情接口的 diffs 项） */
public class GitFileDiff {

    private String oldPath;
    private String newPath;
    private String diff;        // unified diff 正文

    public String getOldPath() {
        return oldPath;
    }

    public void setOldPath(String oldPath) {
        this.oldPath = oldPath;
    }

    public String getNewPath() {
        return newPath;
    }

    public void setNewPath(String newPath) {
        this.newPath = newPath;
    }

    public String getDiff() {
        return diff;
    }

    public void setDiff(String diff) {
        this.diff = diff;
    }
}
