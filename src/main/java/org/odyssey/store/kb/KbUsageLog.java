package org.odyssey.store.kb;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识库问答使用记录值对象（B2 Task 11）：对应 kb_usage_log 一行（PRD 5.5）。
 *
 * <p>log_id 由调用方生成 UUID——「至少一次写入 + 幂等去重」的去重键在调用侧统一，
 * 重试链路复用同一 log_id 即不会重复计数。scopeFolderId 传固定标识 "ALL" 表示「全部知识库」模式（F-011），普通值为 folder_id。
 */
public class KbUsageLog {

    /** 回答成功 */
    public static final String RESULT_ANSWERED = "answered";
    /** 拒答（检索命中不足，PRD 拒答边界） */
    public static final String RESULT_REFUSED = "refused";
    /** 调用异常 */
    public static final String RESULT_ERROR = "error";

    /** 幂等去重键，调用方生成 UUID（必填） */
    private String logId;
    /** 提问人账号 */
    private String userId;
    /** 提问时间 yyyy-MM-dd HH:mm */
    private String askAt;
    /** 统计日期 yyyy-MM-dd（ask_at 的日期部分，B3 按日聚合键） */
    private String statDate;
    /** 所属会话 id */
    private String conversationId;
    /** 是否会话首轮提问 */
    private boolean newConversation;
    /** 检索范围：固定标识 "ALL" = 全部知识库（F-011），其余为 folder_id */
    private String scopeFolderId;
    /** answered / refused / error */
    private String resultType;
    /** 命中文档 id 集合 */
    private List<String> citedDocIds = new ArrayList<>();
    /** 实际使用的模型名 */
    private String modelUsed;
    /** 本次提问是否带图 */
    private boolean hasImage;
    /** 是否命中技能（B7 技能中心启用，先建齐字段） */
    private boolean skillUsed;
    /** 本次问答耗时（毫秒） */
    private long durationMs;

    public String getLogId() {
        return logId;
    }

    public void setLogId(String logId) {
        this.logId = logId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getAskAt() {
        return askAt;
    }

    public void setAskAt(String askAt) {
        this.askAt = askAt;
    }

    public String getStatDate() {
        return statDate;
    }

    public void setStatDate(String statDate) {
        this.statDate = statDate;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public boolean isNewConversation() {
        return newConversation;
    }

    public void setNewConversation(boolean newConversation) {
        this.newConversation = newConversation;
    }

    public String getScopeFolderId() {
        return scopeFolderId;
    }

    public void setScopeFolderId(String scopeFolderId) {
        this.scopeFolderId = scopeFolderId;
    }

    public String getResultType() {
        return resultType;
    }

    public void setResultType(String resultType) {
        this.resultType = resultType;
    }

    public List<String> getCitedDocIds() {
        return citedDocIds;
    }

    public void setCitedDocIds(List<String> citedDocIds) {
        this.citedDocIds = citedDocIds == null ? new ArrayList<>() : citedDocIds;
    }

    public String getModelUsed() {
        return modelUsed;
    }

    public void setModelUsed(String modelUsed) {
        this.modelUsed = modelUsed;
    }

    public boolean isHasImage() {
        return hasImage;
    }

    public void setHasImage(boolean hasImage) {
        this.hasImage = hasImage;
    }

    public boolean isSkillUsed() {
        return skillUsed;
    }

    public void setSkillUsed(boolean skillUsed) {
        this.skillUsed = skillUsed;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(long durationMs) {
        this.durationMs = durationMs;
    }
}
