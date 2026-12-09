package org.odyssey.store;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import javax.annotation.PostConstruct;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目组存储（智能支持优化轮 Task 2）：
 * 「委派转发」的组数据——组 = 成员列表 + 同组唯一优先接收人；转给组时优先接收人直接成为会话归属人。
 *
 * 表结构：
 * - project_group(id, name UNIQUE, created_by, created_at)
 * - project_group_member(id, group_id, user, is_priority, created_at)
 *   同组 user 唯一（普通唯一索引）；同组 is_priority=1 至多一人（部分唯一索引 WHERE is_priority=1）。
 *
 * 建表说明：两表 DDL 由本类自行幂等创建（CREATE TABLE IF NOT EXISTS），不进
 * TicketSchemaInitializer——项目组管理独立于工单 schema 迁移，避免与其他任务改动同一文件。
 * 成员仅存账号字符串，不校验账号存在性（转派时才校验，见优化计划 Task 1/接口要点）。
 */
@Repository
public class ProjectGroupStore {

    /** 组名最大长度（建组/改名共用，前端同样限制） */
    public static final int MAX_NAME_LENGTH = 50;

    private final JdbcTemplate jdbc;

    public ProjectGroupStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 启动时幂等建表建索引（SQLite 每次调用独立连接，DDL 逐条执行） */
    @PostConstruct
    public void initSchema() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS project_group (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "name TEXT NOT NULL UNIQUE," +
                "created_by TEXT," +
                "created_at INTEGER)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS project_group_member (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "group_id INTEGER NOT NULL," +
                "user TEXT NOT NULL," +
                "is_priority INTEGER NOT NULL DEFAULT 0," +   // 1 = 优先接收人，同组至多一人
                "created_at INTEGER)");
        // 同组内成员账号唯一
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_pg_member_group_user" +
                " ON project_group_member(group_id, user)");
        // 同组 is_priority=1 至多一人：SQLite 部分唯一索引
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_pg_member_priority" +
                " ON project_group_member(group_id) WHERE is_priority = 1");
    }

    /** 新建项目组，返回 id；组名空白/超长/重名抛 IllegalArgumentException（全局处理器转 400） */
    public long createGroup(String name, String createdBy) {
        String trimmed = validateName(name);
        if (findGroupByName(trimmed) != null) {
            throw new IllegalArgumentException("项目组名称已存在：" + trimmed);
        }
        long now = System.currentTimeMillis();
        // KeyHolder 在同一连接上取自增 id（SQLiteDataSource 每次调用开新连接，
        // 事后 SELECT MAX(id) 并发时会串号，照 SupportKnowledgeStore 先例）
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO project_group(name, created_by, created_at) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, trimmed);
            ps.setString(2, createdBy);
            ps.setLong(3, now);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /** 全部项目组（含成员），按 id 正序；members 内 isPriority 为 0/1 数值 */
    public List<Map<String, Object>> listGroups() {
        List<Map<String, Object>> groups = jdbc.queryForList(
                "SELECT id, name, created_by, created_at FROM project_group ORDER BY id");
        for (Map<String, Object> g : groups) {
            g.put("members", getMembers(((Number) g.get("id")).longValue()));
        }
        return groups;
    }

    /** 单个组（含成员）；不存在返回 null */
    public Map<String, Object> getGroup(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, created_by, created_at FROM project_group WHERE id = ?", id);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> group = rows.get(0);
        group.put("members", getMembers(id));
        return group;
    }

    /** 按名称定位组（不存在返回 null） */
    public Map<String, Object> findGroupByName(String name) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, created_by, created_at FROM project_group WHERE name = ?", name);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 改组名；组不存在/新名空白超长/与其他组重名抛 IllegalArgumentException */
    public void updateGroupName(long id, String name) {
        String trimmed = validateName(name);
        Map<String, Object> group = getGroup(id);
        if (group == null) {
            throw new IllegalArgumentException("项目组不存在：" + id);
        }
        Map<String, Object> sameName = findGroupByName(trimmed);
        if (sameName != null && ((Number) sameName.get("id")).longValue() != id) {
            throw new IllegalArgumentException("项目组名称已存在：" + trimmed);
        }
        jdbc.update("UPDATE project_group SET name = ? WHERE id = ?", trimmed, id);
    }

    /** 删除项目组并级联删除其成员 */
    public void deleteGroup(long id) {
        jdbc.update("DELETE FROM project_group_member WHERE group_id = ?", id);
        jdbc.update("DELETE FROM project_group WHERE id = ?", id);
    }

    /** 组内成员列表（按 created_at、id 正序；isPriority 为 0/1 数值） */
    public List<Map<String, Object>> getMembers(long groupId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, group_id, user, is_priority, created_at"
                        + " FROM project_group_member WHERE group_id = ? ORDER BY created_at, id", groupId);
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            // 对外统一驼峰键，库里蛇形键不外泄
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("user", r.get("user"));
            m.put("isPriority", ((Number) r.get("is_priority")).intValue());
            m.put("createdAt", r.get("created_at"));
            members.add(m);
        }
        return members;
    }

    /**
     * 向组添加成员；isPriority=true 时先把该组其他成员的优先标记清 0，再以 1 插入
     * （部分唯一索引兜底，应用层先清后插保证不触索引冲突）。
     * 组不存在/账号空白/成员重复抛 IllegalArgumentException。
     */
    public void addMember(long groupId, String user, boolean isPriority) {
        if (user == null || user.trim().isEmpty()) {
            throw new IllegalArgumentException("成员账号不能为空");
        }
        String account = user.trim();
        if (getGroup(groupId) == null) {
            throw new IllegalArgumentException("项目组不存在：" + groupId);
        }
        List<Map<String, Object>> members = getMembers(groupId);
        for (Map<String, Object> m : members) {
            if (account.equals(m.get("user"))) {
                throw new IllegalArgumentException("成员已存在：" + account);
            }
        }
        if (isPriority) {
            jdbc.update("UPDATE project_group_member SET is_priority = 0 WHERE group_id = ?", groupId);
        }
        jdbc.update("INSERT INTO project_group_member(group_id, user, is_priority, created_at)"
                        + " VALUES (?, ?, ?, ?)",
                groupId, account, isPriority ? 1 : 0, System.currentTimeMillis());
    }

    /** 移除组内成员；组不存在/成员不存在抛 IllegalArgumentException */
    public void removeMember(long groupId, String user) {
        if (getGroup(groupId) == null) {
            throw new IllegalArgumentException("项目组不存在：" + groupId);
        }
        int removed = jdbc.update(
                "DELETE FROM project_group_member WHERE group_id = ? AND user = ?", groupId, user);
        if (removed == 0) {
            throw new IllegalArgumentException("成员不存在：" + user);
        }
    }

    /**
     * 把组内指定成员设为优先接收人：先清该组全部优先标记，再把目标成员置 1（挤掉旧优先人）。
     * 组不存在/成员不存在抛 IllegalArgumentException。
     */
    public void setPriority(long groupId, String user) {
        if (getGroup(groupId) == null) {
            throw new IllegalArgumentException("项目组不存在：" + groupId);
        }
        // 先校验成员存在，再清旧设新——避免成员不存在时白清了全组优先标记（失败调用不产生副作用）
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM project_group_member WHERE group_id = ? AND user = ?",
                Integer.class, groupId, user);
        if (count == null || count == 0) {
            throw new IllegalArgumentException("成员不存在：" + user);
        }
        jdbc.update("UPDATE project_group_member SET is_priority = 0 WHERE group_id = ?", groupId);
        jdbc.update("UPDATE project_group_member SET is_priority = 1 WHERE group_id = ? AND user = ?",
                groupId, user);
    }

    /** 组名校验：非空、去首尾空白后 ≤50 字；返回归一后的组名 */
    private String validateName(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("项目组名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("项目组名称不能超过 " + MAX_NAME_LENGTH
                    + " 字（当前 " + trimmed.length() + " 字）");
        }
        return trimmed;
    }
}
