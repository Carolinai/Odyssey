package org.odyssey.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.security.PasswordHasher;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户管理接口测试（用户体系 Task 4）：列表不含 password_hash、建号全链路
 * （建号 → 列表可见 → 新密码 local 登录成功）、重名/密码过短/账号格式 400、
 * 重置密码后旧密码失效、改派角色（含不存在角色 400）、禁用与解禁全链路、
 * super_admin 保护（禁用被拒/改角色被拒）、非 super_admin（member 会话）全部 403。
 * 复用 AuthedMockMvcConfig：默认登录态 tester 为 super_admin，直接可用；
 * member 会话用 sessionStore 直接签发令牌 Cookie（过滤器见已有令牌即放行原请求）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class UserAdminControllerTest {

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
    private PasswordHasher passwordHasher;

    @Autowired
    private SessionStore sessionStore;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 用管理端接口建号（走完整校验链路），account 唯一性由用例内前缀保证。
     * 请求须显式 UTF-8：name 含中文，MockMvc 默认按 ISO-8859-1 编码请求体会乱码落库。
     */
    private void createUserViaApi(String account, String password, String role) throws Exception {
        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"" + account + "\",\"name\":\"" + account + "姓名\","
                                + "\"password\":\"" + password + "\",\"role\":\"" + role + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));
    }

    /**
     * 从列表响应中取指定账号的条目（不存在即断言失败）：比 jsonPath 过滤表达式语义更确定。
     * 响应须按 UTF-8 显式读取（response 未带 charset 时 getContentAsString() 默认 ISO-8859-1，
     * roleName 等中文字段会乱码）。
     */
    private Map<String, Object> userInList(String account) throws Exception {
        MvcResult result = mvc.perform(get("/api/users").characterEncoding(StandardCharsets.UTF_8))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> body = MAPPER.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() { });
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) body.get("users");
        for (Map<String, Object> u : list) {
            if (account.equals(String.valueOf(u.get("account")))) {
                return u;
            }
        }
        throw new AssertionError("列表中不存在账号：" + account);
    }

    /** 直接建号并用 local 通道登录，返回登录响应（供密码校验类断言） */
    private MvcResult loginLocal(String account, String password) throws Exception {
        return mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + account + "\",\"credential\":\"" + password
                                + "\",\"mode\":\"local\"}"))
                .andReturn();
    }

    /** 造 member 会话令牌 Cookie（odyssey_user 有记录 → 拦截器按 member 角色判权） */
    private Cookie memberSession(String account) {
        userStore.create(account, passwordHasher.hash("pw123456"), account + "姓名",
                RoleStore.MEMBER, false);
        String token = sessionStore.create(account, account + "姓名", null, false);
        return new Cookie(AuthService.TOKEN_COOKIE, token);
    }

    // ========== 列表 ==========

    @Test
    void 用户列表_不含密码哈希_含角色名与标记() throws Exception {
        MvcResult result = mvc.perform(get("/api/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users").isArray())
                .andExpect(jsonPath("$.roles").isArray())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        // 安全口径：任何形式（驼峰/蛇形）的密码哈希字段都不得出现在响应中
        assertFalse(body.contains("passwordHash"), "响应不得泄露 passwordHash");
        assertFalse(body.contains("password_hash"), "响应不得泄露 password_hash");
        // tester（AuthedMockMvcConfig 建的 super_admin）应在列表中且角色名回显
        Map<String, Object> tester = userInList("tester");
        assertEquals(RoleStore.SUPER_ADMIN, tester.get("role"));
        assertEquals("超级管理员", tester.get("roleName"));
    }

    // ========== 建号 ==========

    @Test
    void 建号全链路_建号后列表可见且新密码可登录() throws Exception {
        createUserViaApi("um-created", "pw123456", RoleStore.MEMBER);

        // 列表可见：角色/姓名/绑定标记/禁用态
        Map<String, Object> created = userInList("um-created");
        assertEquals(RoleStore.MEMBER, created.get("role"));
        assertEquals("um-created姓名", created.get("name"));
        assertEquals(Boolean.FALSE, created.get("jenkinsBound"), "手工建号非 Jenkins 绑定");
        assertEquals(Boolean.FALSE, created.get("disabled"));

        // 建的号能用新密码走 local 通道登录（密码已按 BCrypt 落库）
        MvcResult login = loginLocal("um-created", "pw123456");
        assertEquals(200, login.getResponse().getStatus(), "建号密码应可 local 登录");

        // 库内核对：jenkins_bound=0、密码哈希非空
        Map<String, Object> user = userStore.findByAccount("um-created");
        assertEquals(0, ((Number) user.get("jenkinsBound")).intValue());
        assertTrue(user.get("passwordHash") != null, "本地账号应有密码哈希");
    }

    @Test
    void 建号_重名_返回400账号已存在() throws Exception {
        createUserViaApi("um-dup", "pw123456", RoleStore.MEMBER);

        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"um-dup\",\"name\":\"重复\",\"password\":\"pw123456\","
                                + "\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("账号已存在：um-dup"));
    }

    @Test
    void 建号_密码过短_返回400() throws Exception {
        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"um-shortpw\",\"name\":\"短密码\",\"password\":\"123\","
                                + "\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("密码长度不能少于 6 位"));
    }

    @Test
    void 建号_账号格式非法_返回400() throws Exception {
        // 过短（1 位）
        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"a\",\"name\":\"太短\",\"password\":\"pw123456\","
                                + "\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("账号格式不正确：须为 2-32 位字母、数字、下划线或中划线"));

        // 含中文/特殊字符
        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"非法账号!\",\"name\":\"非法\",\"password\":\"pw123456\","
                                + "\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 建号_角色不存在_返回400() throws Exception {
        mvc.perform(post("/api/users")
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"um-badrole\",\"name\":\"坏角色\",\"password\":\"pw123456\","
                                + "\"role\":\"no-such-role\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色不存在：no-such-role"));
    }

    // ========== 重置密码 ==========

    @Test
    void 重置密码后_旧密码失效_新密码可登录() throws Exception {
        userStore.create("um-reset", passwordHasher.hash("old-pw-66"), "重置用户",
                RoleStore.MEMBER, false);
        assertEquals(200, loginLocal("um-reset", "old-pw-66").getResponse().getStatus(), "前置：旧密码可登录");

        mvc.perform(put("/api/users/um-reset/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"new-pw-99\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));

        assertEquals(401, loginLocal("um-reset", "old-pw-66").getResponse().getStatus(), "旧密码应已失效");
        assertEquals(200, loginLocal("um-reset", "new-pw-99").getResponse().getStatus(), "新密码应可登录");
    }

    @Test
    void 重置密码_过短_返回400() throws Exception {
        mvc.perform(put("/api/users/tester/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"abc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("密码长度不能少于 6 位"));
    }

    // ========== 改派角色 ==========

    @Test
    void 改派角色_列表与库同步更新() throws Exception {
        createUserViaApi("um-role", "pw123456", RoleStore.MEMBER);

        mvc.perform(put("/api/users/um-role/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + RoleStore.ADMIN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));

        Map<String, Object> changed = userInList("um-role");
        assertEquals(RoleStore.ADMIN, changed.get("role"));
        assertEquals("管理员", changed.get("roleName"));
        assertEquals(RoleStore.ADMIN, userStore.findByAccount("um-role").get("roleKey"));
    }

    @Test
    void 改派角色_目标角色不存在_返回400() throws Exception {
        mvc.perform(put("/api/users/tester/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ghost-role\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("角色不存在：ghost-role"));
    }

    // ========== 禁用 / 启用 ==========

    @Test
    void 禁用后登录被拒_解禁后恢复() throws Exception {
        createUserViaApi("um-disable", "pw123456", RoleStore.MEMBER);
        assertEquals(200, loginLocal("um-disable", "pw123456").getResponse().getStatus(), "前置：未禁用可登录");

        mvc.perform(put("/api/users/um-disable/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true));

        // 列表徽标与登录拦截
        assertEquals(Boolean.TRUE, userInList("um-disable").get("disabled"));
        assertEquals(401, loginLocal("um-disable", "pw123456").getResponse().getStatus(), "禁用后登录应被拒");

        // 解禁：登录恢复
        mvc.perform(put("/api/users/um-disable/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":false}"))
                .andExpect(status().isOk());
        assertEquals(200, loginLocal("um-disable", "pw123456").getResponse().getStatus(), "解禁后应可登录");
    }

    @Test
    void 禁用_参数缺失或非法_返回400() throws Exception {
        mvc.perform(put("/api/users/tester/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/users/tester/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":\"yes\"}"))
                .andExpect(status().isBadRequest());
    }

    // ========== super_admin 保护（防自锁） ==========

    @Test
    void 禁用super_admin账号_被拒() throws Exception {
        // tester 为 AuthedMockMvcConfig 建的 super_admin
        mvc.perform(put("/api/users/tester/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("超级管理员账号不可禁用"));
        // 禁用态未被改动
        assertEquals(0, ((Number) userStore.findByAccount("tester").get("disabled")).intValue());
    }

    @Test
    void 修改super_admin账号角色_被拒() throws Exception {
        mvc.perform(put("/api/users/tester/role")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("超级管理员账号的角色不可修改"));
        assertEquals(RoleStore.SUPER_ADMIN, userStore.findByAccount("tester").get("roleKey"));
    }

    @Test
    void 禁用种子超管chouhp_按账号名保护被拒() throws Exception {
        // chouhp 由 UserSystemInitRunner 启动钩子建号（super_admin）。双保险口径：
        // 先经 store 把角色改成 member 模拟「角色数据异常」，禁用请求仍应按账号名保护被拒
        if (userStore.findByAccount("chouhp") == null) {
            userStore.create("chouhp", null, "种子超管", RoleStore.MEMBER, false);
        } else {
            userStore.updateRole("chouhp", RoleStore.MEMBER);
        }
        mvc.perform(put("/api/users/chouhp/disabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("超级管理员账号不可禁用"));
        // 禁用态未被改动
        assertEquals(0, ((Number) userStore.findByAccount("chouhp").get("disabled")).intValue());
    }

    // ========== 非 super_admin 全部 403（拦截器 users 权限点） ==========

    @Test
    void member会话_列表建号改密改角色禁用_全部403() throws Exception {
        Cookie member = memberSession("um-member-403");

        // 列表
        mvc.perform(get("/api/users").cookie(member))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权限访问"));
        // 建号
        mvc.perform(post("/api/users").cookie(member)
                        .characterEncoding(StandardCharsets.UTF_8)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"account\":\"um-hack\",\"name\":\"越权\",\"password\":\"pw123456\","
                                + "\"role\":\"" + RoleStore.ADMIN + "\"}"))
                .andExpect(status().isForbidden());
        // 重置密码
        mvc.perform(put("/api/users/tester/password").cookie(member)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"pw123456\"}"))
                .andExpect(status().isForbidden());
        // 改角色
        mvc.perform(put("/api/users/tester/role").cookie(member)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"" + RoleStore.MEMBER + "\"}"))
                .andExpect(status().isForbidden());
        // 禁用
        mvc.perform(put("/api/users/tester/disabled").cookie(member)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"disabled\":true}"))
                .andExpect(status().isForbidden());

        // 越权请求未产生任何副作用：tester 角色未变、um-hack 未被建出
        assertEquals(RoleStore.SUPER_ADMIN, userStore.findByAccount("tester").get("roleKey"));
        assertFalse(userStore.exists("um-hack"), "member 建号请求不得生效");
    }
}
