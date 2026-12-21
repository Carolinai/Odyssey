package org.odyssey.store;

import org.odyssey.model.OnesComment;
import org.odyssey.model.OnesRef;
import org.odyssey.model.OnesTicket;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 工单助手 SQLite 存取（同步写入 + 同步日志/状态）。
 * 看板统计查询见后续工单（issues #06）。
 *
 * 幂等约定：工单按 uuid UPSERT；产品线/模块/评论/历史按 ticket_uuid 先删后插，
 * 重复同步不产生重复数据。
 */
@Repository
public class TicketStore {

    private static final String TICKET_UPSERT =
            "INSERT INTO ticket(uuid, number, name, description_text, status_category, status_name, "
                    + "priority, assign_uuid, assign_name, owner_uuid, owner_name, customer_uuid, "
                    + "customer_name, create_time, deadline, server_update_stamp, synced_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                    + "ON CONFLICT(uuid) DO UPDATE SET "
                    + "number=excluded.number, name=excluded.name, description_text=excluded.description_text, "
                    + "status_category=excluded.status_category, status_name=excluded.status_name, "
                    + "priority=excluded.priority, assign_uuid=excluded.assign_uuid, assign_name=excluded.assign_name, "
                    + "owner_uuid=excluded.owner_uuid, owner_name=excluded.owner_name, "
                    + "customer_uuid=excluded.customer_uuid, customer_name=excluded.customer_name, "
                    + "create_time=excluded.create_time, deadline=excluded.deadline, "
                    + "server_update_stamp=excluded.server_update_stamp, synced_at=excluded.synced_at";

    private final JdbcTemplate jdbc;

    public TicketStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- 工单写入 ----

    /** 写入/更新一条工单及其产品线、产品模块关联；返回是否为本次新增（同步后自动生成预修复单用） */
    public boolean upsertTicket(OnesTicket t, long syncedAt) {
        boolean existing = !jdbc.queryForList("SELECT 1 FROM ticket WHERE uuid = ?", t.getUuid()).isEmpty();
        jdbc.update(TICKET_UPSERT,
                t.getUuid(), t.getNumber(), t.getName(), t.getDescriptionText(),
                t.getStatusCategory(), t.getStatusName(), t.getPriority(),
                t.getAssignUuid(), t.getAssignName(), t.getOwnerUuid(), t.getOwnerName(),
                t.getCustomerUuid(), t.getCustomerName(), t.getCreateTimeMs(), t.getDeadline(),
                t.getServerUpdateStampMs(), syncedAt);

        jdbc.update("DELETE FROM ticket_product WHERE ticket_uuid = ?", t.getUuid());
        for (OnesRef p : t.getProducts()) {
            jdbc.update("INSERT OR IGNORE INTO ticket_product(ticket_uuid, product_uuid, product_name) VALUES (?,?,?)",
                    t.getUuid(), p.getUuid(), p.getName());
        }
        jdbc.update("DELETE FROM ticket_module WHERE ticket_uuid = ?", t.getUuid());
        for (OnesRef m : t.getModules()) {
            jdbc.update("INSERT OR IGNORE INTO ticket_module(ticket_uuid, module_uuid, module_name) VALUES (?,?,?)",
                    t.getUuid(), m.getUuid(), m.getName());
        }
        jdbc.update("DELETE FROM ticket_watcher WHERE ticket_uuid = ?", t.getUuid());
        for (OnesRef w : t.getWatchers()) {
            jdbc.update("INSERT OR IGNORE INTO ticket_watcher(ticket_uuid, watcher_uuid) VALUES (?,?)",
                    t.getUuid(), w.getUuid());
        }
        return !existing;
    }

