package org.odyssey.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 工单问答会话/消息存储（spec-phase2 §4.3）：
 * chat_session 按创建者隔离，列表按 updated_at 倒序（继续对话的会话排前）；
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

    /** 创建指定类型的会话（kind：qa = 工单问答 / support = 智能支持），返回 id */
    public long createSession(String user, String title, String kind) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at, kind)"
                        + " VALUES (?, ?, ?, ?, ?)", title, user, now, now, kind);
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);
    }

    /** 某用户的工单问答会话列表（新更新的在前） */
    public List<Map<String, Object>> listSessions(String user) {
        return listSessions(user, "qa");
    }

    /** 某用户指定类型（kind）的会话列表（新更新的在前） */
    public List<Map<String, Object>> listSessions(String user, String kind) {
        return jdbc.queryForList("SELECT id, title, created_at, updated_at"
                + " FROM chat_session WHERE created_by = ? AND kind = ?"
                + " ORDER BY updated_at DESC, id DESC", user, kind);
    }

    /** 单个会话（不存在返回 null） */
    public Map<String, Object> findSession(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, title, created_by, created_at, updated_at"
                        + " FROM chat_session WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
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

    /** 删除会话并级联删除消息 */
    public void deleteSession(long id) {
        jdbc.update("DELETE FROM chat_message WHERE session_id = ?", id);
        jdbc.update("DELETE FROM chat_session WHERE id = ?", id);
    }

    /** 会话内消息（时间正序）；refs_json/attachments_json 为原始 JSON 字符串，解析在服务/接口层 */
    public List<Map<String, Object>> messages(long sessionId) {
        return jdbc.queryForList("SELECT id, role, content_md, refs_json, attachments_json, created_at"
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
        String refsJson = null;
        if (refs != null && !refs.isEmpty()) {
            try {
                refsJson = mapper.writeValueAsString(refs);
            } catch (IOException e) {
                throw new IllegalStateException("refs 序列化失败", e);
            }
        }
        jdbc.update("INSERT INTO chat_message(session_id, role, content_md, refs_json, attachments_json, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                sessionId, role, contentMd, refsJson, attachmentsJson, System.currentTimeMillis());
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_message", Long.class);
    }

    /** 会话消息数（标题生成与轮次判断用） */
    public int messageCount(long sessionId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ?", Integer.class, sessionId);
        return count == null ? 0 : count;
    }
}
