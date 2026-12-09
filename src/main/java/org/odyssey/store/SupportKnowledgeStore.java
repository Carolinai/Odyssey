package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 排查知识库存储（智能支持 m2）：
 * 问答终态 AI 提炼（source=session）与手动增编（source=manual）共用的知识条目表；
 * list(q) 按 title / content_md 模糊检索（SQLite LIKE 对 ASCII 不区分大小写）。
 * create 用 KeyHolder 在同一连接上取自增 id（SQLiteDataSource 每次 jdbc 调用开新连接，
 * 事后 SELECT MAX(id) 并发时会串号，照 SupportAskStore / BuildInfoScanStore 先例）。
 */
@Repository
public class SupportKnowledgeStore {

    private final JdbcTemplate jdbc;

    public SupportKnowledgeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 新增知识条目，返回 id；sessionId 可为 null（手动新增不关联会话） */
    public long create(Long sessionId, String title, String contentMd,
                       String source, String createdBy) {
        long now = System.currentTimeMillis();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO knowledge(session_id, title, content_md, source, created_by, created_at, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setObject(1, sessionId);
            ps.setString(2, title);
            ps.setString(3, contentMd);
            ps.setString(4, source);
            ps.setString(5, createdBy);
            ps.setLong(6, now);
            ps.setLong(7, now);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /** 全部知识条目（最近更新的在前） */
    public List<Map<String, Object>> list() {
        return list(null);
    }

    /** 按关键词检索（命中 title 或 content_md 即返回）；q 空/ null 时等同全量 */
    public List<Map<String, Object>> list(String q) {
        if (q == null || q.trim().isEmpty()) {
            return jdbc.queryForList("SELECT id, session_id, title, content_md, source,"
                    + " created_by, created_at, updated_at"
                    + " FROM knowledge ORDER BY updated_at DESC, id DESC");
        }
        String like = "%" + q.trim() + "%";
        return jdbc.queryForList("SELECT id, session_id, title, content_md, source,"
                        + " created_by, created_at, updated_at"
                        + " FROM knowledge WHERE title LIKE ? OR content_md LIKE ?"
                        + " ORDER BY updated_at DESC, id DESC", like, like);
    }

    /**
     * 某会话指定来源的知识条目（时间正序）：
     * 防重复提炼用——resolve 联动提炼前查该会话是否已有 source='session' 的条目。
     */
    public List<Map<String, Object>> listBySession(long sessionId, String source) {
        return jdbc.queryForList("SELECT id, session_id, title, content_md, source,"
                        + " created_by, created_at, updated_at"
                        + " FROM knowledge WHERE session_id = ? AND source = ? ORDER BY id",
                sessionId, source);
    }

    /** 单条知识（不存在返回 null） */
    public Map<String, Object> get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, title, content_md, source,"
                        + " created_by, created_at, updated_at"
                        + " FROM knowledge WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 编辑知识条目（标题/正文），推进 updated_at；source/created_by/created_at 保持不变 */
    public void update(long id, String title, String contentMd) {
        jdbc.update("UPDATE knowledge SET title = ?, content_md = ?, updated_at = ? WHERE id = ?",
                title, contentMd, System.currentTimeMillis(), id);
    }

    /** 删除知识条目 */
    public void delete(long id) {
        jdbc.update("DELETE FROM knowledge WHERE id = ?", id);
    }
}
