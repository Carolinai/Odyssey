package com.wms.analyzer.repository;

import java.util.Date;

/**
 * {@code t_ask_record} 的**定位信息**：只为把审计行对回它的统计行。
 *
 * <p>为什么不直接取 {@link com.wms.analyzer.domain.AskRecord} 实体：这一版的实体上挂着
 * {@code answerSnapshot}（干净回答，列宽 200 万字），而按「人 + 日期」捞一页候选行时，
 * 实体查询会把**每一条的回答正文**都读进内存 —— 我们只想要几个 id 和判重键字段，
 * 正文一个字节都用不上。审计页一翻页就是几 MB 的流量，属于"功能没毛病、内存先撑不住"。
 *
 * <p>所以用一个 JPQL 构造表达式精确挑这七列（见 {@code AskRecordRepository.transcriptKeys}）：
 * 判空也在 SQL 侧做完再回来，大列永远不出库。
 */
public class AskRecordKey {

    private final Long id;
    private final Date createdAt;
    private final Long userId;
    private final String sessionKey;
    private final int toolCalls;
    private final long elapsedMs;
    private final boolean transcriptSaved;

    public AskRecordKey(Long id, Date createdAt, Long userId, String sessionKey,
                        int toolCalls, long elapsedMs, boolean transcriptSaved) {
        this.id = id;
        this.createdAt = createdAt;
        this.userId = userId;
        this.sessionKey = sessionKey;
        this.toolCalls = toolCalls;
        this.elapsedMs = elapsedMs;
        this.transcriptSaved = transcriptSaved;
    }

    public Long getId() {
        return id;
    }

    public Date getCreatedAt() {
        return createdAt;
    }

    public Long getUserId() {
        return userId;
    }

    public String getSessionKey() {
        return sessionKey;
    }

    public int getToolCalls() {
        return toolCalls;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    /** 有没有可下载的问答（答面非空），页面据此决定给不给「下载问答」按钮。 */
    public boolean isTranscriptSaved() {
        return transcriptSaved;
    }
}
