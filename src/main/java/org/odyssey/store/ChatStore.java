package org.odyssey.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 工单问答会话/消息存储（spec-phase2 §4.3）：
 * chat_session 列表语义（优化轮）：owner=本人（归属人）或 created_by=本人（原提问人），
 * 按 updated_at 倒序（继续对话的会话排前）；
 * chat_message 多轮持久化，assistant 消息的 refs_json 记录引用的工单 uuid 列表。
 */
@Repository
public class ChatStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();

    public ChatStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 创建会话，返回 id；title 可为 null（首条提问后由服务层补）；默认 qa（工单问答）类型 */
    public long createSession(String user, String title) {
        return createSession(user, title, "qa");
    }

    /**
     * 创建指定类型的会话（kind：qa = 工单问答 / support = 智能支持），返回 id。
     * 优化轮：创建即归属——owner = created_by（新状态机 open → forwarded → resolved，
     * 转派后 owner 改指向新归属人，created_by 恒为原提问人）。
     */
    public long createSession(String user, String title, String kind) {
        return createSession(user, title, kind, null);
    }

    /**
     * 创建会话并可携带绑定客户（优化轮 task 6）：新建支持会话必填 customerName
     * （校验在接口层），AI 排查按该客户锁定；qa 会话与存量路径传 null。
     */
    public long createSession(String user, String title, String kind, String customerName) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at, kind, owner, customer_name)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                title, user, now, now, kind, user, customerName);
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);
    }

    /** 某用户的工单问答会话列表（新更新的在前） */
    public List<Map<String, Object>> listSessions(String user) {
        return listSessions(user, "qa");
    }

    /**
     * 某用户指定类型（kind）的会话列表（新更新的在前）。
     * 优化轮单归属人模型：本人是归属人（owner = 本人）或本人是原提问人（created_by = 本人）
     * 的会话都出现在列表中；三期转派追踪（forward-trace Task 1）扩展可见性：
     * 本人出现在 session_forward_log 转派链中（from_user/to_user 任一命中，如前任归属人
     * 转回提交者后）的会话也可见——用 EXISTS 子查询走 idx_forward_log_session 索引，
     * 避免全量读出后内存合并；列表级透出 status/created_by/owner/group_id，
     * 供前端渲染状态徽标与「当前由 xx 处理中」提示。
     */
    public List<Map<String, Object>> listSessions(String user, String kind) {
        return jdbc.queryForList("SELECT s.id, s.title, s.created_at, s.updated_at,"
                        + " s.status, s.created_by, s.owner, s.group_id"
                        + " FROM chat_session s WHERE s.kind = ?"
                        + " AND (s.created_by = ? OR s.owner = ?"
                        + " OR EXISTS (SELECT 1 FROM session_forward_log f"
                        + "   WHERE f.session_id = s.id AND (f.from_user = ? OR f.to_user = ?)))"
                        + " ORDER BY s.updated_at DESC, s.id DESC", kind, user, user, user, user);
    }

    /**
     * 转派给本人（owner = 本人）且处于 forwarded 态的会话列表（新更新的在前），
     * 红点计数数据源（GET /api/support/forwarded-count）；
     * 仅透出列表级字段，不泄露消息等无关内容。
     */
    public List<Map<String, Object>> listByStatusFor(String user) {
        return jdbc.queryForList("SELECT id, title, created_at, updated_at, status, created_by, owner"
                + " FROM chat_session WHERE owner = ? AND status = 'forwarded' AND kind = 'support'"
                + " ORDER BY updated_at DESC, id DESC", user);
    }

    /** 单个会话（不存在返回 null）；含状态机列（status/owner/group_id/ticket_number）
     * 与绑定客户（customer_name，优化轮 task 6，存量会话为 NULL） */
    public Map<String, Object> findSession(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, title, created_by, created_at, updated_at,"
                        + " status, owner, group_id, ticket_number, customer_name"
                        + " FROM chat_session WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 更新会话状态（open / forwarded / resolved；流转约束由服务层负责） */
    public void setStatus(long id, String status) {
        jdbc.update("UPDATE chat_session SET status = ? WHERE id = ?", status, id);
    }

    /** 变更会话归属人（转派）：仅当前归属人可发起，校验在服务/接口层 */
    public void setOwner(long id, String owner) {
        jdbc.update("UPDATE chat_session SET owner = ? WHERE id = ?", owner, id);
    }

    /** 记录/清除转派项目组 id（groupId 为 null 表示个人转派，清除组关联） */
    public void setGroupId(long id, Long groupId) {
        jdbc.update("UPDATE chat_session SET group_id = ? WHERE id = ?", groupId, id);
    }

    /** 回填关联工单号（智能支持 m2 工单草稿→回填链路） */
    public void setTicketNumber(long id, String number) {
        jdbc.update("UPDATE chat_session SET ticket_number = ? WHERE id = ?", number, id);
    }

    /** 首条提问后补会话标题 */
    public void setTitle(long id, String title) {
        jdbc.update("UPDATE chat_session SET title = ? WHERE id = ?", title, id);
    }

    /** 继续对话时推进更新时间（列表排序用） */
    public void touch(long id) {
        jdbc.update("UPDATE chat_session SET updated_at = ? WHERE id = ?",
                System.currentTimeMillis(), id);
    }

    /** 删除会话并级联删除消息与转派链日志 */
    public void deleteSession(long id) {
        jdbc.update("DELETE FROM chat_message WHERE session_id = ?", id);
        jdbc.update("DELETE FROM session_forward_log WHERE session_id = ?", id);
        jdbc.update("DELETE FROM chat_session WHERE id = ?", id);
    }

    // ------------------------------------------------------------------
    // 转派链日志（三期 forward-trace Task 1）：每次成功转派一条，
    // 支撑转派追踪时间线展示与「历史参与人可读不可写」可见性口径
    // ------------------------------------------------------------------

    /**
     * 追加一条转派链日志：fromUser 发起人（转派时的当前归属人）；
     * toUser 与 toGroupId 二填一——个人/转回转派只填 toUser（组转派二者都填：
     * toUser 记实际接管账号即优先接收人，toGroupId 记组 id）。
     */
    public void addForwardLog(long sessionId, String fromUser, String toUser, Long toGroupId) {
        jdbc.update("INSERT INTO session_forward_log"
                        + "(session_id, from_user, to_user, to_group_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?)",
                sessionId, fromUser, toUser, toGroupId, System.currentTimeMillis());
    }

    /** 某会话的转派链日志（时间正序，同毫秒按 id 稳定排序） */
    public List<Map<String, Object>> forwardLog(long sessionId) {
        return jdbc.queryForList("SELECT id, session_id, from_user, to_user, to_group_id, created_at"
                + " FROM session_forward_log WHERE session_id = ? ORDER BY created_at, id", sessionId);
    }

    /**
     * 某会话转派链的历史参与人账号集（from_user + to_user 合并去重）：
     * canRead / listSessions 可见性扩展与 requireWriteSession 的「历史参与人 400」判定数据源。
     */
    public List<String> forwardParticipants(long sessionId) {
        return jdbc.queryForList("SELECT DISTINCT account FROM ("
                        + "SELECT from_user AS account FROM session_forward_log WHERE session_id = ?"
                        + " UNION SELECT to_user FROM session_forward_log"
                        + " WHERE session_id = ? AND to_user IS NOT NULL)",
                String.class, sessionId, sessionId);
    }

    /** 会话内消息（时间正序）；refs_json/attachments_json 为原始 JSON 字符串，解析在服务/接口层；
     * ask_id 为 assistant 消息关联的 support_ask.id（智能支持 m2，其余消息为 NULL） */
    public List<Map<String, Object>> messages(long sessionId) {
        return jdbc.queryForList("SELECT id, role, content_md, refs_json, attachments_json, ask_id, created_at"
                + " FROM chat_message WHERE session_id = ? ORDER BY id", sessionId);
    }

    /** 追加一条消息；refs 为引用工单 uuid 列表（空/ null 存 NULL），返回消息 id */
    public long insertMessage(long sessionId, String role, String contentMd, List<String> refs) {
        return insertMessage(sessionId, role, contentMd, refs, null);
    }

    /**
     * 追加一条消息，可携带附件元数据 JSON（attachmentsJson，智能支持 m1）；
     * refs 为引用工单 uuid 列表（空/ null 存 NULL），返回消息 id
     */
    public long insertMessage(long sessionId, String role, String contentMd,
                              List<String> refs, String attachmentsJson) {
        return insertMessage(sessionId, role, contentMd, refs, attachmentsJson, 0L);
    }

    /**
     * 追加一条消息，可携带附件元数据 JSON 与关联的 askId（智能支持 m2 六参重载）：
     * agent 收口落 assistant 消息时带上本次提问的 support_ask.id，供 mark 按 askId 精确映射；
     * askId ≤ 0（user 消息/工单问答等无关联场景）存 NULL，返回消息 id
     */
    public long insertMessage(long sessionId, String role, String contentMd,
                              List<String> refs, String attachmentsJson, long askId) {
        String refsJson = null;
        if (refs != null && !refs.isEmpty()) {
            try {
                refsJson = mapper.writeValueAsString(refs);
            } catch (IOException e) {
                throw new IllegalStateException("refs 序列化失败", e);
            }
        }
        jdbc.update("INSERT INTO chat_message(session_id, role, content_md, refs_json, attachments_json, ask_id, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                sessionId, role, contentMd, refsJson, attachmentsJson,
                askId > 0 ? askId : null, System.currentTimeMillis());
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_message", Long.class);
    }

    /** 会话消息数（标题生成与轮次判断用） */
    public int messageCount(long sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ?", Integer.class, sessionId);
        return count == null ? 0 : count;
    }
}
