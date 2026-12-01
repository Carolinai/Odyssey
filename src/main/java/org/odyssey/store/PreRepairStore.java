package org.odyssey.store;

import org.odyssey.model.PreRepair;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

/**
 * 预修复单存储（pre_repair 表，DDL 见 TicketSchemaInitializer）。
 * 状态机：insert（pending）→ markRunning → markDone / markFailed。
 */
@Repository
public class PreRepairStore {

    private final JdbcTemplate jdbc;

    private final RowMapper<PreRepair> mapper = (rs, i) -> {
        PreRepair r = new PreRepair();
        r.setId(rs.getLong("id"));
        r.setTicketUuid(rs.getString("ticket_uuid"));
        int number = rs.getInt("ticket_number");
        r.setTicketNumber(rs.wasNull() ? null : number);
        r.setStatus(rs.getString("status"));
        r.setBaseBranch(rs.getString("base_branch"));
        r.setCompareMode(rs.getString("compare_mode"));
        r.setPasteCommits(rs.getString("paste_commits"));
        r.setContentMd(rs.getString("content_md"));
        r.setError(rs.getString("error"));
        r.setCreatedBy(rs.getString("created_by"));
        long createdAt = rs.getLong("created_at");
        r.setCreatedAt(rs.wasNull() ? null : createdAt);
        long finishedAt = rs.getLong("finished_at");
        r.setFinishedAt(rs.wasNull() ? null : finishedAt);
        return r;
    };

    public PreRepairStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 新建预修复单（status=pending），返回自增 id */
    public long insert(String ticketUuid, Integer ticketNumber, String createdBy) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(conn -> {
            PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO pre_repair(ticket_uuid, ticket_number, status, created_by, created_at) VALUES(?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, ticketUuid);
            if (ticketNumber == null) {
                ps.setNull(2, java.sql.Types.INTEGER);
            } else {
                ps.setInt(2, ticketNumber);
            }
            ps.setString(3, "pending");
            ps.setString(4, createdBy);
            ps.setLong(5, System.currentTimeMillis());
            return ps;
        }, keys);
        return keys.getKey() == null ? -1 : keys.getKey().longValue();
    }

    /** 进入执行态，同时确定对比模式（api/paste）与基准分支 */
    public void markRunning(long id, String compareMode, String baseBranch) {
        jdbc.update("UPDATE pre_repair SET status = 'running', compare_mode = ?, base_branch = ? WHERE id = ?",
                compareMode, baseBranch, id);
    }

    /** 生成完成：落 Markdown 正文 */
    public void markDone(long id, String contentMd) {
        jdbc.update("UPDATE pre_repair SET status = 'done', content_md = ?, finished_at = ? WHERE id = ?",
                contentMd, System.currentTimeMillis(), id);
    }

    /** 生成失败：落失败原因 */
    public void markFailed(long id, String error) {
        jdbc.update("UPDATE pre_repair SET status = 'failed', error = ?, finished_at = ? WHERE id = ?",
                error, System.currentTimeMillis(), id);
    }

    /**
     * 孤儿 pending 兜底：start() 在插入记录后、任务行创建前被数据库锁超时打断时，
     * 记录永远停在 pending（页面一直转圈）。超龄 pending 一律标 failed，返回清理条数。
     */
    public int failStalePending(long staleBefore, String error) {
        return jdbc.update("UPDATE pre_repair SET status = 'failed', error = ?, finished_at = ?"
                        + " WHERE status = 'pending' AND created_at < ?",
                error, System.currentTimeMillis(), staleBefore);
    }

    /** 降级模式回填手动粘贴的 commit 列表 */
    public void savePasteCommits(long id, String pasteCommits) {
        jdbc.update("UPDATE pre_repair SET paste_commits = ? WHERE id = ?", pasteCommits, id);
    }

    public PreRepair findById(long id) {
        return jdbc.queryForObject("SELECT * FROM pre_repair WHERE id = ?", mapper, id);
    }

    /** 最近列表（预修复单页面）：最近完成的在前，进行中/未完成的殿后 */
    public List<PreRepair> listRecent(int limit) {
        return jdbc.query("SELECT * FROM pre_repair ORDER BY "
                + "(CASE WHEN finished_at IS NULL THEN 0 ELSE finished_at END) DESC, id DESC LIMIT ?", mapper, limit);
    }

    private static final String ORDER_RECENT =
            "(CASE WHEN p.finished_at IS NULL THEN 0 ELSE p.finished_at END) DESC, p.id DESC";

    /** 富列表（页面展示）：联工单表带标题/客户；排序同 {@link #listRecent} */
    public List<Map<String, Object>> listRecentRich(int limit) {
        return jdbc.queryForList("SELECT p.*, t.name AS ticket_name, t.customer_name "
                + "FROM pre_repair p LEFT JOIN ticket t ON t.uuid = p.ticket_uuid "
                + "ORDER BY " + ORDER_RECENT + " LIMIT ?", limit);
    }

    /** 富详情：联工单表带标题/客户 */
    public Map<String, Object> findRichById(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT p.*, t.name AS ticket_name, t.customer_name "
                + "FROM pre_repair p LEFT JOIN ticket t ON t.uuid = p.ticket_uuid WHERE p.id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 按工单查历史（富列表，同一工单多次生成的记录） */
    public List<Map<String, Object>> listByTicketRich(String ticketUuid) {
        return jdbc.queryForList("SELECT p.*, t.name AS ticket_name, t.customer_name "
                + "FROM pre_repair p LEFT JOIN ticket t ON t.uuid = p.ticket_uuid "
                + "WHERE p.ticket_uuid = ? ORDER BY " + ORDER_RECENT, ticketUuid);
    }

    /** 按工单查询历史（同一工单多次生成的记录） */
    public List<PreRepair> listByTicket(String ticketUuid) {
        return jdbc.query("SELECT * FROM pre_repair WHERE ticket_uuid = ? ORDER BY id DESC", mapper, ticketUuid);
    }

    /** 该工单是否已有预修复单记录（自动生成的幂等判断） */
    public boolean hasByTicket(String ticketUuid) {
        return !jdbc.queryForList("SELECT 1 FROM pre_repair WHERE ticket_uuid = ? LIMIT 1", ticketUuid).isEmpty();
    }
}
