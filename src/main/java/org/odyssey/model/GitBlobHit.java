package org.odyssey.model;

/**
 * GitLab blobs 代码搜索命中（GET /api/v4/projects/{id}/search?scope=blobs 的裁剪字段），
 * 智能支持 GitLab 代码工具（spec-smart-support-m1 Task 8）用。
 *
 * GitLab blobs scope 每条实际含 basename（文件名）/data（命中行内容）/path（完整路径）/
 * startline（起始行号）/ref/project_id——行文本取 data 字段。
 */
public class GitBlobHit {

    /** 命中文件的完整路径（仓库内相对路径） */
    private String path;

    /** 命中行文本（可能含多行，调用方自行压成单行） */
    private String lineText;

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getLineText() {
        return lineText;
    }

    public void setLineText(String lineText) {
        this.lineText = lineText;
    }
}
