package org.odyssey.model;

/**
 * 预修复单（spec-phase2 §3.5）：针对工单生成的代码分析/分支对比/排查指令文档。
 * 状态机 pending → running → done/failed；compare_mode = api（GitLab 对比）/ paste（降级手贴 commit）。
 */
public class PreRepair {

    private long id;
    private String ticketUuid;
    private Integer ticketNumber;
    private String status;
    private String baseBranch;
    private String compareMode;
    private String pasteCommits;
    private String contentMd;
    private String error;
    private String createdBy;
    private Long createdAt;         // Unix 毫秒
    private Long finishedAt;        // Unix 毫秒

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getTicketUuid() {
        return ticketUuid;
    }

    public void setTicketUuid(String ticketUuid) {
        this.ticketUuid = ticketUuid;
    }

    public Integer getTicketNumber() {
        return ticketNumber;
    }

    public void setTicketNumber(Integer ticketNumber) {
        this.ticketNumber = ticketNumber;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getBaseBranch() {
        return baseBranch;
    }

    public void setBaseBranch(String baseBranch) {
        this.baseBranch = baseBranch;
    }

    public String getCompareMode() {
        return compareMode;
    }

    public void setCompareMode(String compareMode) {
        this.compareMode = compareMode;
    }

    public String getPasteCommits() {
        return pasteCommits;
    }

    public void setPasteCommits(String pasteCommits) {
        this.pasteCommits = pasteCommits;
    }

    public String getContentMd() {
        return contentMd;
    }

    public void setContentMd(String contentMd) {
        this.contentMd = contentMd;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Long createdAt) {
        this.createdAt = createdAt;
    }

    public Long getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Long finishedAt) {
        this.finishedAt = finishedAt;
    }
}
