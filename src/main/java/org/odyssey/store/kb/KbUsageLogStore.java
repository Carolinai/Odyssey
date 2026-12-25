package org.odyssey.store.kb;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collections;

/**
 * 知识库问答使用记录存储（AI 知识库 B2 Task 11）：kb_usage_log 表
 * （DDL 见 KbChatSchemaInitializer，构造器内幂等建表）。
 *
 * <p>口径（PRD 5.5/第 10 章实现约束）：
 * <ul>
 *   <li>写入模式 = 「至少一次 + 幂等去重」：log_id（调用方生成 UUID）作主键去重键，
 *       同一 log_id 重复 append 直接跳过并返回 false，不抛错——调用方重试链路
 *       复用同一 log_id 即不会重复计数；</li>
 *   <li>本任务只做 append，按用户/日期/文件夹等维度的聚合查询是 B3 统计批次的事；</li>
 *   <li>cited_doc_ids 用 JSON 文本列存（Jackson 序列化），空统一 "[]"。</li>
 * </ul>
 */
@Repository
public class KbUsageLogStore {

    private final JdbcTemplate jdbc;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    public KbUsageLogStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // 构造器内幂等建表：测试与生产两侧统一走这一条路
        new KbChatSchemaInitializer(jdbc).ensureTables();
    }

    /**
     * 追加一条使用记录（幂等）：log_id 已存在则跳过并返回 false（不更新不重复计数），
     * 新写入返回 true。校验：log_id 必填、result_type 限 answered/refused/error。
     */
    public boolean append(KbUsageLog logRow) {
        if (logRow == null || logRow.getLogId() == null || logRow.getLogId().trim().isEmpty()) {
            throw new IllegalArgumentException("使用记录 log_id 不能为空（调用方生成 UUID）");
        }
        String resultType = logRow.getResultType();
        if (!KbUsageLog.RESULT_ANSWERED.equals(resultType)
                && !KbUsageLog.RESULT_REFUSED.equals(resultType)
                && !KbUsageLog.RESULT_ERROR.equals(resultType)) {
            throw new IllegalArgumentException("result_type 只能是 answered/refused/error：" + resultType);
        }
        String logId = logRow.getLogId().trim();
        // 幂等去重：主键已存在即跳过（至少一次写入语义下的安全重放）
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_usage_log WHERE log_id = ?", Integer.class, logId);
        if (exists != null && exists > 0) {
            return false;
        }
        jdbc.update("INSERT INTO kb_usage_log(log_id, user_id, ask_at, stat_date, conversation_id,"
                        + " is_new_conversation, scope_folder_id, result_type, cited_doc_ids,"
                        + " model_used, has_image, skill_used, duration_ms)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                logId, logRow.getUserId(), logRow.getAskAt(), logRow.getStatDate(),
                logRow.getConversationId(), logRow.isNewConversation() ? 1 : 0,
                logRow.getScopeFolderId(), resultType, toJson(logRow.getCitedDocIds()),
                logRow.getModelUsed(), logRow.isHasImage() ? 1 : 0,
                logRow.isSkillUsed() ? 1 : 0, logRow.getDurationMs());
        return true;
    }

    /** 集合 → JSON 文本（null/空统一 "[]"）；序列化失败抛 IllegalStateException */
    private String toJson(java.util.List<String> list) {
        try {
            return mapper.writeValueAsString(list == null ? Collections.emptyList() : list);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cited_doc_ids 序列化 JSON 失败", e);
        }
    }
}
