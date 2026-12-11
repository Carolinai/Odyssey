package org.odyssey.store;

import org.odyssey.security.PermissionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 角色与权限点存储（用户体系 Task 1，Task 5 加事务与删除前用户检查）：
 * role / role_permission 两表（DDL 见 TicketSchemaInitializer）。
 * 权限点 = 页面级 key，清单与默认集口径见 {@link PermissionRegistry}。
 *
 * 口径：
 * - 三内置角色（super_admin/admin/member，built_in=1）由 initBuiltIns 幂等初始化，
 *   仅在 role 表为空时写入（跑两遍不重复；已有自定义改动的角色权限不被启动覆盖）；
 * - super_admin 权限集恒为全部页面权限点，写死在 PermissionRegistry 常量，
 *   不落库、setRolePermissions 拒绝修改；
 * - built_in=1 的角色不可删除，但权限集可配置（super_admin 除外）；
 * - 角色下仍有存量用户时不可删除（先在用户管理页转移）；
 * - 「全量替换权限集」（先 DELETE 后逐条 INSERT）与「删角色级联删权限」
 *   均包在事务里（TransactionTemplate；项目未启用 @EnableTransactionManagement），
 *   中途失败整体回滚，不留半态（T1 审查移交项）。
 */
@Repository
public class RoleStore {

    private static final Logger log = LoggerFactory.getLogger(RoleStore.class);

    /** 内置角色 key 常量（与 PermissionRegistry.defaultPermissionsFor 的分支一致） */
    public static final String SUPER_ADMIN = "super_admin";
    public static final String ADMIN = "admin";
    public static final String MEMBER = "member";

    /** 角色名最大长度（建角色共用，前端同样限制） */
    public static final int MAX_ROLE_NAME_LENGTH = 50;

    private final JdbcTemplate jdbc;
    /** 本地用户存储（deleteRole 前查该角色下存量用户数；反向无依赖，不构成环） */
    private final OdysseyUserStore userStore;
    /** 编程式事务：DELETE+INSERT 的原子封装（StoreConfig 装配，见类注释） */
    private final TransactionTemplate transactionTemplate;
    private final SecureRandom random = new SecureRandom();

