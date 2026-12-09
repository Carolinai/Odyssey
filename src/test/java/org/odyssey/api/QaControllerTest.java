package org.odyssey.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.odyssey.config.AuthedMockMvcConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 工单问答接口测试（spec-phase2 §4.3）：会话增删查、AI 未配置拦截、
 * 提问同步返回并把 user/assistant 消息与 refs 持久化（假 AI 网关）、删除会话。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class QaControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** 假 AI 网关（Anthropic /v1/messages 形态，返回固定文本） */
    static HttpServer fakeAi;
    static int aiPort;

    @BeforeAll
    static void startFakeAi() throws IOException {
        fakeAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeAi.createContext("/", (HttpExchange ex) -> {
            byte[] body = ("{\"content\":[{\"type\":\"text\",\"text\":\"假回答\"}],"
                    + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,"
                    + "\"output_tokens\":5}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        fakeAi.start();
        aiPort = fakeAi.getAddress().getPort();
    }

    private void configureAi() {
        // AI 配置已全局化：保存到全局配置（服务器专用 Key 形态）
        org.odyssey.model.GlobalConfig c = new org.odyssey.model.GlobalConfig();
        c.setAiBaseUrl("http://127.0.0.1:" + aiPort + "/");
        c.setAiApiKey("k");
        c.setAiModel("m");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        new org.odyssey.store.GlobalConfigStore(tempDir).save(c);
    }

    @Test
    @org.junit.jupiter.api.Order(1)
    void 创建会话并列出() throws Exception {
        MvcResult res = mvc.perform(post("/api/qa/sessions")
                        .contentType("application/json")
                        .content("{\"title\":\"测试会话\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isNumber())
                .andReturn();
        assertTrue(res.getResponse().getContentAsString().contains("\"id\":"));

        mvc.perform(get("/api/qa/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessions[0].title").value("测试会话"));
    }

    @Test
    @org.junit.jupiter.api.Order(2)
    void AI未配置时提问被拦截_不落消息() throws Exception {
        String body = mvc.perform(get("/api/qa/sessions")).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        long id = Long.parseLong(body.replaceAll(".*\"id\":(\\d+).*", "$1"));

        mvc.perform(post("/api/qa/sessions/" + id + "/ask")
                        .contentType("application/json")
                        .content("{\"question\":\"380933 什么问题？\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.need_ai_config").value(true));

        mvc.perform(get("/api/qa/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages").isEmpty());
    }

    @Test
    @org.junit.jupiter.api.Order(3)
    void 配置AI后提问_消息与refs持久化() throws Exception {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('tk-qa', 380933, '打印格式错位', '打印右移', 'done', '已解决',"
                        + " '中', 'c-uuid', '张三公司', 1, 1, 1)");
        configureAi();

        String body = mvc.perform(get("/api/qa/sessions")).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        long id = Long.parseLong(body.replaceAll(".*\"id\":(\\d+).*", "$1"));

        mvc.perform(post("/api/qa/sessions/" + id + "/ask")
                        .contentType("application/json")
                        .content("{\"question\":\"#380933 什么问题？\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message.role").value("assistant"))
                .andExpect(jsonPath("$.message.content_md").value("假回答"))
                .andExpect(jsonPath("$.message.ref_tickets[0].number").value(380933));

        // user + assistant 两条消息持久化，assistant refs 指向命中工单
        String messages = mvc.perform(get("/api/qa/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(messages.contains("打印格式错位") || messages.contains("#380933 什么问题？"),
                "用户消息应持久化");
        assertTrue(messages.contains("\"refs\":[\"tk-qa\"]"), "refs 应指向命中工单");
        assertTrue(messages.contains("\"number\":380933"), "ref_tickets 应带工单号供引用芯片展示");
    }

    @Test
    @org.junit.jupiter.api.Order(4)
    void 删除会话级联清消息() throws Exception {
        MvcResult res = mvc.perform(post("/api/qa/sessions")
                        .contentType("application/json")
                        .content("{\"title\":\"待删\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        long id = Long.parseLong(body.replaceAll(".*\"id\":(\\d+).*", "$1"));

        mvc.perform(delete("/api/qa/sessions/" + id))
                .andExpect(status().isOk());

        // 删除后访问返回 404（会话已不存在）
        mvc.perform(get("/api/qa/sessions/" + id + "/messages"))
                .andExpect(status().isNotFound());
        String sessions = mvc.perform(get("/api/qa/sessions"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(!sessions.contains("待删"), "删除后列表不再包含该会话");
    }
}
