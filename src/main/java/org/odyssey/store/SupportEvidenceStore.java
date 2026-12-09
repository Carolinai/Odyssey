package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 排查中间证据缓存存储（智能支持优化轮 Task 3）：
 * agent 循环被用户中断时，把已积累的工具轨迹与已生成的部分正文暂存到 ask_evidence 表，
 * 会话维度取最新一条（TTL 24 小时，由调用方按 created_at 判过期），续问时注入语料尾段，
 * 本次收口成功后删除该会话的全部缓存（Q4：无感知续用）。
 */
@Repository
public class SupportEvidenceStore {

    private final JdbcTemplate jdbc;

    public SupportEvidenceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 暂存一条中间证据，返回自增 id（KeyHolder 同连接取号，防并发串号，照 SupportAskStore 先例） */
    public long create(long sessionId, String contentMd) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update((PreparedStatementCreator) con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO ask_evidence(session_id, content_md, created_at) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setObject(1, sessionId);
            ps.setString(2, contentMd);
            ps.setLong(3, System.currentTimeMillis());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /** 某会话最新一条中间证据（不存在返回 null；过期判定由调用方按 created_at 做） */
    public Map<String, Object> listLatest(long sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, content_md, created_at FROM ask_evidence"
                        + " WHERE session_id = ? ORDER BY id DESC LIMIT 1", sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 删除某会话的全部中间证据缓存（收口成功后清理） */
    public void delete(long sessionId) {
        jdbc.update("DELETE FROM ask_evidence WHERE session_id = ?", sessionId);
    }
}