    /**
     * 重算工单解决时间 resolved_at（issue 25）：= ticket_history 最后一次转入「已解决类」
     * 状态的时间；待确认/待发布（已打回待确认、已处理未发布）不计入，口径与看板解决时间
     * （TicketStatsStore 的 rat_done）一致。「已解决类」状态名动态取自 ticket 表
     * （status_category='done'），不硬编码。无流转历史的工单置 NULL（历史缺失约 12%）。
     *
     * uuids 为 null/空时全表重算（启动回填，幂等）；否则只重算指定工单（增量同步收尾用）。
     */
    public void refreshResolvedAt(List<String> uuids) {
        String sql = "UPDATE ticket SET resolved_at = ("
                + "SELECT MAX(h.send_time) FROM ticket_history h"
                + " WHERE h.ticket_uuid = ticket.uuid AND h.field_name = '状态'"
                + " AND h.new_value IN (SELECT DISTINCT status_name FROM ticket"
                + " WHERE status_category = 'done'))";
        if (uuids == null || uuids.isEmpty()) {
            jdbc.update(sql);
            return;
        }
        StringJoiner in = new StringJoiner(",");
        for (int i = 0; i < uuids.size(); i++) {
            in.add("?");
        }
        jdbc.update(sql + " WHERE uuid IN (" + in + ")", uuids.toArray());
    }

    /** 重写一条工单的动态流（评论 + 历史），评论人姓名经 userNames 解析 */
    public void replaceMessages(String ticketUuid, List<OnesComment> comments,
                                List<org.odyssey.model.OnesHistory> histories,
                                Map<String, String> userNames) {
        jdbc.update("DELETE FROM ticket_comment WHERE ticket_uuid = ?", ticketUuid);
        for (OnesComment c : comments) {
            jdbc.update("INSERT OR REPLACE INTO ticket_comment(uuid, ticket_uuid, from_uuid, from_name, send_time, text) VALUES (?,?,?,?,?,?)",
                    c.getUuid(), ticketUuid, c.getFromUuid(),
                    c.getFromUuid() == null ? null : userNames.get(c.getFromUuid()),
                    c.getSendTimeMs(), c.getText());
        }
        jdbc.update("DELETE FROM ticket_history WHERE ticket_uuid = ?", ticketUuid);
        for (org.odyssey.model.OnesHistory h : histories) {
            jdbc.update("INSERT INTO ticket_history(ticket_uuid, send_time, operator_uuid, field_name, old_value, new_value) VALUES (?,?,?,?,?,?)",
                    h.getTicketUuid(), h.getSendTimeMs(), h.getOperatorUuid(),
                    h.getFieldName(), h.getOldValue(), h.getNewValue());
        }
    }

    /** 更新 ONES 用户缓存（uuid → 姓名） */
    public void upsertUsers(Map<String, String> userNames) {
        for (Map.Entry<String, String> e : userNames.entrySet()) {
            jdbc.update("INSERT OR REPLACE INTO ones_user(uuid, name) VALUES (?,?)",
                    e.getKey(), e.getValue());
        }
    }

    // ---- 单工单查询（预修复单/问答等 AI 场景的语料来源） ----

