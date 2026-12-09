package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 智能支持知识手册存储（spec-smart-support-m1）：
 * 按 scope 维度（scope_type ∈ global / product / env）存储运维手册/排查指引内容；
 * 同一 scope 同一 key 只保留一行（upsert 幂等），global 级 scope_key 存 NULL。
 * playbook 表没有 (scope_type, scope_key) 唯一约束，幂等由 upsert 内先查后写保证。
 */
@Repository
public class SupportPlaybookStore {

    private final JdbcTemplate jdbc;

    public SupportPlaybookStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 按 scope 写入手册内容：已存在则覆盖（内容/更新人/更新时间），否则新增一行 */
    public void upsert(String scopeType, String scopeKey, String content, String updatedBy) {
        // global 级手册无具体对象，scope_key 统一存 NULL
        String key = "global".equals(scopeType) ? null : scopeKey;
        Long id = findId(scopeType, key);
        long now = System.currentTimeMillis();
        if (id == null) {
            jdbc.update("INSERT INTO playbook(scope_type, scope_key, content, updated_by, updated_at)"
                            + " VALUES (?, ?, ?, ?, ?)", scopeType, key, content, updatedBy, now);
        } else {
            jdbc.update("UPDATE playbook SET content = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                    content, updatedBy, now, id);
        }
    }

    /** 全部手册（按 id 正序） */
    public List<Map<String, Object>> list() {
        return jdbc.queryForList("SELECT id, scope_type, scope_key, content, updated_by, updated_at"
                + " FROM playbook ORDER BY id");
    }

    /** 删除指定手册 */
    public void delete(long id) {
        jdbc.update("DELETE FROM playbook WHERE id = ?", id);
    }

    /** 定位 scope 对应行 id；scopeKey 为 null 时按 IS NULL 匹配（SQLite 中 NULL 不参与 = 比较） */
    private Long findId(String scopeType, String scopeKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id FROM playbook WHERE scope_type = ?"
                        + " AND ((? IS NULL AND scope_key IS NULL) OR scope_key = ?)",
                scopeType, scopeKey, scopeKey);
        return rows.isEmpty() ? null : ((Number) rows.get(0).get("id")).longValue();
    }
}
