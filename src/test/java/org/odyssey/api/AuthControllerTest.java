package org.odyssey.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.security.PasswordHasher;
import org.odyssey.service.AuthService;
import org.odyssey.service.JenkinsService;
import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.odyssey.store.SessionStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.servlet.http.Cookie;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 登录接口测试：未登录 401、登录成功签发令牌、凭据错误 401、
 * 连接失败 502、参数缺失 400、退出后令牌失效；
 * 用户体系 Task 2 追加登录双通道：local 密码校验（成功/密码错/禁用/无本地密码）、
 * jenkins 自动建号（默认 member 绑定）、重复登录不重建不改角色、存量禁用账号拒绝登录。
 * 注意：不引入 AuthedMockMvcConfig，避免默认登录态掩盖未登录分支。
 * JenkinsService 用 Mock 替身，不依赖真实 Jenkins。
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @MockBean
    private JenkinsService jenkinsService;

    @Autowired
    private OdysseyUserStore userStore;

    @Autowired
    private PasswordHasher passwordHasher;

    @Autowired
    private SessionStore sessionStore;

    private MvcResult performLogin(String username, String credential) throws Exception {
        return mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"credential\":\"" + credential + "\"}"))
                .andReturn();
    }

    /** 登录并返回签发的令牌 Cookie */
    private Cookie loginToken(String username, String credential) throws Exception {
        MvcResult login = performLogin(username, credential);
        return login.getResponse().getCookie(AuthService.TOKEN_COOKIE);
    }

    /** 直接建本地账号（密码哈希经 PasswordHasher），供 local 通道用例前置数据 */
    private void createLocalUser(String account, String rawPassword, String name) {
        userStore.create(account,
                rawPassword == null ? null : passwordHasher.hash(rawPassword),
                name, RoleStore.MEMBER, false);
    }

    @Test
    void 未登录访问受保护接口_返回401() throws Exception {
        mvc.perform(get("/api/config"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    void 登录成功_签发令牌并可访问受保护接口() throws Exception {
        when(jenkinsService.authenticate("tester", "good")).thenReturn("测试用户");

        Cookie token = loginToken("tester", "good");
        assertNotNull(token, "登录成功应签发令牌 Cookie");
        assertNotNull(token.getValue(), "令牌不应为空");

        // 用令牌访问原本 401 的接口，应放行（jenkins 登录自动建号默认 member，
        // 故选 member 权限集内的业务接口；/api/jenkins/views 现需 jenkins 权限点，member 会 403）
        mvc.perform(get("/api/tickets/insights").cookie(token))
                .andExpect(status().isOk());

        // me 接口返回账号与显示名
        mvc.perform(get("/api/auth/me").cookie(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user").value("tester"))
                .andExpect(jsonPath("$.name").value("测试用户"));
    }

    @Test
    void 凭据错误_返回401且不签发令牌() throws Exception {
        when(jenkinsService.authenticate("tester", "bad")).thenReturn(null);

        MvcResult result = performLogin("tester", "bad");
        assertNull(result.getResponse().getCookie(AuthService.TOKEN_COOKIE), "登录失败不应签发令牌");
    }

    @Test
    void Jenkins连接失败_返回502() throws Exception {
        when(jenkinsService.authenticate("tester", "conn"))
                .thenThrow(new IllegalStateException("Jenkins 连接失败：timeout"));

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"tester\",\"credential\":\"conn\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.message").value("Jenkins 连接失败：timeout"));
    }

    @Test
    void 账号或凭据缺失_返回400() throws Exception {
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"tester\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"tester\",\"credential\":\"  \"}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * me 接口身份来源动态三态（生产改造 ②）：jenkins（会话带凭据）/ local（本地账号）/
     * local+jenkinsBound（本地账号但 Jenkins 同源绑定）；未登录时均为 null。
     */
    @Test
    void me接口身份来源动态三态() throws Exception {
        // Jenkins 通道：identitySource=jenkins、jenkinsBound=true
        when(jenkinsService.authenticate("tester", "good")).thenReturn("测试用户");
        Cookie jk = loginToken("tester", "good");
        mvc.perform(get("/api/auth/me").cookie(jk))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identitySource").value("jenkins"))
                .andExpect(jsonPath("$.jenkinsBound").value(true));

        // 本地账号（未绑定 Jenkins）：identitySource=local、jenkinsBound=false
        createLocalUser("me-local", "pw123456", "本地用户");
        MvcResult r1 = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"me-local\",\"credential\":\"pw123456\",\"mode\":\"local\"}"))
                .andReturn();
        Cookie c1 = r1.getResponse().getCookie(AuthService.TOKEN_COOKIE);
        assertNotNull(c1);
        mvc.perform(get("/api/auth/me").cookie(c1))
                .andExpect(jsonPath("$.identitySource").value("local"))
                .andExpect(jsonPath("$.jenkinsBound").value(false));

        // 本地账号但 Jenkins 同源绑定（建号即 jenkins_bound=1）：identitySource=local、jenkinsBound=true
        userStore.create("me-bound", passwordHasher.hash("pw123456"), "绑定用户", RoleStore.MEMBER, true);
        MvcResult r2 = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"me-bound\",\"credential\":\"pw123456\",\"mode\":\"local\"}"))
                .andReturn();
        Cookie c2 = r2.getResponse().getCookie(AuthService.TOKEN_COOKIE);
        assertNotNull(c2);
        mvc.perform(get("/api/auth/me").cookie(c2))
                .andExpect(jsonPath("$.identitySource").value("local"))
                .andExpect(jsonPath("$.jenkinsBound").value(true));

        // 未登录：identitySource/jenkinsBound 均为 null（不误导前端渲染）
        mvc.perform(get("/api/auth/me"))
                .andExpect(jsonPath("$.identitySource").doesNotExist())
                .andExpect(jsonPath("$.jenkinsBound").doesNotExist());
    }

    @Test
    void 退出登录_令牌失效() throws Exception {
        when(jenkinsService.authenticate("tester", "good")).thenReturn("测试用户");

        Cookie token = loginToken("tester", "good");
        assertNotNull(token);

        // 注销：响应中带清除 Cookie 的指令
        mvc.perform(post("/api/auth/logout").cookie(token))
                .andExpect(status().isOk())
                .andExpect(cookie().maxAge(AuthService.TOKEN_COOKIE, 0));

        // 旧令牌已从服务端会话存储删除：受保护接口回到 401，me 返回空
        mvc.perform(get("/api/config").cookie(token))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").cookie(token))
                .andExpect(jsonPath("$.user").doesNotExist())
                .andExpect(jsonPath("$.name").doesNotExist());
    }

    // ========== 用户体系 Task 2：登录双通道 ==========

    @Test
    void 本地登录成功_签发令牌_会话无凭据_响应含角色与绑定标记() throws Exception {
        createLocalUser("localok", "pw123456", "本地用户");

        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"localok\",\"credential\":\"pw123456\",\"mode\":\"local\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user").value("localok"))
                .andExpect(jsonPath("$.name").value("本地用户"))
                .andExpect(jsonPath("$.role").value("member"))
                .andExpect(jsonPath("$.jenkinsBound").value(false))
                .andReturn();
        Cookie token = result.getResponse().getCookie(AuthService.TOKEN_COOKIE);
        assertNotNull(token, "本地登录成功应签发令牌 Cookie");

        // 会话 credential 为 null：本地通道无 Jenkins 凭据（SessionStore JSON 序列化/读取兼容）
        SessionStore.SessionInfo info = sessionStore.get(token.getValue());
        assertNotNull(info, "会话应已持久化");
        assertNull(info.getCredential(), "本地通道会话 credential 应为 null");
        assertEquals(false, info.isJenkinsBound(), "本地新账号 jenkinsBound 应为 false");

        // 登录态有效：me 能识别账号
        mvc.perform(get("/api/auth/me").cookie(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user").value("localok"));
    }

    @Test
    void 本地登录_账号不存在或密码错_返回401() throws Exception {
        createLocalUser("localbad", "right-pw", "用户");

        // 密码错
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"localbad\",\"credential\":\"wrong-pw\",\"mode\":\"local\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号或密码错误"));

        // 账号不存在：同样口径（不暴露账号是否存在）
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"no-such-user\",\"credential\":\"whatever\",\"mode\":\"local\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号或密码错误"));
    }

    @Test
    void 本地登录_禁用账号_返回401() throws Exception {
        createLocalUser("localdis", "pw123456", "被禁用户");
        userStore.setDisabled("localdis", true);

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"localdis\",\"credential\":\"pw123456\",\"mode\":\"local\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号已禁用"));
    }

    @Test
    void 本地登录_无本地密码的Jenkins同源账号_返回401() throws Exception {
        // password_hash=NULL 表示不可本地登录（Jenkins 自动建号的同源账号）
        userStore.create("nohash", null, "同名账号", RoleStore.MEMBER, true);

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nohash\",\"credential\":\"anything\",\"mode\":\"local\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号或密码错误"));
    }

    @Test
    void Jenkins登录_自动建号_默认member并绑定() throws Exception {
        when(jenkinsService.authenticate("jenauto", "tok")).thenReturn("Jenkins自动建号用户");

        // 不带 mode 字段：兼容现有前端（缺省=jenkins）
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jenauto\",\"credential\":\"tok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jenkinsBound").value(true))
                .andExpect(jsonPath("$.role").value("member"))
                .andReturn();
        Cookie token = result.getResponse().getCookie(AuthService.TOKEN_COOKIE);
        assertNotNull(token);

        // 本地账号已自动创建：role=member、jenkins_bound=1、password_hash=NULL（不可本地登录）
        Map<String, Object> user = userStore.findByAccount("jenauto");
        assertNotNull(user, "Jenkins 登录成功应自动建号");
        assertEquals(RoleStore.MEMBER, user.get("roleKey"));
        assertEquals(1, ((Number) user.get("jenkinsBound")).intValue());
        assertNull(user.get("passwordHash"), "自动建号不应有本地密码");
        assertEquals("Jenkins自动建号用户", user.get("name"));
    }

    @Test
    void Jenkins重复登录_不重建_不改角色_只同步名字与绑定() throws Exception {
        when(jenkinsService.authenticate("jenagain", "tok")).thenReturn("初次名字");

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jenagain\",\"credential\":\"tok\"}"))
                .andExpect(status().isOk());

        // 登录间隙管理员把角色改成 admin：再次登录不得改回 member
        userStore.updateRole("jenagain", RoleStore.ADMIN);

        when(jenkinsService.authenticate("jenagain", "tok")).thenReturn("更新后名字");
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jenagain\",\"credential\":\"tok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("admin"));

        Map<String, Object> user = userStore.findByAccount("jenagain");
        assertEquals(RoleStore.ADMIN, user.get("roleKey"), "重复登录不应改角色");
        assertNull(user.get("passwordHash"), "重复登录不应碰密码哈希");
        assertEquals("更新后名字", user.get("name"), "显示名应随 Jenkins displayName 同步");
        assertEquals(1, ((Number) user.get("jenkinsBound")).intValue());
    }

    @Test
    void Jenkins登录_存量禁用账号_返回401且不解禁() throws Exception {
        // 存量本地账号已禁用：jenkins 认证即使成功也拒绝登录
        userStore.create("jendis", null, "禁用账号", RoleStore.MEMBER, false);
        userStore.setDisabled("jendis", true);
        when(jenkinsService.authenticate("jendis", "tok")).thenReturn("禁用账号显示名");

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"jendis\",\"credential\":\"tok\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号已禁用"));

        // 禁用态未被登录动作解除，绑定标记也未翻转
        Map<String, Object> user = userStore.findByAccount("jendis");
        assertEquals(1, ((Number) user.get("disabled")).intValue(), "登录被拒不应解除禁用");
        assertEquals(0, ((Number) user.get("jenkinsBound")).intValue(), "登录被拒不应改绑定标记");
    }
}
