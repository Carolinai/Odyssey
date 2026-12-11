package org.odyssey.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.security.PasswordHasher;
import org.odyssey.security.PermissionRegistry;
import org.odyssey.security.UserSystemInitRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用户体系存储测试（用户体系 Task 1）：
 * BCrypt 往返 / 建号与重复账号拦截 / 改角色 / 禁用 / 列表标记 / 内置角色初始化幂等 /
 * 超管自动创建幂等 / 随机密码。
 * 全量上下文加载（@SpringBootTest，数据目录 @TempDir 隔离）；三表 DDL 由
 * TicketSchemaInitializer 启动时建好，chouhp 超管与三内置角色由 UserSystemInitRunner
 * 启动时自动初始化——所以断言一律用相对计数，不假设精确行数。
 */
@SpringBootTest
class UserSystemStoreTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private OdysseyUserStore userStore;

    @Autowired
    private RoleStore roleStore;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private UserSystemInitRunner initRunner;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void BCrypt往返与空哈希恒false() {
        String hash = passwordHasher.hash("初始密码abc123");
        assertTrue(passwordHasher.verify("初始密码abc123", hash), "正确密码应校验通过");
        assertFalse(passwordHasher.verify("错误密码", hash), "错误密码应校验失败");
        // 每次哈希随机盐：同明文两次哈希结果不同，但均可校验通过
        String hash2 = passwordHasher.hash("初始密码abc123");
        assertNotEquals(hash, hash2, "BCrypt 随机盐应使同明文哈希不同");
        assertTrue(passwordHasher.verify("初始密码abc123", hash2));

        // password_hash 为 NULL（Jenkins 同源账号）→ verify 恒 false
        assertFalse(passwordHasher.verify("任意", null), "NULL 哈希应恒校验失败");
        assertFalse(passwordHasher.verify(null, hash));
        assertFalse(passwordHasher.verify("", hash));
        // 哈希串格式非法按校验失败处理而非抛异常
        assertFalse(passwordHasher.verify("任意", "not-a-bcrypt-hash"));
    }

    @Test
    void 建号与重复账号拦截() {
        int before = userStore.countUsers();
        userStore.create("ops_user", passwordHasher.hash("pw123456"), "运维一号", RoleStore.MEMBER, false);
        assertEquals(before + 1, userStore.countUsers(), "建号后总数 +1");

        Map<String, Object> user = userStore.findByAccount("ops_user");
        assertNotNull(user, "按账号可定位新建用户");
        assertEquals("ops_user", user.get("account"));
        assertEquals("运维一号", user.get("name"));
        assertEquals(RoleStore.MEMBER, user.get("roleKey"));
        assertEquals(0, ((Number) user.get("jenkinsBound")).intValue(), "默认非 Jenkins 绑定");
        assertEquals(0, ((Number) user.get("disabled")).intValue(), "默认未禁用");
        assertNotNull(user.get("passwordHash"), "本地账号应有密码哈希");
        assertNotNull(user.get("createdAt"));
        assertTrue(userStore.exists("ops_user"));

        // 重复建号 → IAE「账号已存在」（全局处理器转 400）
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> userStore.create("ops_user", passwordHasher.hash("x"), "重复号", RoleStore.MEMBER, false),
                "重复账号建号应被拦截");
        assertTrue(e.getMessage().contains("账号已存在"), "异常文案应含「账号已存在」");

        // 账号空白 / 角色不存在 → IAE
        assertThrows(IllegalArgumentException.class,
                () -> userStore.create("  ", null, "空白号", RoleStore.MEMBER, false),
                "空白账号应被拦截");
        assertThrows(IllegalArgumentException.class,
                () -> userStore.create("nobody_role", null, "坏角色", "不存在的角色XYZ", false),
                "角色不存在时建号应被拦截");

        // 不存在的账号 → null
        assertNull(userStore.findByAccount("不存在的账号XYZ"));
    }

    @Test
    void updateRole与setDisabled() {
        userStore.create("ops_change", null, "待改号", RoleStore.MEMBER, false);

        userStore.updateRole("ops_change", RoleStore.ADMIN);
        assertEquals(RoleStore.ADMIN, userStore.findByAccount("ops_change").get("roleKey"),
                "改角色应生效");

        userStore.setDisabled("ops_change", true);
        assertEquals(1, ((Number) userStore.findByAccount("ops_change").get("disabled")).intValue(),
                "禁用应生效（disabled=1）");
        userStore.setDisabled("ops_change", false);
        assertEquals(0, ((Number) userStore.findByAccount("ops_change").get("disabled")).intValue(),
                "启用应生效（disabled=0）");

        // 不存在的账号 / 目标角色不存在 → IAE
        assertThrows(IllegalArgumentException.class,
                () -> userStore.updateRole("不存在的账号XYZ", RoleStore.MEMBER),
                "不存在账号改角色应被拦截");
        assertThrows(IllegalArgumentException.class,
                () -> userStore.updateRole("ops_change", "不存在的角色XYZ"),
                "改到不存在角色应被拦截");
        assertThrows(IllegalArgumentException.class,
                () -> userStore.setDisabled("不存在的账号XYZ", true),
                "不存在账号禁用应被拦截");
    }

    @Test
    void list含绑定与禁用标记且不含密码哈希() {
        userStore.create("ops_list", passwordHasher.hash("pw"), "列表号", RoleStore.ADMIN, true);
        boolean found = false;
        for (Map<String, Object> user : userStore.list()) {
            assertFalse(user.containsKey("passwordHash"), "list 不应外泄密码哈希");
            if ("ops_list".equals(user.get("account"))) {
                found = true;
                assertEquals(1, ((Number) user.get("jenkinsBound")).intValue(),
                        "Jenkins 绑定标记应随 list 输出");
                assertEquals(0, ((Number) user.get("disabled")).intValue());
                assertEquals(RoleStore.ADMIN, user.get("roleKey"));
            }
        }
        assertTrue(found, "list 应包含新建用户");

        // 启动初始化的 chouhp 应已在列（jenkinsBound=0、未禁用、super_admin）
        Map<String, Object> chouhp = userStore.findByAccount("chouhp");
        assertNotNull(chouhp, "启动初始化应已创建 chouhp");
        assertEquals(RoleStore.SUPER_ADMIN, chouhp.get("roleKey"));
        assertEquals(0, ((Number) chouhp.get("jenkinsBound")).intValue());
    }

    @Test
    void 内置角色初始化幂等与权限口径() {
        // 跑两遍：不炸、不重复（启动时已跑过一遍，此为第三/四遍）
        roleStore.initBuiltIns();
        roleStore.initBuiltIns();

        List<Map<String, Object>> roles = roleStore.listRoles();
        assertEquals(1, countRole(roles, RoleStore.SUPER_ADMIN), "super_admin 不应重复");
        assertEquals(1, countRole(roles, RoleStore.ADMIN), "admin 不应重复");
        assertEquals(1, countRole(roles, RoleStore.MEMBER), "member 不应重复");

        // 内置角色名与 built_in 标记
        Map<String, Object> superRole = findRole(roles, RoleStore.SUPER_ADMIN);
        assertEquals(1, ((Number) superRole.get("builtIn")).intValue());
        assertEquals("超级管理员", superRole.get("name"));
        // super_admin 权限集恒为全部 20 个（写死常量，不落库）
        assertEquals(PermissionRegistry.ALL_PAGE_KEYS.size(),
                ((List<?>) superRole.get("permissions")).size(),
                "super_admin 权限集应为全部权限点");
        assertTrue(superRole.get("permissions").toString().contains("users"));
        assertTrue(superRole.get("permissions").toString().contains("roles"));

        // admin = 全部页面点不含 users/roles；member = 业务面 12 个
        List<String> adminPerms = roleStore.listPermissionKeys(RoleStore.ADMIN);
        assertFalse(adminPerms.contains("users"), "admin 不应含 users");
        assertFalse(adminPerms.contains("roles"), "admin 不应含 roles");
        assertTrue(adminPerms.contains("config"));
        List<String> memberPerms = roleStore.listPermissionKeys(RoleStore.MEMBER);
        assertEquals(PermissionRegistry.defaultPermissionsOfMember().size(), memberPerms.size(),
                "member 默认权限集数量正确");
        assertFalse(memberPerms.contains("jenkins"), "member 不应含 jenkins");
        assertFalse(memberPerms.contains("audit"), "member 不应含 audit");
        assertTrue(memberPerms.contains("support"));
        assertTrue(memberPerms.contains("ticket-insights"));

        // 内置角色不可删除
        assertThrows(IllegalArgumentException.class, () -> roleStore.deleteRole(RoleStore.SUPER_ADMIN),
                "super_admin 删除应被拦截");
        assertThrows(IllegalArgumentException.class, () -> roleStore.deleteRole(RoleStore.ADMIN),
                "内置角色删除应被拦截");

        // super_admin 权限集不可修改（即使传同样清单也拒绝）
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions(RoleStore.SUPER_ADMIN,
                        new java.util.ArrayList<>(PermissionRegistry.ALL_PAGE_KEYS)),
                "super_admin 权限集修改应被拦截");
        assertTrue(e.getMessage().contains("超级管理员权限不可修改"), "异常文案应为「超级管理员权限不可修改」");

        // 自建角色：建/勾选/删全往返
        String roleKey = roleStore.createRole("测试自建角色");
        assertNotNull(roleKey, "createRole 返回生成的 role_key");
        assertTrue(roleKey.startsWith("role_"), "自建角色 key 应带 role_ 前缀");
        assertTrue(roleStore.listPermissionKeys(roleKey).isEmpty(), "自建角色默认无权限");

        roleStore.setRolePermissions(roleKey,
                java.util.Arrays.asList("support", "env", "audit"));
        List<String> perms = roleStore.listPermissionKeys(roleKey);
        assertEquals(3, perms.size());
        assertTrue(perms.contains("audit"));

        // 未知权限点 / 空白权限点 → IAE；角色不存在 → IAE
        assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions(roleKey, Collections.singletonList("不存在的权限点")),
                "未知权限点应被拦截");
        assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions("不存在的角色XYZ", Collections.emptyList()),
                "不存在角色设置权限应被拦截");

        // 清空权限（空列表）合法
        roleStore.setRolePermissions(roleKey, Collections.emptyList());
        assertTrue(roleStore.listPermissionKeys(roleKey).isEmpty());

        // 重名建角色 → IAE；删自建角色级联清权限
        assertThrows(IllegalArgumentException.class, () -> roleStore.createRole("测试自建角色"),
                "重名建角色应被拦截");
        roleStore.deleteRole(roleKey);
        assertFalse(roleStore.roleExists(roleKey), "删后角色不存在");
        assertTrue(roleStore.listPermissionKeys(roleKey).isEmpty(), "权限随角色级联删除");
        assertThrows(IllegalArgumentException.class, () -> roleStore.deleteRole(roleKey),
                "重复删除应被拦截");
    }

    @Test
    void setRolePermissions重复key去重且全量替换() {
        // T1 审查移交项：提交列表含重复 key 时去重只落一条，不再撞主键导致半态
        String roleKey = roleStore.createRole("去重测试角色");
        roleStore.setRolePermissions(roleKey,
                java.util.Arrays.asList("support", "support", "env", "support"));
        List<String> perms = roleStore.listPermissionKeys(roleKey);
        assertEquals(2, perms.size(), "重复 key 应去重只落一条");
        assertTrue(perms.contains("support"));
        assertTrue(perms.contains("env"));

        // 去重不影响全量替换语义：再次提交以最新列表为准
        roleStore.setRolePermissions(roleKey, Collections.singletonList("audit"));
        assertEquals(Collections.singletonList("audit"), roleStore.listPermissionKeys(roleKey));
        roleStore.deleteRole(roleKey);
    }

    @Test
    void setRolePermissions拒绝向非超管授予users或roles() {
        // 审查 I1：users/roles 仅 super_admin 可持有——否则持有 roles 权限的角色
        // 可先给自己加 users，再经用户管理把任意账号改派为 super_admin（两跳提权链）
        String roleKey = roleStore.createRole("提权防护角色");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions(roleKey,
                        java.util.Arrays.asList("support", "users")),
                "授予 users 应被拦截");
        assertTrue(e.getMessage().contains("users/roles 权限点仅超级管理员可用"),
                "异常文案应为「users/roles 权限点仅超级管理员可用」");
        assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions(roleKey,
                        Collections.singletonList("roles")),
                "授予 roles 应被拦截");
        // 内置 admin 角色同样受限
        assertThrows(IllegalArgumentException.class,
                () -> roleStore.setRolePermissions(RoleStore.ADMIN,
                        Collections.singletonList("users")),
                "admin 授予 users 应被拦截");
        // 被拒后权限集未被改动
        assertTrue(roleStore.listPermissionKeys(roleKey).isEmpty(), "被拒的保存不得改动权限集");
        assertFalse(roleStore.listPermissionKeys(RoleStore.ADMIN).contains("users"),
                "admin 权限集不得被改动");
        roleStore.deleteRole(roleKey);
    }

    @Test
    void setRolePermissions中途失败事务回滚不留半态() {
        // T1 审查移交项：DELETE+INSERT 包事务——中途 INSERT 失败整体回滚，
        // 原权限集原样保留（不会被 DELETE 清空）。用 SQLite 触发器模拟「逐条 INSERT 中途失败」：
        // 仅对本测试角色的 'env' 权限点触发 ABORT（role_key 全局唯一，不影响其他测试）。
        String roleKey = roleStore.createRole("事务回滚测试角色");
        roleStore.setRolePermissions(roleKey, Collections.singletonList("audit"));
        jdbc.execute("CREATE TRIGGER rm_rollback_guard BEFORE INSERT ON role_permission "
                + "WHEN new.role_key = '" + roleKey + "' AND new.permission_key = 'env' "
                + "BEGIN SELECT raise(abort, '测试触发器：模拟逐条 INSERT 中途失败'); END");
        try {
            // 提交 ["support","env","audit"]：全部为合法 key（校验通过进入事务），
            // INSERT 到 env 时触发 ABORT → DataAccessException → 事务回滚
            assertThrows(DataAccessException.class,
                    () -> roleStore.setRolePermissions(roleKey,
                            java.util.Arrays.asList("support", "env", "audit")),
                    "中途 INSERT 失败应抛异常");
        } finally {
            jdbc.execute("DROP TRIGGER rm_rollback_guard");
        }
        // 关键断言：DELETE 已随事务回滚，原权限集（audit）原样保留，未出现清空/半态
        assertEquals(Collections.singletonList("audit"), roleStore.listPermissionKeys(roleKey),
                "事务回滚后原权限集应原样保留");
        roleStore.deleteRole(roleKey);
    }

    @Test
    void deleteRole角色下有用户被拒() {
        String roleKey = roleStore.createRole("有用户角色");
        userStore.create("rm_store_user", passwordHasher.hash("pw123456"), "占用用户", roleKey, false);

        // 角色下仍有用户 → IAE 并提示先转移（Task 5 口径）
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> roleStore.deleteRole(roleKey), "角色下有用户时删除应被拦截");
        assertTrue(e.getMessage().contains("该角色下仍有 1 个用户"), "异常文案应含存量用户数提示");
        assertTrue(roleStore.roleExists(roleKey), "删除被拒后角色应仍存在");

        // 用户转移后可删
        userStore.updateRole("rm_store_user", RoleStore.MEMBER);
        roleStore.deleteRole(roleKey);
        assertFalse(roleStore.roleExists(roleKey), "转移用户后删除应成功");
    }

    @Test
    void 超管自动创建幂等与随机密码() {
        // Runner 手动再跑两遍：不炸、不重复建号、不改已有 chouhp
        initRunner.run(null);
        initRunner.run(null);

        Map<String, Object> chouhp = userStore.findByAccount(UserSystemInitRunner.INITIAL_ACCOUNT);
        assertNotNull(chouhp, "chouhp 应存在");
        assertEquals(RoleStore.SUPER_ADMIN, chouhp.get("roleKey"), "chouhp 应为 super_admin");
        assertEquals(0, ((Number) chouhp.get("jenkinsBound")).intValue(), "chouhp 非 Jenkins 绑定");
        assertEquals(0, ((Number) chouhp.get("disabled")).intValue(), "chouhp 未禁用");
        assertNotNull(chouhp.get("passwordHash"), "chouhp 应有本地密码哈希");

        // 跑两遍后账号数不变（仅启动时那一次建号）
        int countAfterRunner = userStore.countUsers();
        initRunner.run(null);
        assertEquals(countAfterRunner, userStore.countUsers(), "重复初始化不应新增账号");

        // 随机密码：16 位、每次不同、字符集内
        String p1 = UserSystemInitRunner.randomPassword(16);
        String p2 = UserSystemInitRunner.randomPassword(16);
        assertEquals(16, p1.length());
        assertEquals(16, p2.length());
        assertNotEquals(p1, p2, "随机密码每次应不同");
    }

    /** 角色列表中某 role_key 的出现次数 */
    private long countRole(List<Map<String, Object>> roles, String roleKey) {
        return roles.stream().filter(r -> roleKey.equals(r.get("roleKey"))).count();
    }

    /** 角色列表中定位某 role_key（不存在返回 null） */
    private Map<String, Object> findRole(List<Map<String, Object>> roles, String roleKey) {
        for (Map<String, Object> r : roles) {
            if (roleKey.equals(r.get("roleKey"))) {
                return r;
            }
        }
        return null;
    }
}
