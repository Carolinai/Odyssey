package org.odyssey.model;

/** GitLab 提交（commits/compare 接口返回的裁剪字段）；commit 标题里常带 #工单号，是相关性的关键信号 */
public class GitCommit {

    private String sha;
    private String shortId;
    private String title;
    private String authorName;
    private String createdAt;       // ISO 8601 字符串，原样保留

    public String getSha() {
        return sha;
    }

    public void setSha(String sha) {
        this.sha = sha;
    }

    public String getShortId() {
        return shortId;
    }

    public void setShortId(String shortId) {
        this.shortId = shortId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getAuthorName() {
        return authorName;
    }

    public void setAuthorName(String authorName) {
        this.authorName = authorName;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }
}