    public RoleStore(JdbcTemplate jdbc,
                     OdysseyUserStore userStore,
                     TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.userStore = userStore;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 内置角色与默认权限集初始化（幂等）：仅 role 表为空时写入三内置角色，
     * admin/member 落默认权限集（INSERT OR IGNORE，部分失败下次启动续写）；
     * super_admin 权限集写死在 PermissionRegistry，不入库。表非空直接跳过
     *（跑两遍不炸不重复，也不会把管理页的自定义勾选冲回默认）。
     */
    public void initBuiltIns() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM role", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        jdbc.update("INSERT OR IGNORE INTO role(role_key, name, built_in) VALUES (?, ?, 1)",
                SUPER_ADMIN, "超级管理员");
        jdbc.update("INSERT OR IGNORE INTO role(role_key, name, built_in) VALUES (?, ?, 1)",
                ADMIN, "管理员");
        jdbc.update("INSERT OR IGNORE INTO role(role_key, name, built_in) VALUES (?, ?, 1)",
                MEMBER, "普通成员");
        for (String key : PermissionRegistry.defaultPermissionsFor(ADMIN)) {
            jdbc.update("INSERT OR IGNORE INTO role_permission(role_key, permission_key) VALUES (?, ?)",
                    ADMIN, key);
        }
        for (String key : PermissionRegistry.defaultPermissionsFor(MEMBER)) {
            jdbc.update("INSERT OR IGNORE INTO role_permission(role_key, permission_key) VALUES (?, ?)",
                    MEMBER, key);
        }
        log.info("内置角色初始化完成：super_admin/admin/member 及默认权限集已就绪");
    }

    /**
     * 角色全量列表（含各角色权限点）：super_admin 返回写死的全部权限点；
     * 其余角色读 role_permission。内置角色在前，按 role_key 排序。
     */
    public List<Map<String, Object>> listRoles() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT role_key, name, built_in FROM role ORDER BY built_in DESC, role_key");
        List<Map<String, Object>> roles = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String roleKey = String.valueOf(r.get("role_key"));
            Map<String, Object> role = new LinkedHashMap<>();
            role.put("roleKey", roleKey);
            role.put("name", r.get("name"));
            role.put("builtIn", r.get("built_in"));
            role.put("permissions", listPermissionKeys(roleKey));
            roles.add(role);
        }
        return roles;
    }

    /**
     * 角色的权限点列表：super_admin 恒为全部（写死常量，不读库）；
     * 其余角色读 role_permission（角色不存在或未配置返回空列表，调用方按无权限处理）。
     */
    public List<String> listPermissionKeys(String roleKey) {
        if (SUPER_ADMIN.equals(roleKey)) {
            return new ArrayList<>(PermissionRegistry.SUPER_ADMIN_PERMISSIONS);
        }
        return jdbc.queryForList(
                "SELECT permission_key FROM role_permission WHERE role_key = ?", String.class, roleKey);
    }

    /**
     * 全量替换角色权限集（角色管理页勾选保存）：super_admin 抛 IAE「超级管理员权限不可修改」；
     * 角色不存在、权限点清单含未知 key（不在 PermissionRegistry.ALL_PAGE_KEYS）同样抛 IAE；
     * 非 super_admin 角色授予 users/roles 两个 key 抛 IAE「users/roles 权限点仅超级管理员可用」
     *（审查 I1 修复，防提权链：否则持有 roles 权限的角色可先给自己加 users，再经用户管理页
     * 把任意账号改派为 super_admin——两跳完整提权；与 PermissionRegistry 默认集口径一致，
     * users/roles 仅出现在 super_admin 权限集）。允许传空列表（角色清空权限 = 页面全部不可见）。
     *
     * 原子性（T1 审查移交项修复）：入参先经 LinkedHashSet 去重（重复 key 落一条，
     * 不再撞主键导致半态）；DELETE 全量替换 + INSERT 包在同一事务里（TransactionTemplate），
     * 校验通过后中途写失败（如 INSERT 异常）整体回滚，原权限集原样保留。
     */
    public void setRolePermissions(String roleKey, List<String> permissionKeys) {
        if (SUPER_ADMIN.equals(roleKey)) {
            throw new IllegalArgumentException("超级管理员权限不可修改");
        }
        if (!roleExists(roleKey)) {
            throw new IllegalArgumentException("角色不存在：" + roleKey);
        }
        // 校验 + 去重（LinkedHashSet 保留提交顺序；trim 归一后再判重）
        Set<String> keys = new LinkedHashSet<>();
        if (permissionKeys != null) {
            for (String key : permissionKeys) {
                if (key == null || key.trim().isEmpty()
                        || !PermissionRegistry.ALL_PAGE_KEYS.contains(key.trim())) {
                    throw new IllegalArgumentException("未知权限点：" + key);
                }
                // 审查 I1：users/roles 仅 super_admin 可持有（此处 super_admin 分支已返回）
                String trimmedKey = key.trim();
                if ("users".equals(trimmedKey) || "roles".equals(trimmedKey)) {
                    throw new IllegalArgumentException("users/roles 权限点仅超级管理员可用");
                }
                keys.add(trimmedKey);
            }
        }
        // 全量替换语义：先清后插，勾选保存以提交列表为准（事务保证原子性）
        transactionTemplate.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM role_permission WHERE role_key = ?", roleKey);
            for (String key : keys) {
                jdbc.update("INSERT INTO role_permission(role_key, permission_key) VALUES (?, ?)",
                        roleKey, key);
            }
        });
    }

    /**
     * 自建角色：角色名非空、≤50 字、不与现有角色重名（IAE）；role_key 自动生成
     *（role_ + 8 位随机 hex，撞主键概率可忽略仍做存在性重试）。返回生成的 role_key。
     */
    public String createRole(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("角色名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_ROLE_NAME_LENGTH) {
            throw new IllegalArgumentException("角色名称不能超过 " + MAX_ROLE_NAME_LENGTH
                    + " 字（当前 " + trimmed.length() + " 字）");
        }
        Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM role WHERE name = ?",
                Integer.class, trimmed);
        if (dup != null && dup > 0) {
            throw new IllegalArgumentException("角色名称已存在：" + trimmed);
        }
        String roleKey = generateRoleKey();
        jdbc.update("INSERT INTO role(role_key, name, built_in) VALUES (?, ?, 0)",
                roleKey, trimmed);
        return roleKey;
    }

    /**
     * 删除角色并级联删除其权限配置：内置角色（built_in=1）抛 IAE「内置角色不可删除」；
     * 角色不存在抛 IAE；该角色下仍有存量用户抛 IAE「该角色下仍有 N 个用户，请先转移」
     *（Task 5 口径：删除角色前须先在用户管理页把用户改派到其他角色，避免用户悬空失权）。
     * 删权限 + 删角色两步包在同一事务里（中途失败不删一半）。
     */
    public void deleteRole(String roleKey) {
        Map<String, Object> role = findRole(roleKey);
        if (role == null) {
            throw new IllegalArgumentException("角色不存在：" + roleKey);
        }
        Object builtInVal = role.get("built_in");
        Integer builtIn = builtInVal == null ? null : ((Number) builtInVal).intValue();
        if (builtIn != null && builtIn == 1) {
            throw new IllegalArgumentException("内置角色不可删除：" + roleKey);
        }
        int userCount = userStore.countByRole(roleKey);
        if (userCount > 0) {
            throw new IllegalArgumentException("该角色下仍有 " + userCount + " 个用户，请先转移");
        }
        transactionTemplate.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM role_permission WHERE role_key = ?", roleKey);
            jdbc.update("DELETE FROM role WHERE role_key = ?", roleKey);
        });
    }

    /** 角色是否存在 */
    public boolean roleExists(String roleKey) {
        return findRole(roleKey) != null;
    }

    /** 按角色 key 定位（不存在返回 null） */
    private Map<String, Object> findRole(String roleKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT role_key, name, built_in FROM role WHERE role_key = ?", roleKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 生成 role_key：role_ 前缀 + 8 位随机 hex，撞主键时重试（最多 5 次，之后抛 ISE） */
    private String generateRoleKey() {
        String chars = "0123456789abcdef";
        for (int i = 0; i < 5; i++) {
            StringBuilder sb = new StringBuilder("role_");
            for (int j = 0; j < 8; j++) {
                sb.append(chars.charAt(random.nextInt(chars.length())));
            }
            String key = sb.toString();
            if (!roleExists(key)) {
                return key;
            }
        }
        throw new IllegalStateException("生成角色 key 失败，请重试");
    }
}
