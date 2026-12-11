package org.odyssey.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 权限拦截器测试（用户体系 Task 3）：member 访问系统面（config/audit）403、
 * 访问业务面（经验库列表）200；super_admin 全通；未登录 401；登录态下禁用 401；
 * 本人权限查询 /api/users/me/permissions 登录即可（/api/users 前缀权限点的例外）；
 * 存量会话（odyssey_user 无记录的老 token）按 member 兜底。
 * 另有 PermissionRegistry 映射表单测：最长前缀优先、前缀边界、users/roles 映射。
 * 测试账号直接建号+local 登录签发令牌；不引入 AuthedMockMvcConfig（会掩盖未登录分支）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class PermissionInterceptorTest {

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

    /** 直接建号并用 local 通道登录，返回令牌 Cookie（角色由入参指定） */
    private Cookie loginAs(String account, String roleKey) throws Exception {
        userStore.create(account, passwordHasher.hash("pw123456"), account + "姓名", roleKey, false);
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + account + "\",\"credential\":\"pw123456\",\"mode\":\"local\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie token = result.getResponse().getCookie(AuthService.TOKEN_COOKIE);
        assertTrue(token != null && token.getValue() != null, "登录成功应签发令牌 Cookie");
        return token;
    }

    // ========== 拦截器行为（member / super_admin / 未登录 / 禁用） ==========

    @Test
    void member_访问系统配置_403无权限() throws Exception {
        Cookie member = loginAs("perm-member-cfg", RoleStore.MEMBER);

        mvc.perform(get("/api/config").cookie(member))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权限访问"));
    }

    @Test
    void member_访问经验库列表_200() throws Exception {
        Cookie member = loginAs("perm-member-ins", RoleStore.MEMBER);

        // ticket-insights 在 member 默认权限集内（业务面）
        mvc.perform(get("/api/tickets/insights").cookie(member))
                .andExpect(status().isOk());
    }

    @Test
    void member_访问审计日志_403无权限() throws Exception {
        Cookie member = loginAs("perm-member-audit", RoleStore.MEMBER);

        // audit 不在 member 默认权限集内；/api/users、/api/roles 同理（映射见 Registry 单测）
        mvc.perform(get("/api/audit").cookie(member))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权限访问"));
    }

    @Test
    void super_admin_系统面与审计_全通() throws Exception {
        Cookie admin = loginAs("perm-super", RoleStore.SUPER_ADMIN);

        mvc.perform(get("/api/config").cookie(admin))
                .andExpect(status().isOk());
        mvc.perform(get("/api/audit").cookie(admin))
                .andExpect(status().isOk());
        mvc.perform(get("/api/tickets/insights").cookie(admin))
                .andExpect(status().isOk());
    }

    @Test
    void 未登录_访问受权限管控接口_返回401() throws Exception {
        mvc.perform(get("/api/config"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未登录或会话已过期"));
    }

    @Test
    void 登录态下账号被禁用_返回401账号已禁用() throws Exception {
        Cookie member = loginAs("perm-member-dis", RoleStore.MEMBER);
        // 登录后管理员禁用（不登出，验证禁用即时生效）
        userStore.setDisabled("perm-member-dis", true);

        mvc.perform(get("/api/tickets/insights").cookie(member))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("账号已禁用"));
    }

    // ========== 本人权限查询端点（/api/users/me/permissions，登录即可） ==========

    @Test
    void 本人权限查询_member登录即可_返回业务面权限集与角色() throws Exception {
        Cookie member = loginAs("perm-member-me", RoleStore.MEMBER);

        // /api/users 前缀本需 users 权限点（仅 super_admin），me/permissions 白名单例外
        mvc.perform(get("/api/users/me/permissions").cookie(member))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value(RoleStore.MEMBER))
                .andExpect(jsonPath("$.hasJenkins").value(false))
                .andExpect(jsonPath("$.name").value("perm-member-me姓名"))
                // member 默认集含业务面，不含系统面
                .andExpect(jsonPath("$.permissions", hasItem("support")))
                .andExpect(jsonPath("$.permissions", hasItem("ticket-insights")))
                .andExpect(jsonPath("$.permissions", not(hasItem("config"))))
                .andExpect(jsonPath("$.permissions", not(hasItem("users"))));
    }

    @Test
    void 本人权限查询_jenkins通道会话_hasJenkins为真() throws Exception {
        when(jenkinsService.authenticate("perm-jenkins", "tok")).thenReturn("Jenkins权限用户");
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"perm-jenkins\",\"credential\":\"tok\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie token = result.getResponse().getCookie(AuthService.TOKEN_COOKIE);

        // jenkins 通道自动建号 member：权限集是业务面，但 hasJenkins=true（会话存有凭据）
        mvc.perform(get("/api/users/me/permissions").cookie(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value(RoleStore.MEMBER))
                .andExpect(jsonPath("$.hasJenkins").value(true));
    }

    @Test
    void 本人权限查询_未登录_401() throws Exception {
        // 白名单只免权限点，不免登录
        mvc.perform(get("/api/users/me/permissions"))
                .andExpect(status().isUnauthorized());
    }

    // ========== 权限绕过防护（审查 C1：编码/穿越不得放行） ==========

    @Test
    void 绕过_百分号编码config_member_不得放行() throws Exception {
        Cookie member = loginAs("perm-member-bypass1", RoleStore.MEMBER);

        // /api/%63onfig 解码后即 /api/config：拦截器用解码路径匹配（member → 403）。
        // 桩环境差异说明：MockMvc 不经 Tomcat 的 URL 解码/规范化，PathPatternParser
        // 对编码段不解码 → 先 404（同样未放行）。裁定口径：断言非 2xx/3xx 即拦截成功，
        // 真机 curl --path-as-is 复核列入 T7 冒烟清单。
        mvc.perform(get("/api/%63onfig").cookie(member))
                .andExpect(result -> {
                    int code = result.getResponse().getStatus();
                    assertTrue(code >= 400, "编码路径不得放行（非 4xx/5xx 即绕过），实际 " + code);
                });
    }

    @Test
    void 绕过_路径穿越拼接白名单_400拒绝() throws Exception {
        Cookie member = loginAs("perm-member-bypass2", RoleStore.MEMBER);

        // /api/users/me/permissions/../config 不得命中白名单前缀放行：含 ".." 直接 400
        mvc.perform(get("/api/users/me/permissions/../config").cookie(member))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("非法请求路径"));
    }

    @Test
    void 绕过_分号矩阵参数_400拒绝() throws Exception {
        Cookie member = loginAs("perm-member-bypass3", RoleStore.MEMBER);

        // ";"（矩阵参数剥离会造成匹配与分发不一致）：直接 400
        mvc.perform(get("/api/config;jsessionid=x").cookie(member))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("非法请求路径"));
    }

    // ========== 存量会话兜底（odyssey_user 无记录的老 token） ==========

    @Test
    void 存量会话_本地无用户记录_按member兜底_业务面放行系统面403() throws Exception {
        // 用户体系上线前的 Jenkins 老 token：会话存在但 odyssey_user 无记录（迁移口径：token 保持有效）
        String legacyToken = sessionStore.create("legacy-user", "存量用户", "legacy-cred");
        Cookie legacy = new Cookie(AuthService.TOKEN_COOKIE, legacyToken);

        mvc.perform(get("/api/tickets/insights").cookie(legacy))
                .andExpect(status().isOk());
        mvc.perform(get("/api/config").cookie(legacy))
                .andExpect(status().isForbidden());
    }

    // ========== PermissionRegistry 映射表与白名单（纯静态单测） ==========

    @Test
    void 映射表_最长前缀优先() {
        assertEquals("knowledge", PermissionRegistry.permissionFor("/api/support/knowledge"));
        assertEquals("knowledge", PermissionRegistry.permissionFor("/api/support/knowledge/1"));
        assertEquals("support-dashboard", PermissionRegistry.permissionFor("/api/support/stats"));
        assertEquals("support-dashboard", PermissionRegistry.permissionFor("/api/support/stats/overview"));
        assertEquals("support", PermissionRegistry.permissionFor("/api/support"));
        assertEquals("support", PermissionRegistry.permissionFor("/api/support/sessions"));
        assertEquals("support", PermissionRegistry.permissionFor("/api/support/asks/1/answer"));
    }

    @Test
    void 映射表_各控制器前缀_权限点全对齐() {
        assertEquals("env", PermissionRegistry.permissionFor("/api/environments"));
        assertEquals("group-management", PermissionRegistry.permissionFor("/api/project-groups"));
        assertEquals("ticket-insights", PermissionRegistry.permissionFor("/api/tickets/insights"));
        assertEquals("ticket-prepair", PermissionRegistry.permissionFor("/api/tickets/prepair"));
        assertEquals("ticket-reports", PermissionRegistry.permissionFor("/api/tickets/report"));
        assertEquals("ticket-dashboard", PermissionRegistry.permissionFor("/api/tickets/stats"));
        assertEquals("ticket-sync", PermissionRegistry.permissionFor("/api/tickets/sync"));
        assertEquals("ticket-qa", PermissionRegistry.permissionFor("/api/qa"));
        assertEquals("jenkins", PermissionRegistry.permissionFor("/api/jenkins/views"));
        assertEquals("rsa", PermissionRegistry.permissionFor("/api/decrypt"));
        assertEquals("feedback", PermissionRegistry.permissionFor("/api/feedbacks"));
        assertEquals("audit", PermissionRegistry.permissionFor("/api/audit"));
        assertEquals("config", PermissionRegistry.permissionFor("/api/config"));
        assertEquals("menus", PermissionRegistry.permissionFor("/api/menus"));
        assertEquals("users", PermissionRegistry.permissionFor("/api/users"));
        assertEquals("roles", PermissionRegistry.permissionFor("/api/roles"));
        assertEquals("build-info", PermissionRegistry.permissionFor("/api/build-info"));
    }

    @Test
    void 映射表_前缀边界_避免误配() {
        // 前缀须完整命中：/api/usersX、/api/configx 等不能因 startsWith 误配
        assertNull(PermissionRegistry.permissionFor("/api/users-manage"));
        assertNull(PermissionRegistry.permissionFor("/api/qa-extra"));
        assertNull(PermissionRegistry.permissionFor("/api/supportx"));
        // 未登记的端点：登录即可
        assertNull(PermissionRegistry.permissionFor("/api/tasks"));
        assertNull(PermissionRegistry.permissionFor("/api/images"));
        assertNull(PermissionRegistry.permissionFor("/api/user-config"));
        assertNull(PermissionRegistry.permissionFor("/api/auth/login"));
    }

    @Test
    void 白名单_本人权限查询() {
        assertTrue(PermissionRegistry.isLoginOnly("/api/users/me/permissions"));
        assertTrue(PermissionRegistry.isLoginOnly("/api/users/me/permissions/sub"));
        // 白名单外的 users 前缀不走白名单（须权限点）
        assertFalse(PermissionRegistry.isLoginOnly("/api/users"));
        assertFalse(PermissionRegistry.isLoginOnly("/api/config"));
    }
}
