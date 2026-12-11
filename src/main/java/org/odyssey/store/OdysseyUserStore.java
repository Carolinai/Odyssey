package org.odyssey.store;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地用户存储（用户体系 Task 1）：odyssey_user 表（DDL 见 TicketSchemaInitializer）。
 *
 * 口径：
 * - account 为主键；password_hash 为 BCrypt 哈希（security/PasswordHasher），
 *   NULL 表示不可本地登录（Jenkins 认证自动建号的同源账号）；
 * - role_key 关联 role 表，create/updateRole 时校验角色存在（本类内直接查 role 表，
 *   不依赖 RoleStore，保持两个存储解耦）；
 * - 对外统一驼峰键（roleKey/jenkinsBound/disabled 等），库里蛇形键不外泄。
 *
 * 建表说明：DDL 由 TicketSchemaInitializer（ApplicationRunner HIGHEST_PRECEDENCE）建好，
 * 本类首次查询时表必然已存在（SQLite 无连接池，ddl 与 dml 分连接执行，不依赖建表顺序）。
 */
@Repository
public class OdysseyUserStore {

    private final JdbcTemplate jdbc;

    public OdysseyUserStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 新建用户：account 重复抛 IllegalArgumentException「账号已存在」（全局处理器转 400）；
     * 账号空白、角色不存在同样抛 IAE。passwordHash 可为 NULL（Jenkins 自动建号通道）。
     */
    public void create(String account, String passwordHash, String name, String roleKey, boolean jenkinsBound) {
        String acc = validateAccount(account);
        if (!roleExists(roleKey)) {
            throw new IllegalArgumentException("角色不存在：" + roleKey);
        }
        if (exists(acc)) {
            throw new IllegalArgumentException("账号已存在：" + acc);
        }
        try {
            jdbc.update("INSERT INTO odyssey_user(account, password_hash, name, role_key,"
                            + " jenkins_bound, disabled, created_at) VALUES (?, ?, ?, ?, ?, 0, ?)",
                    acc, passwordHash, name, roleKey, jenkinsBound ? 1 : 0, System.currentTimeMillis());
        } catch (DataAccessException e) {
            // 并发兜底：预检查通过后仍可能撞主键（单实例下罕见）。
            // Spring 未内置 SQLite 错误码翻译，约束冲突不会转 DuplicateKeyException，
            // 按 UNIQUE 文案识别（先例见 TicketSchemaInitializerTest 同类断言）
            if (String.valueOf(e.getMessage()).contains("UNIQUE")) {
                throw new IllegalArgumentException("账号已存在：" + acc);
            }
            throw e;
        }
    }

    /**
     * 按账号查用户（含 roleKey/jenkinsBound/disabled/passwordHash 全字段）；
     * 不存在返回 null。登录校验与权限拦截用，passwordHash 不外泄给前端接口。
     */
    public Map<String, Object> findByAccount(String account) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT account, password_hash, name, role_key, jenkins_bound, disabled, created_at"
                        + " FROM odyssey_user WHERE account = ?", account);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("account", r.get("account"));
        user.put("passwordHash", r.get("password_hash"));
        user.put("name", r.get("name"));
        user.put("roleKey", r.get("role_key"));
        user.put("jenkinsBound", r.get("jenkins_bound"));
        user.put("disabled", r.get("disabled"));
        user.put("createdAt", r.get("created_at"));
        return user;
    }

    /** 账号是否存在 */
    public boolean exists(String account) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM odyssey_user WHERE account = ?", Integer.class, account);
        return count != null && count > 0;
    }

    /** 用户总数（启动初始化判断表空用） */
    public int countUsers() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM odyssey_user", Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 某角色下的存量用户数（用户体系 Task 5）：删除角色前的前置检查用——
     * 角色下仍有用户时不允许删除（调用方提示先转移用户）。
     */
    public int countByRole(String roleKey) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM odyssey_user WHERE role_key = ?", Integer.class, roleKey);
        return count == null ? 0 : count;
    }

    /**
     * 更新密码哈希（管理员重置入口，Task 4）：账号不存在抛 IAE。哈希由调用方经
     * PasswordHasher 生成，本层不校验格式。
     */
    public void updatePassword(String account, String hash) {
        requireExists(account);
        jdbc.update("UPDATE odyssey_user SET password_hash = ? WHERE account = ?", hash, account);
    }

    /** 更新用户角色：账号或目标角色不存在抛 IAE */
    public void updateRole(String account, String roleKey) {
        requireExists(account);
        if (!roleExists(roleKey)) {
            throw new IllegalArgumentException("角色不存在：" + roleKey);
        }
        jdbc.update("UPDATE odyssey_user SET role_key = ? WHERE account = ?", roleKey, account);
    }

    /**
     * Jenkins 登录链路的原子封装（计划 Task 1 接口，Task 2 登录双通道接入）：
     * 账号须已存在（不存在抛 IAE「账号不存在」）；disabled=1 抛 IAE「账号已禁用」
     * （控制器统一转 401 拒绝登录）；校验通过后仅更新显示名并置 jenkins_bound=1——
     * 不改角色、不碰密码哈希（计划口径：Jenkins 登录对已有账号只同步这两个字段）。
     * 自动建号分支（账号不存在时 create member）由控制器先行处理，不在此方法内。
     */
    public void verifyAndUpdateLogin(String account, String name) {
        requireExists(account);
        Object disabled = findByAccount(account).get("disabled");
        if (disabled instanceof Number && ((Number) disabled).intValue() == 1) {
            throw new IllegalArgumentException("账号已禁用");
        }
        jdbc.update("UPDATE odyssey_user SET name = ?, jenkins_bound = 1 WHERE account = ?",
                name, account);
    }

    /** 禁用/启用账号（disabled=1 时登录与权限一律拦截）：账号不存在抛 IAE */
    public void setDisabled(String account, boolean disabled) {
        requireExists(account);
        jdbc.update("UPDATE odyssey_user SET disabled = ? WHERE account = ?",
                disabled ? 1 : 0, account);
    }

    /**
     * 用户全量列表（管理页用）：含 jenkinsBound/disabled 标记，不含 passwordHash；
     * 按 created_at 正序（同批建号按 account 字典序稳定输出）。
     */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT account, name, role_key, jenkins_bound, disabled, created_at"
                        + " FROM odyssey_user ORDER BY created_at, account");
        List<Map<String, Object>> users = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> user = new LinkedHashMap<>();
            user.put("account", r.get("account"));
            user.put("name", r.get("name"));
            user.put("roleKey", r.get("role_key"));
            user.put("jenkinsBound", r.get("jenkins_bound"));
            user.put("disabled", r.get("disabled"));
            user.put("createdAt", r.get("created_at"));
            users.add(user);
        }
        return users;
    }

    /** 账号存在性校验，不存在抛 IAE（更新类方法共用） */
    private void requireExists(String account) {
        if (account == null || account.trim().isEmpty() || !exists(account)) {
            throw new IllegalArgumentException("账号不存在：" + account);
        }
    }

    /** 账号校验：非空、去首尾空白；返回归一后的账号 */
    private String validateAccount(String account) {
        if (account == null || account.trim().isEmpty()) {
            throw new IllegalArgumentException("账号不能为空");
        }
        return account.trim();
    }

    /** 角色是否存在（直接查 role 表，不依赖 RoleStore） */
    private boolean roleExists(String roleKey) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM role WHERE role_key = ?", Integer.class, roleKey);
        return count != null && count > 0;
    }
}
