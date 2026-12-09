package org.odyssey.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 登录账号 → 中文姓名映射存储（智能支持优化轮 Task 5）：
 * 数据源是登录时 AuthService 拿到的 Jenkins fullName——登录成功处 upsert，
 * 各端展示点（支持会话列表/转派/解决响应、知识库列表、项目组成员列表等）
 * 凭账号查姓名输出 xxxName 字段；映射缺失由调用方回显账号兜底。
 *
 * 冷启动数据来源：user_name 表上线前，长期令牌用户不会再触发登录，映射永远缺失——
 * 启动时从 SessionStore 存量会话（sessions.json 记录了所有登录过用户的 user/userName）
 * 全量回填（本类 ApplicationRunner，见 run/backfillFromSessions）。
 *
 * 表：user_name(user TEXT PRIMARY KEY, name TEXT, updated_at INTEGER)，
 * DDL 在 TicketSchemaInitializer。与 ones_user（ONES uuid→name，异源）互不相干。
 */
@Repository
public class UserNameStore implements ApplicationRunner, Ordered {

    private static final Logger log = LoggerFactory.getLogger(UserNameStore.class);

    private final JdbcTemplate jdbc;
    private final SessionStore sessionStore;

    public UserNameStore(JdbcTemplate jdbc, SessionStore sessionStore) {
        this.jdbc = jdbc;
        this.sessionStore = sessionStore;
    }

    /**
     * 启动回填（幂等）：把 SessionStore 存量会话里的 (user, userName) 全量 upsert。
     * 排在 TicketSchemaInitializer（HIGHEST_PRECEDENCE，建表迁移）之后执行，
     * 保证 user_name 表已就绪。
     */
    @Override
    public void run(ApplicationArguments args) {
        try {
            backfillFromSessions();
        } catch (Exception e) {
            // 回填是展示增强，失败不阻断启动：登录双写兜底仍会随下次登录补齐
            log.warn("user_name 启动回填失败（不影响启动）：{}", e.getMessage());
        }
    }

    /**
     * 从 SessionStore 存量会话回填映射：userName 空白的跳过（保留旧映射），
     * 幂等覆盖（与登录 upsert 同一写入口径）。包级可见供测试直接调用。
     */
    void backfillFromSessions() {
        int count = 0;
        for (SessionStore.SessionInfo info : sessionStore.readAll().values()) {
            String user = info.getUser();
            String name = info.getUserName();
            if (user == null || user.trim().isEmpty()
                    || name == null || name.trim().isEmpty()) {
                continue;
            }
            upsert(user.trim(), name.trim());
            count++;
        }
        if (count > 0) {
            log.info("user_name 启动回填完成：{} 个账号已从存量会话写入", count);
        }
    }

    /** 排在所有 runner 最后：只保证晚于建表（HIGHEST_PRECEDENCE）即可 */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * 登录成功后写入/刷新映射（幂等）：同账号重复 upsert 是更新而非新增
     *（INSERT OR REPLACE 整行覆盖，name 与 updated_at 同步刷新）。
     */
    public void upsert(String user, String name) {
        jdbc.update("INSERT OR REPLACE INTO user_name(user, name, updated_at) VALUES (?, ?, ?)",
                user, name, System.currentTimeMillis());
    }

    /** 查账号的中文姓名；无映射（或姓名为空）返回 null，由调用方回显账号兜底 */
    public String nameOf(String user) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name FROM user_name WHERE user = ?", user);
        if (rows.isEmpty()) {
            return null;
        }
        Object name = rows.get(0).get("name");
        if (name == null || String.valueOf(name).trim().isEmpty()) {
            return null;
        }
        return String.valueOf(name);
    }

    /** 全量映射（user → name），前端一次性拉取兜底渲染用；按最近刷新在前排序 */
    public Map<String, String> all() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT user, name FROM user_name ORDER BY updated_at DESC, user")) {
            Object name = row.get("name");
            result.put(String.valueOf(row.get("user")),
                    name == null ? null : String.valueOf(name));
        }
        return result;
    }
}