    /** 按 uuid 查单张工单，不存在返回 null */
    public Map<String, Object> findByUuid(String uuid) {
        List<Map<String, Object>> rows =
                jdbc.queryForList("SELECT * FROM ticket WHERE uuid = ?", uuid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 按工单号查单张工单（页面触发预修复单时的工单检索），不存在返回 null */
    public Map<String, Object> findByNumber(int number) {
        List<Map<String, Object>> rows =
                jdbc.queryForList("SELECT * FROM ticket WHERE number = ?", number);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 工单评论（时间正序） */
    public List<Map<String, Object>> comments(String ticketUuid) {
        return jdbc.queryForList(
                "SELECT from_name, send_time, text FROM ticket_comment "
                        + "WHERE ticket_uuid = ? ORDER BY send_time", ticketUuid);
    }

    /** 工单的产品线名（去重，逗号分隔；无则空串） */
    public String products(String ticketUuid) {
        List<String> names = jdbc.queryForList(
                "SELECT DISTINCT product_name FROM ticket_product WHERE ticket_uuid = ?",
                String.class, ticketUuid);
        return String.join("、", names);
    }

    // ---- 问答检索（spec-phase2 §4.2：客户名/产品线/关键词命中） ----

    /** 按客户名查工单（时间倒序，限条数） */
    public List<Map<String, Object>> searchByCustomer(String customerName, int limit) {
        return jdbc.queryForList("SELECT * FROM ticket WHERE customer_name = ?"
                + " ORDER BY create_time DESC LIMIT ?", customerName, limit);
    }

    /** 按产品线名查工单（时间倒序，限条数） */
    public List<Map<String, Object>> searchByProduct(String productName, int limit) {
        return jdbc.queryForList("SELECT t.* FROM ticket t"
                + " JOIN ticket_product p ON p.ticket_uuid = t.uuid"
                + " WHERE p.product_name = ?"
                + " ORDER BY t.create_time DESC LIMIT ?", productName, limit);
    }

    /** 按状态类目查最近工单（问题只提到状态、无其他命中时的兜底） */
    public List<Map<String, Object>> searchByStatus(String statusCategory, int limit) {
        return jdbc.queryForList("SELECT * FROM ticket WHERE status_category = ?"
                + " ORDER BY create_time DESC LIMIT ?", statusCategory, limit);
    }

    /**
     * 按评论人姓名查其评论过的工单（问答「评论人信号」：问题提到某人 → 该人评论过的
     * 工单全部纳入候选，如 #387074 的关键信息只在吴志林的评论里）。时间倒序，限条数。
     */
    public List<Map<String, Object>> searchByCommenter(String fromName, int limit) {
        return jdbc.queryForList("SELECT DISTINCT t.* FROM ticket_comment c"
                + " JOIN ticket t ON t.uuid = c.ticket_uuid"
                + " WHERE c.from_name = ?"
                + " ORDER BY t.create_time DESC LIMIT ?", fromName, limit);
    }

    /** 评论人姓名清单（去重；问答「评论人信号」按问题包含评论人姓名匹配用） */
    public List<String> listCommenters() {
        return jdbc.queryForList(
                "SELECT DISTINCT from_name FROM ticket_comment WHERE from_name IS NOT NULL",
                String.class);
    }

    /**
     * 关键词模糊检索：命中工单标题/描述/评论/解决经验（时间倒序，限条数）。
     * 空格分词后逐词 AND 匹配（如「导入 所有者不匹配」两词都要命中才纳入候选）——
     * 整串 LIKE 会因措辞/空格差异漏掉评论里分处两处的关键词。
     */
    public List<Map<String, Object>> searchKeyword(String keyword, int limit) {
        List<String> tokens = new ArrayList<>();
        for (String token : keyword.split("\\s+")) {
            if (!token.trim().isEmpty()) {
                tokens.add("%" + token.trim() + "%");
            }
        }
        if (tokens.isEmpty()) {
            return new ArrayList<>();
        }
        StringBuilder sql = new StringBuilder(
                "SELECT DISTINCT t.* FROM ticket t"
                        + " LEFT JOIN ticket_comment c ON c.ticket_uuid = t.uuid"
                        + " LEFT JOIN insight i ON i.ticket_uuid = t.uuid WHERE ");
        List<String> conds = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (String like : tokens) {
            conds.add("(t.name LIKE ? OR t.description_text LIKE ?"
                    + " OR c.text LIKE ? OR i.content_md LIKE ?)");
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        sql.append(String.join(" AND ", conds));
        sql.append(" ORDER BY t.create_time DESC LIMIT ?");
        args.add(limit);
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /** 库里出现过的产品线名（去重；问答从问题中匹配产品线信号用） */
    public List<String> listProductNames() {
        return jdbc.queryForList(
                "SELECT DISTINCT product_name FROM ticket_product", String.class);
    }

    /** 工单流转记录（时间正序；问答语料的关键流转来源） */
    public List<Map<String, Object>> history(String ticketUuid) {
        return jdbc.queryForList("SELECT send_time, operator_uuid, field_name,"
                + " old_value, new_value FROM ticket_history"
                + " WHERE ticket_uuid = ? ORDER BY send_time", ticketUuid);
    }

    // ---- 定时摘要窗口查询（spec-phase2 §5：近 24h 新增/已解决/待确认·待发布） ----

    /** 近窗口新增工单（按创建时间倒序） */
    public List<Map<String, Object>> listCreatedSince(long sinceMs, int limit) {
        return jdbc.queryForList("SELECT * FROM ticket WHERE create_time >= ?"
                + " ORDER BY create_time DESC LIMIT ?", sinceMs, limit);
    }

    /** 近窗口已解决工单（按流转历史进入 done 类状态的时间判定，解决时间倒序） */
    public List<Map<String, Object>> listResolvedSince(long sinceMs, int limit) {
        List<String> names = jdbc.queryForList(
                "SELECT DISTINCT status_name FROM ticket WHERE status_category = 'done'", String.class);
        if (names.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        StringBuilder in = new StringBuilder();
        List<Object> args = new java.util.ArrayList<>();
        for (String n : names) {
            if (in.length() > 0) in.append(',');
            in.append('?');
            args.add(n);
        }
        args.add(sinceMs);
        args.add(limit);
        return jdbc.queryForList("SELECT DISTINCT t.* FROM ticket t"
                + " JOIN ticket_history h ON h.ticket_uuid = t.uuid"
                + " WHERE h.field_name = '状态' AND h.new_value IN (" + in + ") AND h.send_time >= ?"
                + " ORDER BY h.send_time DESC LIMIT ?", args.toArray());
    }

    /** 待确认/待发布工单（状态名含「待确认/未发布」，不受窗口限制——仍在等处理的活） */
    public List<Map<String, Object>> listPendingRelease(int limit) {
        return jdbc.queryForList("SELECT * FROM ticket"
                + " WHERE status_name LIKE '%待确认%' OR status_name LIKE '%未发布%'"
                + " ORDER BY create_time DESC LIMIT ?", limit);
    }

    // ---- 同步状态（key-value） ----

    public String getState(String key) {        return jdbc.query("SELECT value FROM sync_state WHERE key = ?",
                rs -> rs.next() ? rs.getString(1) : null, key);
    }

    public void setState(String key, String value) {
        jdbc.update("INSERT INTO sync_state(key, value) VALUES (?,?) "
                        + "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                key, value);
    }

    // ---- 同步日志 ----

    /** 开始一次同步（status=running），返回日志 id */
    public long startSyncLog(String type, String triggerType, long startedAt) {
        jdbc.update("INSERT INTO sync_log(type, trigger_type, status, started_at) VALUES (?,?,?,?)",
                type, triggerType, "running", startedAt);
        return jdbc.queryForObject("SELECT id FROM sync_log ORDER BY id DESC LIMIT 1", Long.class);
    }

    /** 结束一次同步：done / failed（failed 时 error 非空） */
    public void finishSyncLog(long id, String status, int ticketCount, int commentCount,
                              int historyCount, long finishedAt, String error) {
        jdbc.update("UPDATE sync_log SET status = ?, finished_at = ?, ticket_count = ?, "
                        + "comment_count = ?, history_count = ?, error = ? WHERE id = ?",
                status, finishedAt, ticketCount, commentCount, historyCount, error, id);
    }

    /** 最近同步日志（时间倒序） */
    public List<Map<String, Object>> recentSyncLogs(int limit) {
        return jdbc.queryForList(
                "SELECT id, type, trigger_type, status, started_at, finished_at, "
                        + "ticket_count, comment_count, history_count, error "
                        + "FROM sync_log ORDER BY id DESC LIMIT ?", limit);
    }
}
