package org.odyssey.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.service.AuthService;
import org.odyssey.store.UserNameStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 智能支持统计接口测试（spec-smart-support-m3 Task 4，照 SupportControllerTest 基建）：
 * overview/transform/distribution/consumption/options 五端点 200 且返回键齐全；
 * transform 端到端口径（空会话与 qa 会话不进分母）；分布/消耗展示名经 UserNameStore
 * 映射（缺失回显账号）；options 三个 distinct 列表；from/to 非毫秒数字 400；
 * 未登录 401（AuthInterceptor 统一拦截）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class SupportStatsControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UserNameStore userNameStore;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void 清表() {
        // 本类独享临时库，各用例预置独立数据，先清空避免行数互相干扰
        jdbc.update("DELETE FROM support_ask_product");
        jdbc.update("DELETE FROM support_ask");
        jdbc.update("DELETE FROM chat_message");
        jdbc.update("DELETE FROM chat_session");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 直插一个会话（kind/status/owner/created_by/ticket_number 可精确控制），返回 id */
    private long 插入会话(String kind, String status, String owner, String createdBy,
                         String ticketNumber) {
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at,"
                        + " kind, status, ticket_number, owner)"
                        + " VALUES ('统计会话', ?, ?, ?, ?, ?, ?, ?)",
                createdBy, 1L, 1L, kind, status, ticketNumber, owner);
        return jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);
    }

    /** 给会话直插一条 user 消息（转化口径「非空会话」按 chat_message 存在判定） */
    private void 插入消息(long sessionId) {
        jdbc.update("INSERT INTO chat_message(session_id, role, content_md, created_at)"
                + " VALUES (?, 'user', '测试消息', 1)", sessionId);
    }

    /** 直插一行提问（customer/product 走 Task 2 采集同款列与子表） */
    private void 插入提问(String user, String customer, String product) {
        jdbc.update("INSERT INTO support_ask(user, question, ok, customer, model,"
                        + " ai_rounds, input_tokens, output_tokens, created_at)"
                        + " VALUES (?, '统计提问', 1, ?, 'glm-5.3-flash', 1, 10, 20, 1)",
                user, customer);
        if (product != null) {
            jdbc.update("INSERT INTO support_ask_product(ask_id, product)"
                    + " SELECT MAX(id), ? FROM support_ask", product);
        }
    }

    /** 构造「未登录」请求 Cookie：令牌非法（AuthedMockMvcConfig 对已有令牌 Cookie 的请求不注入默认登录态） */
    private Cookie 未登录Cookie() {
        return new Cookie(AuthService.TOKEN_COOKIE, "expired-token");
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /** overview 端点：200 且返回键齐全（空库时计数为 0、trend 为空数组） */
    @Test
    void overview端点200且键齐全() throws Exception {
        mvc.perform(get("/api/support/stats/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAsks").value(0))
                .andExpect(jsonPath("$.okAsks").value(0))
                .andExpect(jsonPath("$.resolvedCnt").value(0))
                .andExpect(jsonPath("$.unresolvedCnt").value(0))
                .andExpect(jsonPath("$.aiRounds").value(0))
                .andExpect(jsonPath("$.aiFailed").value(0))
                .andExpect(jsonPath("$.askUsers").value(0))
                .andExpect(jsonPath("$.activeUsers").value(0))
                .andExpect(jsonPath("$.trend").isArray());
    }

    /** transform 端点：端到端口径（空会话与 qa 会话不进分母）+ 返回键齐全 */
    @Test
    void transform端点口径与键齐全() throws Exception {
        // A：有消息 + forwarded → 转研发；B：有消息 + 工单 → 转工单；C：无消息；D：qa 有消息
        long a = 插入会话("support", "forwarded", "u2", "u1", null);
        插入消息(a);
        long b = 插入会话("support", "open", "u1", "u1", "384198");
        插入消息(b);
        插入会话("support", "open", "u1", "u1", null);
        long d = 插入会话("qa", "open", "u1", "u1", null);
        插入消息(d);

        mvc.perform(get("/api/support/stats/transform"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalSessions").value(2))
                .andExpect(jsonPath("$.escalatedSessions").value(1))
                .andExpect(jsonPath("$.ticketSessions").value(1))
                .andExpect(jsonPath("$.escalateRate").value(0.5))
                .andExpect(jsonPath("$.ticketRate").value(0.5))
                .andExpect(jsonPath("$.statusDist").isArray())
                .andExpect(jsonPath("$.statusDist.length()").value(2));
    }

    /** distribution 端点：200 且 byUser/byCustomer/byProduct 键齐全；byUser 附展示名（映射缺失回显账号） */
    @Test
    void distribution端点键齐全与展示名映射() throws Exception {
        // tester 已有映射（AuthedMockMvcConfig 会话只是登录态，姓名映射单独 upsert）
        userNameStore.upsert("tester", "测试用户");
        插入提问("tester", "金斯瑞", "env");
        // 无映射账号 → 回显账号
        插入提问("ghost-user", "金斯瑞", null);

        MvcResult result = mvc.perform(get("/api/support/stats/distribution"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.byUser").isArray())
                .andExpect(jsonPath("$.byUser.length()").value(2))
                .andExpect(jsonPath("$.byCustomer").isArray())
                .andExpect(jsonPath("$.byProduct").isArray())
                .andExpect(jsonPath("$.byProduct.length()").value(1))
                .andReturn();
        JsonNode byUser = mapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("byUser");
        // 按账号找行断言（排序不依赖名称序）
        JsonNode testerRow = null;
        JsonNode ghostRow = null;
        for (JsonNode row : byUser) {
            if ("tester".equals(row.path("user").asText())) {
                testerRow = row;
            } else if ("ghost-user".equals(row.path("user").asText())) {
                ghostRow = row;
            }
        }
        assertNotNull(testerRow, "byUser 应含 tester 行");
        assertEquals("测试用户", testerRow.path("name").asText(), "有映射应附中文展示名");
        assertEquals(1, testerRow.path("n").asInt());
        assertNotNull(ghostRow, "byUser 应含 ghost-user 行");
        assertEquals("ghost-user", ghostRow.path("name").asText(), "映射缺失应回显账号");
    }

    /** consumption 端点：200 且 byUserToken/byModel 键齐全；按人聚合 SUM(input/output/rounds) */
    @Test
    void consumption端点键齐全与按人聚合() throws Exception {
        userNameStore.upsert("tester", "测试用户");
        插入提问("tester", "金斯瑞", null);
        插入提问("tester", "金斯瑞", null);

        mvc.perform(get("/api/support/stats/consumption"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.byUserToken").isArray())
                .andExpect(jsonPath("$.byUserToken.length()").value(1))
                .andExpect(jsonPath("$.byUserToken[0].user").value("tester"))
                .andExpect(jsonPath("$.byUserToken[0].name").value("测试用户"))
                .andExpect(jsonPath("$.byUserToken[0].inputTokens").value(20))
                .andExpect(jsonPath("$.byUserToken[0].outputTokens").value(40))
                .andExpect(jsonPath("$.byUserToken[0].aiRounds").value(2))
                .andExpect(jsonPath("$.byModel").isArray())
                .andExpect(jsonPath("$.byModel.length()").value(1))
                .andExpect(jsonPath("$.byModel[0].model").value("glm-5.3-flash"));
    }

    /** options 端点：200 且 users/customers/products 三个 distinct 列表（下拉数据源，账号而非展示名） */
    @Test
    void options端点三个distinct列表() throws Exception {
        插入提问("tester", "金斯瑞", "env");

        mvc.perform(get("/api/support/stats/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users").isArray())
                .andExpect(jsonPath("$.users.length()").value(1))
                .andExpect(jsonPath("$.users[0]").value("tester"))
                .andExpect(jsonPath("$.customers").isArray())
                .andExpect(jsonPath("$.customers[0]").value("金斯瑞"))
                .andExpect(jsonPath("$.products").isArray())
                .andExpect(jsonPath("$.products[0]").value("env"));
    }

    /** 筛选参数传递：user/customer/product/from/to 端到端生效（options 不受筛选影响） */
    @Test
    void 筛选参数端到端生效() throws Exception {
        插入提问("tester", "金斯瑞", "env");
        插入提问("other-user", "其他客户", null);

        // user 筛选只命中 tester 的提问
        mvc.perform(get("/api/support/stats/overview").param("user", "tester"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAsks").value(1));
        // customer 筛选
        mvc.perform(get("/api/support/stats/overview").param("customer", "金斯瑞"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalAsks").value(1));
        // from/to 毫秒时间戳可空可传
        mvc.perform(get("/api/support/stats/consumption")
                        .param("from", "0").param("to", "9999999999999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.byUserToken.length()").value(2));
        // from 非毫秒数字 → 400
        mvc.perform(get("/api/support/stats/overview").param("from", "abc"))
                .andExpect(status().isBadRequest());
    }

    /** 未登录访问统计接口 → 401（AuthInterceptor 对 /api/** 统一拦截，五端点 + topics 两端点全覆盖） */
    @Test
    void 未登录访问统计接口401() throws Exception {
        String[] endpoints = {"/overview", "/transform", "/distribution", "/consumption", "/options"};
        for (String endpoint : endpoints) {
            mvc.perform(get("/api/support/stats" + endpoint).cookie(未登录Cookie()))
                    .andExpect(status().isUnauthorized());
        }
        // topics 两端点同样受统一拦截：重聚类（POST，写操作）与最新结果（GET）
        mvc.perform(post("/api/support/stats/topics/recluster").cookie(未登录Cookie()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/support/stats/topics/latest").cookie(未登录Cookie()))
                .andExpect(status().isUnauthorized());
    }
}
