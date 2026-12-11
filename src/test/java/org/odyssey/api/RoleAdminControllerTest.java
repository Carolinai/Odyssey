package org.odyssey.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.security.PasswordHasher;
import org.odyssey.security.PermissionRegistry;
import org.odyssey.service.AuthService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.odyssey.store.SessionStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 角色管理接口测试（用户体系 Task 5）：GET 列表往返（权限点/userCount 字段齐全）、
 * POST 自建角色（重名/空名 400）、PUT 权限集保存往返（重复 key 去重、未知 key 400、
 * 不存在角色 400、清空权限合法）、super_admin 权限集修改被拒、DELETE（built_in 拒绝 /
 * 角色下有用户拒绝并提示转移 / 自建角色删除成功）、非 super_admin（member 会话）全部 403。
 * 复用 AuthedMockMvcConfig：默认登录态 tester 为 super_admin，直接可用；
 * member 会话用 sessionStore 直接签发令牌 Cookie（先例见 UserAdminControllerTest）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class RoleAdminControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private OdysseyUserStore userStore;

    @Autowired
    private RoleStore roleStore;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private SessionStore sessionStore;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 从 GET /api/roles 响应取指定 roleKey 的角色条目（不存在即断言失败） */
    private Map<String, Object> roleInList(String roleKey) throws Exception {
        MvcResult result = mvc.perform(get("/api/roles").characterEncoding(StandardCharsets.UTF_8))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> body = MAPPER.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() { });
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) body.get("roles");
        for (Map<String, Object> r : list) {
            if (roleKey.equals(String.valueOf(r.get("roleKey")))) {
                return r;
            }
        }
        throw new AssertionError("角色列表中不存在角色：" + roleKey);
    }

    /** 经管理接口自建角色并返回生成的 roleKey */
    private String createRoleViaApi(String name) throws Exception {
        MvcResult result = mvc.perform(post("/api/roles")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true))
                .andReturn();
        Map<String, Object> body = MAPPER.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() { });
        return String.valueOf(body.get("roleKey"));
    }

    /** 造 member 会话令牌 Cookie（odyssey_user 有记录 → 拦截器按 member 角色判权） */
    private Cookie memberSession(String account) {
        userStore.create(account, passwordHasher.hash("pw123456"), account + "姓名",
                RoleStore.MEMBER, false);
        String token = sessionStore.create(account, account + "姓名", null, false);
        return new Cookie(AuthService.TOKEN_COOKIE, token);
    }

    // ========== GET 列表 ==========

    @Test
    void 角色列表_含各自权限点与用户数() throws Exception {
        // super_admin：权限恒为全部 20 个（写死常量），userCount 至少含 tester
        Map<String, Object> superRole = roleInList(RoleStore.SUPER_ADMIN);
        assertEquals(1, ((Number) superRole.get("builtIn")).intValue(), "super_admin 应为内置角色");
        @SuppressWarnings("unchecked")
        List<String> superPerms = (List<String>) superRole.get("permissions");
        assertEquals(PermissionRegistry.ALL_PAGE_KEYS.size(), superPerms.size(),
                "super_admin 权限集应为全部权限点");
        assertTrue(superPerms.containsAll(PermissionRegistry.ALL_PAGE_KEYS), "super_admin 应含全部权限点 key");
        assertTrue(((Number) superRole.get("userCount")).intValue() >= 1,
                "super_admin 的 userCount 应至少含 tester");

        // member：内置角色，默认业务面权限集
        Map<String, Object> memberRole = roleInList(RoleStore.MEMBER);
        assertEquals(1, ((Number) memberRole.get("builtIn")).intValue());
        @SuppressWarnings("unchecked")
        List<String> memberPerms = (List<String>) memberRole.get("permissions");
        assertTrue(memberPerms.contains("support"));
        assertFalse(memberPerms.contains("users"), "member 不应含 users");
        assertFalse(memberPerms.contains("roles"), "member 不应含 roles");
        assertNotNull(memberRole.get("userCount"), "userCount 字段必须存在");
    }

    // ========== POST 自建角色 ==========

    @Test
    void 自建角色_列表可见_默认无权限() throws Exception {
        String roleKey = createRoleViaApi("控制器自建角色A");
        assertNotNull(roleKey);
        assertTrue(roleKey.startsWith("role_"), "自建角色 key 应带 role_ 前缀");

        Map<String, Object> role = roleInList(roleKey);
        assertEquals("控制器自建角色A", role.get("name"));
        assertEquals(0, ((Number) role.get("builtIn")).intValue(), "自建角色 built_in=0");
        assertTrue(((List<?>) role.get("permissions")).isEmpty(), "自建角色默认无权限");
        assertEquals(0, ((Number) role.get("userCount")).intValue());
    }

    @Test
    void 自建角色_重名_返回400() throws Exception {
        createRoleViaApi("控制器重名角色B");
        mvc.perform(post("/api/roles")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"控制器重名角色B\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色名称已存在：控制器重名角色B"));
    }

    @Test
    void 自建角色_名称为空_返回400() throws Exception {
        mvc.perform(post("/api/roles")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色名称不能为空"));
    }

    // ========== PUT 权限集 ==========

    @Test
    void 权限保存往返_重复key去重_全量替换() throws Exception {
        String roleKey = createRoleViaApi("权限往返角色C");

        // 重复 key 提交：去重只落一条（T1 审查移交项）
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"support\",\"support\",\"env\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));
        @SuppressWarnings("unchecked")
        List<String> perms = (List<String>) roleInList(roleKey).get("permissions");
        assertEquals(2, perms.size(), "重复 key 应去重只落一条");
        assertTrue(perms.contains("support"));
        assertTrue(perms.contains("env"));

        // 全量替换语义：以提交列表为准
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"audit\"]}"))
                .andExpect(status().isOk());
        assertEquals(java.util.Collections.singletonList("audit"),
                roleInList(roleKey).get("permissions"), "再次保存应以最新提交为准");

        // 清空权限（空列表）合法
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[]}"))
                .andExpect(status().isOk());
        assertTrue(((List<?>) roleInList(roleKey).get("permissions")).isEmpty(), "空列表应清空权限");
    }

    @Test
    void 权限保存_未知key_返回400() throws Exception {
        String roleKey = createRoleViaApi("未知key角色D");
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"support\",\"不存在的权限点\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("未知权限点：不存在的权限点"));
        // 被拒后权限集未被改动（仍为空）
        assertTrue(((List<?>) roleInList(roleKey).get("permissions")).isEmpty(),
                "被拒的保存不得改动权限集");
    }

    @Test
    void 权限保存_角色不存在_返回400() throws Exception {
        mvc.perform(put("/api/roles/no-such-role/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色不存在：no-such-role"));
    }

    @Test
    void 权限保存_super_admin_被拒() throws Exception {
        List<String> keys = new ArrayList<>(PermissionRegistry.ALL_PAGE_KEYS);
        StringBuilder json = new StringBuilder("{\"permissions\":[");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) json.append(',');
            json.append('"').append(keys.get(i)).append('"');
        }
        json.append("]}");
        mvc.perform(put("/api/roles/" + RoleStore.SUPER_ADMIN + "/permissions")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("超级管理员权限不可修改"));
        // 拒绝后 super_admin 权限集仍恒为全部
        @SuppressWarnings("unchecked")
        List<String> superPerms = (List<String>) roleInList(RoleStore.SUPER_ADMIN).get("permissions");
        assertEquals(PermissionRegistry.ALL_PAGE_KEYS.size(), superPerms.size());
    }

    @Test
    void 权限保存_授予users或roles_被拒() throws Exception {
        // 审查 I1：非 super_admin 角色授予 users/roles 一律拒绝（防提权链：
        // 自建角色加 users 后可经用户管理把任意账号改派为 super_admin）
        String roleKey = createRoleViaApi("提权防护角色F");
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"support\",\"users\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("users/roles 权限点仅超级管理员可用"));
        // 内置 admin 角色同样受限（users/roles 仅 super_admin 权限集口径）
        mvc.perform(put("/api/roles/" + RoleStore.ADMIN + "/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"roles\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("users/roles 权限点仅超级管理员可用"));

        // 被拒后权限集未被改动（自建角色仍为空）
        assertTrue(((List<?>) roleInList(roleKey).get("permissions")).isEmpty(),
                "被拒的保存不得改动权限集");
        // admin 权限集未被改动（仍不含 users/roles，其余默认集保留）
        @SuppressWarnings("unchecked")
        List<String> adminPerms = (List<String>) roleInList(RoleStore.ADMIN).get("permissions");
        assertFalse(adminPerms.contains("users"));
        assertFalse(adminPerms.contains("roles"));
        assertTrue(adminPerms.contains("config"));

        // 授予其他 key 正常（同角色再保存合法权限集）；权限集落库后读出无序，排序后比较
        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"support\",\"audit\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));
        @SuppressWarnings("unchecked")
        List<String> perms = (List<String>) roleInList(roleKey).get("permissions");
        List<String> expected = new java.util.ArrayList<>(java.util.Arrays.asList("support", "audit"));
        java.util.Collections.sort(perms);
        java.util.Collections.sort(expected);
        assertEquals(expected, perms);
    }

    @Test
    void 权限保存_缺permissions字段_返回400不清空() throws Exception {
        // 审查 M1：字段缺失/null 一律 400（显式传 [] = 清空权限仍允许，语义不同）
        String roleKey = createRoleViaApi("缺字段角色G");
        roleStore.setRolePermissions(roleKey, java.util.Collections.singletonList("support"));

        mvc.perform(put("/api/roles/" + roleKey + "/permissions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("缺少 permissions 字段"));
        // 误请求不清空权限
        assertTrue(roleStore.listPermissionKeys(roleKey).contains("support"),
                "缺字段的请求不得清空权限集");
    }

    // ========== DELETE 角色 ==========

    @Test
    void 删除角色_built_in拒绝() throws Exception {
        mvc.perform(delete("/api/roles/" + RoleStore.MEMBER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("内置角色不可删除：" + RoleStore.MEMBER));
        assertTrue(roleStore.roleExists(RoleStore.MEMBER), "内置角色删除被拒后仍应存在");
    }

    @Test
    void 删除角色_角色下有用户拒绝_转移后可删() throws Exception {
        String roleKey = createRoleViaApi("有用户角色E");
        userStore.create("rm_ctrl_user", passwordHasher.hash("pw123456"), "占用用户", roleKey, false);

        // 有用户 → 400 并提示先转移
        mvc.perform(delete("/api/roles/" + roleKey))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("该角色下仍有 1 个用户，请先转移"));
        assertTrue(roleStore.roleExists(roleKey), "删除被拒后角色应仍存在");
        assertEquals(roleKey, userStore.findByAccount("rm_ctrl_user").get("roleKey"),
                "删除被拒后用户角色不应被改动");

        // 转移用户后可删
        userStore.updateRole("rm_ctrl_user", RoleStore.MEMBER);
        mvc.perform(delete("/api/roles/" + roleKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));
        assertFalse(roleStore.roleExists(roleKey), "删除成功后角色应不存在");

        // 重复删除 → 400 角色不存在
        mvc.perform(delete("/api/roles/" + roleKey))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色不存在：" + roleKey));
    }

    // ========== 非 super_admin 全部 403（拦截器 roles 权限点） ==========

    @Test
    void member会话_列表建角色改权限删角色_全部403() throws Exception {
        Cookie member = memberSession("rm-member-403");

        // 列表
        mvc.perform(get("/api/roles").cookie(member))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权限访问"));
        // 自建角色
        mvc.perform(post("/api/roles").cookie(member)
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"越权角色\"}"))
                .andExpect(status().isForbidden());
        // 改权限
        mvc.perform(put("/api/roles/" + RoleStore.MEMBER + "/permissions").cookie(member)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":[\"support\"]}"))
                .andExpect(status().isForbidden());
        // 删角色
        mvc.perform(delete("/api/roles/" + RoleStore.MEMBER).cookie(member))
                .andExpect(status().isForbidden());

        // 越权请求未产生任何副作用：member 权限集未变、越权角色未被建出
        assertFalse(roleStore.listPermissionKeys(RoleStore.MEMBER).isEmpty(), "member 默认权限集不得被清空");
        roleStore.listRoles().forEach(r -> {
            if ("越权角色".equals(String.valueOf(r.get("name")))) {
                throw new AssertionError("member 建角色请求不得生效");
            }
        });
    }
}
