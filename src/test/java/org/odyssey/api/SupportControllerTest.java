package org.odyssey.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.model.Environment;
import org.odyssey.model.GlobalConfig;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.AuthService;
import org.odyssey.service.SseHub;
import org.odyssey.service.SupportAgentService;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.ProjectGroupStore;
import org.odyssey.store.SessionStore;
import org.odyssey.store.SupportAskStore;
import org.odyssey.store.SupportPlaybookStore;
import org.odyssey.store.UserNameStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 智能支持接口测试（spec-smart-support-m1 Task 12 / 优化轮 Task 1）：
 * 会话 kind 隔离、提问落库与 agent 交接、AI 未配置拦截、mark 三档校验与越权 404、
 * 他人会话/提问防泄露、SSE 事件流回放；优化轮单归属人模型——转派（个人/项目组）、
 * 原提问人只读（写 400 文案「当前由 xx 处理中」）、第三人 404 防泄露、连续转派、
 * resolved 终态与全员可读、红点计数、会话改名。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class SupportControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private SessionStore sessionStore;

    @Autowired
    private SupportAskStore askStore;

    @Autowired
    private ChatStore chatStore;

    @Autowired
    private EnvironmentStore environmentStore;

    @Autowired
    private SupportPlaybookStore playbookStore;

    @Autowired
    private ProjectGroupStore projectGroupStore;

    @Autowired
    private GlobalConfigStore globalConfigStore;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Autowired
    private UserNameStore userNameStore;

    @Autowired
    private SseHub sseHub;

    @MockBean
    private SupportAgentService agentService;

    @MockBean
    private AiGatewayClient ai;

    private final ObjectMapper mapper = new ObjectMapper();

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /**
     * 确保绑定用测试客户存在（优化轮 Task 6）：新建支持会话必绑客户且校验
     * environmentStore.exists，测试里确保「测试客户」环境文件存在。
     */
    private void ensureTestCustomer() throws Exception {
        if (!environmentStore.exists("测试客户")) {
            Environment env = new Environment();
            env.setName("测试客户");
            environmentStore.create(env);
        }
    }

    /**
     * 确保「银河证券」环境存在且带别名「银河」（多测试共用）：若先跑的用例建了
     * 不带别名的环境，这里补上别名，避免文本提取用例因执行顺序而失配。
     */
    private void ensureYinheEnv() throws Exception {
        if (!environmentStore.exists("银河证券")) {
            Environment env = new Environment();
            env.setName("银河证券");
            env.setAlias(new ArrayList<>(Arrays.asList("银河")));
            environmentStore.create(env);
        } else {
            Environment env = environmentStore.get("银河证券");
            if (env.getAlias() == null || env.getAlias().isEmpty()) {
                env.setAlias(new ArrayList<>(Arrays.asList("银河")));
                environmentStore.update(env);
            }
        }
    }

    /** 新建支持会话（绑定「测试客户」），返回 id */
    private long createSession() throws Exception {
        ensureTestCustomer();
        MvcResult result = mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"排查会话\",\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("id").asLong();
    }

    /** 上传一个纯文本附件，返回 uuid */
    private String uploadAttachment(long sessionId) throws Exception {
        MvcResult result = mvc.perform(multipart(
                                "/api/support/sessions/" + sessionId + "/attachments")
                                .file(new MockMultipartFile("file", "note.txt", "text/plain",
                                        "hello attachment".getBytes(StandardCharsets.UTF_8))))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("uuid").asText();
    }

    /** 构造「其他人」的登录 Cookie（越权访问用） */
    private Cookie otherUserCookie() {
        String token = sessionStore.create("other", "其他人", "other-token");
        return new Cookie(AuthService.TOKEN_COOKIE, token);
    }

    /** 构造「第三人」的登录 Cookie（并发转派/越权用，与 other 不同账号） */
    private Cookie thirdUserCookie() {
        String token = sessionStore.create("third", "第三人", "third-token");
        return new Cookie(AuthService.TOKEN_COOKIE, token);
    }

    /**
     * 预写账号→姓名映射（优化轮 Task 5）：个人转派要求目标账号已有映射（生产上由
     * AuthService 登录成功处 upsert，等效于该账号登录过），测试里直接写映射表等效模拟。
     */
    private void ensureUserNames() {
        userNameStore.upsert("other", "其他人");
        userNameStore.upsert("third", "第三人");
    }

    /** 重复字符串 n 次（Java 8 无 String.repeat） */
    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /** 会话列表按 kind 隔离：支持会话只出现在 /api/support，不出现在 /api/qa */
    @Test
    void 支持会话与问答会话按kind隔离() throws Exception {
        long id = createSession();

        MvcResult support = mvc.perform(get("/api/support/sessions"))
                .andExpect(status().isOk())
                .andReturn();
        String supportBody = support.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(supportBody.contains("\"id\":" + id), "支持会话列表应包含新建会话");

        MvcResult qa = mvc.perform(get("/api/qa/sessions"))
                .andExpect(status().isOk())
                .andReturn();
        String qaBody = qa.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(qaBody.contains("\"id\":" + id), "问答会话列表不应包含支持会话");
    }

    /** AI 未配置：提前拦截，不落任何消息 */
    @Test
    void AI未配置时提问返回need_ai_config且不落消息() throws Exception {
        // AiGatewayClient mock 默认 isConfigured()=false
        long id = createSession();

        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"服务为什么起不来\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answered").value(false))
                .andExpect(jsonPath("$.need_ai_config").value(true));

        // 提前拦截：不落 user 消息
        MvcResult result = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode messages = mapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("messages");
        assertEquals(0, messages.size(), "AI 未配置拦截后不应落消息");
    }

    /** ask 正常路径：asked=true 且 askId 非空；user 消息落库含附件名清单；附件清单文本交 agent */
    @Test
    void ask正常路径_落库并交接agent() throws Exception {
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(555L);

        long id = createSession();
        String uuid = uploadAttachment(id);
        String question = "帮我看看 note.txt 里的日志";

        MvcResult result = mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\","
                                + "\"attachmentIds\":[\"" + uuid + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true))
                .andExpect(jsonPath("$.askId").value(555))
                .andReturn();

        // user 消息已落库：含提问文本与附件名清单
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("messages");
        assertEquals(1, rows.size());
        assertEquals("user", rows.get(0).path("role").asText());
        String contentMd = rows.get(0).path("content_md").asText();
        assertTrue(contentMd.contains(question), "落库消息应含提问文本");
        assertTrue(contentMd.contains("note.txt"), "落库消息应含附件名清单");
        // attachments 元数据解析
        assertEquals(1, rows.get(0).path("attachments").size());
        assertEquals("note.txt", rows.get(0).path("attachments").get(0).path("name").asText());

        // agent 收到的附件清单应含附件可读路径；askId 为 insert 的 support_ask 行
        org.mockito.ArgumentCaptor<String> manifestCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq(question), any(), manifestCaptor.capture(), anyString(), any(), any(), any());
        String manifest = manifestCaptor.getValue();
        assertNotNull(manifest);
        assertTrue(manifest.contains("note.txt"), "附件清单应含附件文件名");
        assertTrue(manifest.contains(uuid), "附件清单应含附件目录路径（read_attachment 可读）");
    }

    /**
     * per-ask 模型切换（优化轮 Task 4）：非法 model（∉ aiModelOptions）→ 400「不支持的模型」；
     * options 内合法 model → 透传给 agentService.ask；不传 model → agent 收到 null（服务侧
     * 缺省解析为全局主模型）；options 缺省（null/空）时仅全局主模型 aiModel 可用。
     */
    @Test
    void ask模型切换_非法400_合法透传_缺省为空() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiModel("glm-5.3-flash");
        cfg.setAiModelOptions(Arrays.asList("glm-5.3-flash", "deepseek-v4.1-flash"));
        globalConfigStore.save(cfg);
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(880L);

        long id = createSession();

        // 非法 model（不在 options 内）→ 400「不支持的模型」
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"切换模型提问\",\"model\":\"gpt-x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("不支持的模型：gpt-x"));

        // options 内的合法 model → 透传给 agentService.ask
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"切换模型提问\",\"model\":\"deepseek-v4.1-flash\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true))
                .andExpect(jsonPath("$.askId").value(880));
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq("切换模型提问"), any(), any(), anyString(), eq("deepseek-v4.1-flash"), any(), any());

        // 不传 model → agent 收到 null（由服务侧落库/走全局主模型）
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"默认模型提问\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq("默认模型提问"), any(), any(), anyString(), isNull(), any(), any());

        // options 缺省（null/空）时仅全局主模型可用：传全局名可用，传其他名 400
        GlobalConfig emptyOptions = new GlobalConfig();
        emptyOptions.setAiModel("glm-5.3-flash");
        globalConfigStore.save(emptyOptions);
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"空options提问\",\"model\":\"glm-5.3-flash\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"空options非法提问\",\"model\":\"deepseek-v4.1-flash\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("不支持的模型：deepseek-v4.1-flash"));
    }

    /** mark：非法值 400、合法值 200 且落库、归属人可标注（含历史 ask）、第三人 404 防泄露 */
    @Test
    void mark_校验与越权() throws Exception {
        long id = createSession();
        long ownAskId = askStore.insert(id, "tester", "我的提问");
        long otherAskId = askStore.insert(id, "other", "别人的提问");

        // 非法枚举值 → 400
        mvc.perform(post("/api/support/asks/" + ownAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"good\"}"))
                .andExpect(status().isBadRequest());

        // 合法值 → 200 且落库
        mvc.perform(post("/api/support/asks/" + ownAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marked").value(true));
        assertEquals("resolved", askStore.get(ownAskId).get("mark"));

        // 优化轮归属人口径：ask.user 不参与判定，会话当前归属人（tester）也可标注
        // 会话内他人（前任归属人）留下的历史 ask → 200
        mvc.perform(post("/api/support/asks/" + otherAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"unresolved\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.marked").value(true));
        assertEquals("unresolved", askStore.get(otherAskId).get("mark"));

        // 不存在的提问 → 404
        mvc.perform(post("/api/support/asks/999999/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isNotFound());

        // 非参与人 → 404（防泄露：other 自建会话里的 ask，tester 未参与）
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"他人会话\",\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long foreignSession = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        long foreignAskId = askStore.insert(foreignSession, "other", "他人会话的提问");
        mvc.perform(post("/api/support/asks/" + foreignAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isNotFound());
    }

    /**
     * mark↔assistant 映射（m2 改按 chat_message.ask_id 精确关联）：
     * - 带 ask_id 的 assistant 消息只关联到对应 ask 的 mark；
     * - 失败 ask（answer 空、无 assistant 消息）天然不关联任何消息；
     * - 无 ask_id 的旧 assistant 消息（M1 存量数据）mark 为 null，不占用映射。
     */
    @Test
    void mark映射_按askId精确关联() throws Exception {
        long id = createSession();
        // 照生产状态直接造库：三个 ask（成功 / 失败 / 成功）+ 对应消息
        long ask1 = askStore.insert(id, "tester", "第一问");
        askStore.update(ask1, "第一个回答", 0, null, 10L, true, "正常收口");
        long failedAskId = askStore.insert(id, "tester", "失败提问");
        askStore.update(failedAskId, "", 0, null, 10L, false, "模型返回正文为空");
        long ask3 = askStore.insert(id, "tester", "第三问");
        askStore.update(ask3, "第三个回答", 0, null, 30L, true, "正常收口");

        chatStore.insertMessage(id, "user", "第一问", null);
        chatStore.insertMessage(id, "assistant", "第一个回答", null, null, ask1);
        chatStore.insertMessage(id, "user", "第三问", null);
        chatStore.insertMessage(id, "assistant", "第三个回答", null, null, ask3);
        chatStore.insertMessage(id, "assistant", "旧消息（M1 存量，无 ask_id）", null);

        // 只标第三问：应精确落到第三条 assistant 消息上
        mvc.perform(post("/api/support/asks/" + ask3 + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isOk());

        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("messages");
        JsonNode first = null;
        JsonNode third = null;
        JsonNode legacy = null;
        for (JsonNode row : rows) {
            if (!"assistant".equals(row.path("role").asText())) {
                continue;
            }
            String content = row.path("content_md").asText();
            if ("第一个回答".equals(content)) {
                first = row;
            } else if ("第三个回答".equals(content)) {
                third = row;
            } else {
                legacy = row;
            }
        }
        assertNotNull(first, "应取到第一条 assistant 消息");
        assertNotNull(third, "应取到第三问的 assistant 消息");
        assertNotNull(legacy, "应取到无 ask_id 的旧 assistant 消息");

        // 第一条：askId 关联到 ask1，但未标记 → mark 为 null
        assertEquals(ask1, first.path("askId").asLong(), "assistant 消息应附 askId");
        assertTrue(first.path("mark").isNull(), "未标记的 ask 对应 assistant mark 应为 null");
        // 第三条：askId 精确关联，mark 取到 resolved
        assertEquals(ask3, third.path("askId").asLong());
        assertEquals("resolved", third.path("mark").asText(), "标注应精确落到对应 askId 的消息上");
        // 旧消息：无 askId、mark 为 null，不占用任何 ask 的映射
        assertTrue(legacy.path("askId").isMissingNode() || legacy.path("askId").isNull(),
                "无 ask_id 的旧 assistant 消息不应附 askId");
        assertTrue(legacy.path("mark").isNull(), "旧 assistant 消息 mark 应为 null");
    }

    /**
     * 存量会话（customer_name 为 NULL）回退提问文本提取（优化轮 Task 6 兼容）：
     * 提问含客户别名 → 系统提示词仍注入客户主键名（SupportPrompts 按 scope_key 精确匹配）。
     */
    @Test
    void 存量会话无绑定客户时回退提问文本提取() throws Exception {
        // 造一个含别名的客户环境（照 EnvironmentToolTest 方式直接走 EnvironmentStore），
        // 并造一条该客户的 env 套路行（否则客户段不注入，无法断言主键名出现）
        ensureYinheEnv();
        playbookStore.upsert("env", "银河证券", "银河证券专线排查：先查专线状态。", "tester");

        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(556L);

        // 照存量数据造会话：不写 customer_name 列（NULL），owner=tester 满足写口径
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at,"
                + " kind, owner) VALUES ('存量会话', 'tester', 1, 1, 'support', 'tester')");
        Long legacyId = jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);

        String question = "银河那边生产环境部署卡住了";
        mvc.perform(post("/api/support/sessions/" + legacyId + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));

        org.mockito.ArgumentCaptor<String> promptCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(legacyId),
                eq(question), any(), any(), promptCaptor.capture(), any(), any(), any());
        String prompt = promptCaptor.getValue();
        assertTrue(prompt.contains("银河证券"), "别名命中应向系统提示词注入客户主键名，实际：" + prompt);
    }

    // ------------------------------------------------------------------
    // 优化轮 Task 6：客户绑定（新建会话流程）
    // ------------------------------------------------------------------

    /** 新建会话缺 customerName → 400「请先选择客户」；客户不在环境库 → 400「客户不存在：xxx」 */
    @Test
    void createSession缺客户与客户不存在400() throws Exception {
        mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"没选客户\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请先选择客户"));
        // 空白 customerName（trim 后为空）同样 400
        mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"没选客户\",\"customerName\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请先选择客户"));
        mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerName\":\"不存在的客户\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("客户不存在：不存在的客户"));
    }

    /** 绑定成功：customer_name 落列，messages 响应透出 customerName */
    @Test
    void createSession绑定客户落列且messages透出() throws Exception {
        ensureTestCustomer();
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"绑定会话\",\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerName").value("测试客户"))
                .andReturn();
        long id = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        assertEquals("测试客户", chatStore.findSession(id).get("customer_name"), "绑定客户应落列");

        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals("测试客户", mapper.readTree(
                        messages.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("customerName").asText(), "messages 响应应透出绑定客户");
    }

    /**
     * 绑定即锁定（审查修复后的口径）：提问文本不含客户名、playbook 无该客户套路行时，
     * systemPrompt 也必含「会话绑定客户」固定条款与绑定客户名（绑定痕迹不依赖造数）。
     */
    @Test
    void 绑定客户后systemPrompt含绑定客户() throws Exception {
        // 只造客户环境，不造 playbook 套路行：绑定条款必须独立于套路注入可见
        if (!environmentStore.exists("银河证券")) {
            Environment env = new Environment();
            env.setName("银河证券");
            environmentStore.create(env);
        }

        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(656L);

        // 新建会话时绑定银河证券；提问文本刻意不出现任何客户名/别名
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"绑定锁定\",\"customerName\":\"银河证券\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long id = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        String question = "生产环境部署卡住了，帮我看看";
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));

        org.mockito.ArgumentCaptor<String> promptCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq(question), any(), any(), promptCaptor.capture(), any(), any(), any());
        String prompt = promptCaptor.getValue();
        assertTrue(prompt.contains("【会话绑定客户】"), "绑定后 systemPrompt 应含绑定条款，实际：" + prompt);
        assertTrue(prompt.contains("本会话已绑定客户：银河证券"),
                "绑定条款应含绑定客户名（不依赖 playbook 造数），实际：" + prompt);
        assertTrue(prompt.contains("所有排查围绕该客户展开"),
                "绑定条款应明示锁定排查范围，实际：" + prompt);
    }

    /** 他人会话上传附件 → 404（防泄露，与 messages/mark 同策略） */
    @Test
    void 他人会话上传附件404() throws Exception {
        long id = createSession();
        mvc.perform(multipart("/api/support/sessions/" + id + "/attachments")
                        .file(new MockMultipartFile("file", "intruder.txt", "text/plain",
                                "x".getBytes(StandardCharsets.UTF_8)))
                        .cookie(otherUserCookie()))
                .andExpect(status().isNotFound());
    }

    /** imageNames（/api/images 来源）：合法名转 image 块，非法名忽略不 500，缺失名进清单注明，元数据回显 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void imageNames图片转image块传给agent() throws Exception {
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(557L);

        // 手工往 {dataDir}/data/images/ 写一个小 png（UUID 命名，等同 /api/images 落盘产物）
        String pngName = "11111111-2222-3333-4444-555555555555.png";
        Path imagesDir = tempDir.resolve("data").resolve("images");
        Files.createDirectories(imagesDir);
        Files.write(imagesDir.resolve(pngName), new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

        long id = createSession();
        String question = "看下这张截图";
        // 三个名字：合法存在 / 路径穿越（应忽略）/ 合法但缺失（应注明）
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\",\"imageNames\":["
                                + "\"" + pngName + "\","
                                + "\"../secret.png\","
                                + "\"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.png\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));

        org.mockito.ArgumentCaptor<List> blocksCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        org.mockito.ArgumentCaptor<String> manifestCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq(question), blocksCaptor.capture(), manifestCaptor.capture(), anyString(),
                any(), any(), any());
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) blocksCaptor.getValue();
        assertEquals(1, blocks.size(), "只有合法且存在的 png 应转成 image 块");
        Map<String, Object> source = (Map<String, Object>) blocks.get(0).get("source");
        assertEquals("image", blocks.get(0).get("type"));
        assertEquals("image/png", source.get("media_type"));
        assertNotNull(source.get("data"));
        assertTrue(String.valueOf(manifestCaptor.getValue()).contains("缺失"),
                "缺失图片应在附件清单注明，实际：" + manifestCaptor.getValue());

        // user 消息 attachments_json 回显：两个合法名都记上且 source=images（非法名不记）
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode attachments = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("messages").get(0).path("attachments");
        assertEquals(2, attachments.size(), "两个合法名都应记入 attachments 元数据");
        assertEquals("images", attachments.get(0).path("source").asText());
        assertEquals("images", attachments.get(1).path("source").asText());
        assertEquals(pngName, attachments.get(0).path("name").asText());
    }

    /** 他人会话访问 messages → 404（防泄露）；删除会话级联后本人也 404 */
    @Test
    void 他人会话404_删除后级联() throws Exception {
        long id = createSession();

        mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(otherUserCookie()))
                .andExpect(status().isNotFound());

        mvc.perform(delete("/api/support/sessions/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isNotFound());
    }

    /** SSE：publish 两个事件后订阅可回放；controller 层返回 200 且 content-type 为 text/event-stream */
    @Test
    void sse事件流_回放与响应头() throws Exception {
        long id = createSession();
        long askId = askStore.insert(id, "tester", "事件流提问");
        String topic = String.valueOf(askId);
        sseHub.publish(topic, "status", "查工单");
        sseHub.publish(topic, "content", "答案片段");

        // 回放语义：since=0 收到两条，since=1 只收到第二条
        List<Map<String, Object>> all = sseHub.replay(topic, 0);
        assertEquals(2, all.size());
        assertEquals("status", all.get(0).get("type"));
        assertEquals("content", all.get(1).get("type"));
        List<Map<String, Object>> tail = sseHub.replay(topic, 1);
        assertEquals(1, tail.size());
        assertEquals("content", tail.get(0).get("type"));

        // controller 层：200 且 content-type text/event-stream，进入异步
        mvc.perform(get("/api/support/asks/" + askId + "/events")
                        .param("since", "0"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted());

        // 非法 askId → 404；他人 askId → 404
        mvc.perform(get("/api/support/asks/999999/events"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/support/asks/" + askId + "/events")
                        .param("since", "0")
                        .cookie(otherUserCookie()))
                .andExpect(status().isNotFound());
    }

    /**
     * 反问作答端点（M2 Task 5 / 优化轮归属口径）：归属人作答 200 且发 question_answered 事件；
     * 空回答 400；无挂起（Service 抛 IllegalStateException）400；原提问人（转派后非归属人）
     * 作答 400；他人会话 askId 404 防泄露。
     */
    @Test
    void answer端点_作答200_无挂起400_越权拦截() throws Exception {
        ensureUserNames();
        long id = createSession();
        long ownAskId = askStore.insert(id, "tester", "我的反问提问");

        // 正常作答 → 200 answered=true，agentService.answerAsk 收到原文，并发出 question_answered 事件
        mvc.perform(post("/api/support/asks/" + ownAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"端口是8080\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answered").value(true));
        verify(agentService).answerAsk(ownAskId, "端口是8080");
        List<Map<String, Object>> events = sseHub.replay(String.valueOf(ownAskId), 0);
        assertEquals(1, events.size());
        assertEquals("question_answered", events.get(0).get("type"));
        assertEquals("端口是8080", events.get(0).get("data"));

        // 空回答 → 400
        mvc.perform(post("/api/support/asks/" + ownAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // 无挂起/挂起已超时（Service 抛 IllegalStateException「当前没有等待中的反问」）→ 400
        //（对本人 askId 重新打桩模拟挂起已超时的迟到作答）
        doThrow(new IllegalStateException("当前没有等待中的反问"))
                .when(agentService).answerAsk(eq(ownAskId), anyString());
        mvc.perform(post("/api/support/asks/" + ownAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"迟到作答\"}"))
                .andExpect(status().isBadRequest());

        // 优化轮归属人口径：answer 为写操作，仅会话当前归属人可作答。
        // 原提问人（转派后非归属人）作答 → 400「当前由 xx 处理中」
        long forwardedId = createSession();
        mvc.perform(post("/api/support/sessions/" + forwardedId + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk());
        long creatorAskId = askStore.insert(forwardedId, "other", "归属人转出后的提问");
        mvc.perform(post("/api/support/asks/" + creatorAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"原提问人作答\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 other 处理中，原提问人只读"));

        // 他人会话的 askId → 404（防泄露：ask 属于 other 自建会话，tester 非归属人非创建人）
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"他人会话\",\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long foreignSession = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        long foreignAskId = askStore.insert(foreignSession, "other", "他人会话的提问");
        mvc.perform(post("/api/support/asks/" + foreignAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"越权作答\"}"))
                .andExpect(status().isNotFound());
    }

    /**
     * 中断端点（优化轮 Task 3）：归属人取消 200 且 cancelled=true（幂等，重复取消仍 200）；
     * 第三人 404 防泄露；不存在的 askId 404。
     */
    @Test
    void cancel端点_归属人幂等取消_越权拦截() throws Exception {
        long id = createSession();
        long askId = askStore.insert(id, "tester", "要中断的提问");

        mvc.perform(post("/api/support/asks/" + askId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled").value(true));
        verify(agentService).cancelAsk(askId);

        // 幂等：重复取消仍成功
        mvc.perform(post("/api/support/asks/" + askId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled").value(true));

        // 第三人 → 404（防泄露）
        mvc.perform(post("/api/support/asks/" + askId + "/cancel")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isNotFound());

        // 不存在的 askId → 404
        mvc.perform(post("/api/support/asks/999999/cancel"))
                .andExpect(status().isNotFound());

        // resolved 终态拦截（T3 审查遗留补齐，照 mark/answer 同款）：已解决会话不可再中断
        long resolvedId = createSession();
        long resolvedAskId = askStore.insert(resolvedId, "tester", "已解决会话里的提问");
        mvc.perform(post("/api/support/sessions/" + resolvedId + "/resolve"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/support/asks/" + resolvedAskId + "/cancel"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决，不可再操作"));
        verify(agentService, never()).cancelAsk(eq(resolvedAskId));
    }

    // ------------------------------------------------------------------
    // 优化轮：委派转发 + 单归属人状态机（open → forwarded → resolved）
    // ------------------------------------------------------------------

    /**
     * 转派全链路主干：归属人转派给个人 → owner 变更、状态归 forwarded、红点计数 →
     * 原提问人只读（读 200、写 400「当前由 xx 处理中」）→ 第三人读写全 404（防泄露）→
     * 归属人续聊 → 连续转派 → 新归属人标记解决 → resolved 终态（不可再转派/提问），
     * resolved 后任何登录用户可读。
     */
    @Test
    void 转派全链路_个人转派_原提问人只读_解决后全员可读() throws Exception {
        ensureUserNames();
        long id = createSession();

        // 归属人（创建人）转派给 other
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("forwarded"))
                .andExpect(jsonPath("$.owner").value("other"));
        assertEquals("other", chatStore.findSession(id).get("owner"));
        assertEquals("forwarded", chatStore.findSession(id).get("status"));

        // 红点计数：other 名下至少本会话；third 的计数与库中 owner=third 且 forwarded 的实际行数一致
        //（测试类共享同一 SQLite 库，其他用例可能已给 third 留下 forwarded 会话，按实际态断言）
        MvcResult countOther = mvc.perform(get("/api/support/forwarded-count")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(mapper.readTree(countOther.getResponse()
                        .getContentAsString(StandardCharsets.UTF_8)).path("count").asInt() >= 1,
                "转派给 other 后红点计数应 ≥ 1");
        MvcResult countThird = mvc.perform(get("/api/support/forwarded-count")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isOk())
                .andReturn();
        Integer thirdExpected = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_session WHERE owner = 'third'"
                        + " AND status = 'forwarded' AND kind = 'support'", Integer.class);
        assertEquals(thirdExpected == null ? 0 : thirdExpected.intValue(),
                mapper.readTree(countThird.getResponse()
                        .getContentAsString(StandardCharsets.UTF_8)).path("count").asInt(),
                "红点计数应与 owner=third 且 forwarded 的会话数一致");

        // 列表可见性：owner=other 与 created_by=tester 都能看到该会话
        MvcResult ownerList = mvc.perform(get("/api/support/sessions")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(ownerList.getResponse().getContentAsString(StandardCharsets.UTF_8)
                .contains("\"id\":" + id), "归属人列表应含转派来的会话");
        assertTrue(mvc.perform(get("/api/support/sessions")).andReturn()
                        .getResponse().getContentAsString(StandardCharsets.UTF_8)
                        .contains("\"id\":" + id),
                "原提问人列表应含自己创建（已转出）的会话");

        // 原提问人只读：messages 200，但写操作 → 400「当前由 xx 处理中」
        mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"原提问人想补充\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 other 处理中，原提问人只读"));
        mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 other 处理中，原提问人只读"));

        // 第三人：读写全部 404（防泄露）
        mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"第三人的提问\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"third\"}"))
                .andExpect(status().isNotFound());

        // 归属人 other 可写：续聊成功，随后连续转派给 third
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(778L);
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"归属人补充信息\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"third\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("third"));
        assertEquals("third", chatStore.findSession(id).get("owner"));

        // 新归属人 third 标记解决
        mvc.perform(post("/api/support/sessions/" + id + "/resolve")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("resolved"));
        assertEquals("resolved", chatStore.findSession(id).get("status"));

        // resolved 终态：不可再转派/提问（对归属人 third 同样拦截）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前状态不可转派"));
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(779L);
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"终态后再问\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决，不能再提问"));

        // resolved 终态禁写（优化单 10：结束后所有人都只能查看）：
        // 标注/作答/附件上传一律 400「会话已解决，不可再操作」
        long terminalAskId = askStore.insert(id, "third", "终态后的提问");
        mvc.perform(post("/api/support/asks/" + terminalAskId + "/mark")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"unresolved\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决，不可再操作"));
        mvc.perform(post("/api/support/asks/" + terminalAskId + "/answer")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"终态后再作答\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决，不可再操作"));
        mvc.perform(multipart("/api/support/sessions/" + id + "/attachments")
                        .file(new MockMultipartFile("file", "late.txt", "text/plain",
                                "x".getBytes(StandardCharsets.UTF_8)))
                        .cookie(thirdUserCookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决，不可再操作"));

        // resolved 后任何登录用户可读（原提问人之外的第二批读者）
        mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk());
    }

    /** 转派参数与归属校验：仅归属人可转派；targetUser/groupId 二选一（都传/都不传 400）；目标账号空 400 */
    @Test
    void 转派_归属与参数校验() throws Exception {
        ensureUserNames();
        long id = createSession();

        // 非归属人转派：原提问人就是创建人本人（owner=created_by），用第三人触发 → 404
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"third\"}"))
                .andExpect(status().isNotFound());

        // 都不传 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        // 都传 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\",\"groupId\":1}"))
                .andExpect(status().isBadRequest());

        // 转给自己 → 400（防自转派/会话僵死；账号存在性校验移交 Task 5 user_name 上线后补）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"tester\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("不能转派给自己"));

        // 正常转派后（forwarded 态），归属人 other 可再次转派（连续转派）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"third\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("third"));
    }

    /**
     * 转派给项目组：优先接收人（is_priority=1）直接成为 owner，会话记录 group_id；
     * 无组 / 无成员 / 无优先接收人 / 优先接收人无姓名映射（账号不存在）→ 400。
     */
    @Test
    void 转派给项目组_优先接收人接管_异常分支400() throws Exception {
        // 组一：dev1 普通成员、dev2 优先接收人（映射预写：组转派存在性校验要求登录过）
        userNameStore.upsert("dev2", "开发二号");
        long groupId = projectGroupStore.createGroup("支持转派一组", "tester");
        projectGroupStore.addMember(groupId, "dev1", false);
        projectGroupStore.addMember(groupId, "dev2", true);

        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":" + groupId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("forwarded"))
                .andExpect(jsonPath("$.owner").value("dev2"));
        assertEquals("dev2", chatStore.findSession(id).get("owner"), "优先接收人直接成为归属人");
        // group_id 列为 TEXT，SQLite JDBC 以 String 返回：按实际类型断言，不做 (Number) 强转
        assertEquals(String.valueOf(groupId),
                String.valueOf(chatStore.findSession(id).get("group_id")), "组转派记录 group_id");

        // 优先接收人无姓名映射（拼错账号，等效从未登录过）→ 400，与个人转派同口径
        long ghostGroup = projectGroupStore.createGroup("支持转派幽灵优先组", "tester");
        projectGroupStore.addMember(ghostGroup, "t5-ghost", true);
        long idGhost = createSession();
        mvc.perform(post("/api/support/sessions/" + idGhost + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":" + ghostGroup + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("转派对象不存在：t5-ghost"));

        // 无优先接收人 → 400
        long noPriorityGroup = projectGroupStore.createGroup("支持转派无优先组", "tester");
        projectGroupStore.addMember(noPriorityGroup, "dev1", false);
        long id2 = createSession();
        mvc.perform(post("/api/support/sessions/" + id2 + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":" + noPriorityGroup + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("项目组「支持转派无优先组」没有设置优先接收人，无法转派"));

        // 组无成员 → 400
        long emptyGroup = projectGroupStore.createGroup("支持转派空组", "tester");
        long id3 = createSession();
        mvc.perform(post("/api/support/sessions/" + id3 + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":" + emptyGroup + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("项目组「支持转派空组」没有成员，无法转派"));

        // 组不存在 → 400
        long id4 = createSession();
        mvc.perform(post("/api/support/sessions/" + id4 + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":99999999}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("项目组不存在：99999999"));
    }

    /** 会话改名：仅归属人；空标题/超 30 字 400；转派后原提问人改名 400、第三人 404 */
    @Test
    void 会话改名_仅归属人_长度校验() throws Exception {
        ensureUserNames();
        long id = createSession();

        // 归属人（创建人本人）改名成功并落库
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"打印机排查\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.renamed").value(true))
                .andExpect(jsonPath("$.title").value("打印机排查"));
        assertEquals("打印机排查", chatStore.findSession(id).get("title"));

        // 空标题 → 400；超 30 字 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + repeat("标", 31) + "\"}"))
                .andExpect(status().isBadRequest());

        // 转派后：原提问人改名 → 400「当前由 xx 处理中」；第三人 → 404；新归属人 → 200
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"原提问人改名\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 other 处理中，原提问人只读"));
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"第三人改名\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"归属人改名\"}"))
                .andExpect(status().isOk());
        assertEquals("归属人改名", chatStore.findSession(id).get("title"));
    }

    /**
     * 首问标题生成只补空（优化单 4 终审 I-1 修复回归）：已有标题（新建命名/手动改名）
     * 的会话首问不覆盖；无标题会话首问仍自动生成。
     */
    @Test
    void 首问不覆盖已有标题_无标题时自动生成() throws Exception {
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any())).thenReturn(880L);

        // 新建时已带标题 → 首问不覆盖
        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"第一问，帮我看看服务为什么起不来\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
        assertEquals("排查会话", chatStore.findSession(id).get("title"),
                "首问不应覆盖新建时手动命名的标题");

        // 手动改名后再首问 → 仍不覆盖
        mvc.perform(post("/api/support/sessions/" + id + "/rename")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"改名标题\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"第二问\"}"))
                .andExpect(status().isOk());
        assertEquals("改名标题", chatStore.findSession(id).get("title"),
                "首问不应覆盖改名后的标题");

        // 无标题会话（新建不带 title）→ 首问自动生成（去空白截 30 字内不截断）
        ensureTestCustomer();
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long untitled = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        mvc.perform(post("/api/support/sessions/" + untitled + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"无标题会话的首问\"}"))
                .andExpect(status().isOk());
        assertEquals("无标题会话的首问", chatStore.findSession(untitled).get("title"),
                "无标题会话首问应自动生成标题");
    }

    // ------------------------------------------------------------------
    // 优化轮 Task 5：姓名映射 + 各端展示点旁注
    // ------------------------------------------------------------------

    /**
     * 姓名映射（优化轮 Task 5）：resolve 响应附 ownerName（映射中文姓名）；sessions 列表
     * 每项旁注 ownerName/createdByName；GET /users/names 一次性全量映射；映射缺失回显账号兜底。
     */
    @Test
    void 姓名映射_resolve与列表旁注姓名_全量映射接口_缺失回显账号() throws Exception {
        // 模拟登录：生产上 AuthService 登录成功处 upsert 映射，测试直接写映射表等效
        userNameStore.upsert("tester", "测试用户");

        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("resolved"))
                .andExpect(jsonPath("$.ownerName").value("测试用户"));

        // sessions 列表：owner/created_by 旁注中文姓名
        MvcResult list = mvc.perform(get("/api/support/sessions"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode sessions = mapper.readTree(
                list.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("sessions");
        JsonNode mine = null;
        for (JsonNode item : sessions) {
            if (item.path("id").asLong() == id) {
                mine = item;
            }
        }
        assertNotNull(mine, "列表应含新建会话");
        assertEquals("测试用户", mine.path("ownerName").asText(), "ownerName 应为映射姓名");
        assertEquals("测试用户", mine.path("createdByName").asText(), "createdByName 应为映射姓名");

        // 一次性全量映射接口（前端兜底渲染用）
        mvc.perform(get("/api/support/users/names"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tester").value("测试用户"));

        // 映射缺失回显账号兜底：用从未 upsert 过的独立账号 t5-fresh（避免与本类其他
        // 用例 ensureUserNames 写入的 other/third 映射互相污染）；防御性先清一次映射
        jdbc.update("DELETE FROM user_name WHERE user = 't5-fresh'");
        String freshToken = sessionStore.create("t5-fresh", "映射缺失用户", "t5-fresh-token");
        Cookie freshCookie = new Cookie(AuthService.TOKEN_COOKIE, freshToken);
        MvcResult created = mvc.perform(post("/api/support/sessions")
                        .cookie(freshCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"他人会话\",\"customerName\":\"测试客户\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long freshId = mapper.readTree(
                created.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("id").asLong();
        MvcResult freshList = mvc.perform(get("/api/support/sessions").cookie(freshCookie))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode freshSessions = mapper.readTree(
                freshList.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("sessions");
        JsonNode freshItem = null;
        for (JsonNode item : freshSessions) {
            if (item.path("id").asLong() == freshId) {
                freshItem = item;
            }
        }
        assertNotNull(freshItem, "列表应含 t5-fresh 的会话");
        assertEquals("t5-fresh", freshItem.path("ownerName").asText(), "映射缺失应回显账号");
        assertEquals("t5-fresh", freshItem.path("createdByName").asText(), "映射缺失应回显账号");
    }

    /**
     * 个人转派对象存在性校验（T1 审查移交，优化轮 Task 5）：目标账号无姓名映射
     * （等效从未登录过 Odyssey）→ 400「转派对象不存在」，归属不变。
     */
    @Test
    void forward转给不存在账号400() throws Exception {
        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"t5-ghost\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("转派对象不存在：t5-ghost"));
        assertEquals("tester", chatStore.findSession(id).get("owner"), "转派失败归属不变");
    }

    /**
     * events 端点合成 done（生产冒烟缺陷修复）：SSE 缓冲 2h TTL——用户超时回到会话时
     * 回放可能为空/缺终止事件，真实 done 永不再来，前端 pending「分析中…」永挂。
     * 该 ask 不在活跃注册表（agentService 为 @MockBean，isAskActive 默认 false 等效已收口/
     * 服务重启）时，events 订阅回放末尾补发合成 done——ok 取 support_ask 行终态（收口
     * 成功 true / 失败落库 false，不误导标注）；活跃中的 ask 不补发（真实 done 照常到达）。
     */
    @Test
    void events已收口ask补发合成done_活跃不补发() throws Exception {
        long id = createSession();
        // 收口成功落库（ok=1）→ 合成 done ok=true
        long askId = askStore.insert(id, "tester", "已收口的提问");
        askStore.update(askId, "答案", 0, null, 10L, true, "正常收口");
        MvcResult async = mvc.perform(get("/api/support/asks/" + askId + "/events")
                        .param("since", "0"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult done = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn();
        String body = done.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"type\":\"done\""), "回放末尾应有合成 done，实际：" + body);
        assertTrue(body.contains("\"ok\":true"), "合成 done ok 应取 ask 行终态（成功=true），实际：" + body);

        // 失败落库（ok=0）→ 合成 done ok=false（不误导标注）
        long failedAsk = askStore.insert(id, "tester", "失败落库的提问");
        askStore.update(failedAsk, "", 0, null, 10L, false, "模型返回正文为空");
        MvcResult async2 = mvc.perform(get("/api/support/asks/" + failedAsk + "/events")
                        .param("since", "0"))
                .andExpect(request().asyncStarted())
                .andReturn();
        String body2 = mvc.perform(asyncDispatch(async2)).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body2.contains("\"type\":\"done\""), "失败落库 ask 也应补发合成 done");
        assertTrue(body2.contains("\"ok\":false"), "合成 done ok 应取 ask 行终态（失败=false），实际：" + body2);

        // 活跃中的 ask（isAskActive=true 打桩）：真实 done 会照常到达——不补发合成 done
        //（缓冲无新增 done），且连接保持长连不 complete（终态才发完即关），故此处不
        // dispatch（活跃流永不完成会悬挂等待），改用 SseHub 缓冲断言
        when(agentService.isAskActive(anyLong())).thenReturn(true);
        long activeAsk = askStore.insert(id, "tester", "活跃中的提问");
        mvc.perform(get("/api/support/asks/" + activeAsk + "/events")
                        .param("since", "0"))
                .andExpect(request().asyncStarted())
                .andReturn();
        List<Map<String, Object>> buffered = sseHub.replay(String.valueOf(activeAsk), 0);
        boolean syntheticDone = false;
        for (Map<String, Object> e : buffered) {
            if ("done".equals(e.get("type"))) {
                syntheticDone = true;
            }
        }
        assertFalse(syntheticDone, "活跃 ask 不应补发合成 done（缓冲无 done），实际：" + buffered);
    }

    // ------------------------------------------------------------------
    // 三期转派追踪（forward-trace Task 1）：转派链日志 + 可见性规则扩展
    // ------------------------------------------------------------------

    /**
     * 转派追踪全链路（缺陷修复场景）：tester 创建 → 转给 other（个人）→ other 转给项目组
     * （third 优先接管）→ third 转回提交者 tester。每步写 session_forward_log
     * （组转派 to_user 与 to_group_id 都存）；messages 响应附 forwardLog（姓名/组名旁注）；
     * 历史参与人（前任归属人 other）转回后既非 owner 也非 created_by——仍可读（messages 200）、
     * 不可写（ask/forward 400「当前由 xx 处理中」）、列表仍可见；局外第三人依旧 404 防泄露。
     */
    @Test
    void 转派链日志_历史参与人可读不可写_列表可见_第三人404() throws Exception {
        ensureUserNames();
        // 转回提交者要求 tester 有姓名映射（个人转派目标存在性校验）；ensureUserNames 不含 tester
        userNameStore.upsert("tester", "测试用户");
        // 组：dev1 普通成员、third 优先接收人（third 映射已由 ensureUserNames 预写）
        long groupId = projectGroupStore.createGroup("转派链追踪组", "tester");
        projectGroupStore.addMember(groupId, "dev1", false);
        projectGroupStore.addMember(groupId, "third", true);

        long id = createSession();
        // ① tester 转给 other（个人）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("other"));
        // ② other 转给项目组（third 优先接管）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"groupId\":" + groupId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("third"));
        // ③ third 转回提交者 tester（个人转派同时清除组关联）
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"tester\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("tester"));
        assertEquals("tester", chatStore.findSession(id).get("owner"), "转回提交者后归属恢复");

        // 存储层：三条 log 按序落库，组转派条目 to_user 与 to_group_id 都存
        List<Map<String, Object>> logs = chatStore.forwardLog(id);
        assertEquals(3, logs.size(), "个人/组/转回各写一条转派日志");
        assertEquals("tester", logs.get(0).get("from_user"));
        assertEquals("other", logs.get(0).get("to_user"));
        assertNull(logs.get(0).get("to_group_id"));
        assertEquals("other", logs.get(1).get("from_user"));
        assertEquals("third", logs.get(1).get("to_user"), "组转派 to_user 记实际接管账号（优先接收人）");
        assertEquals(String.valueOf(groupId), String.valueOf(logs.get(1).get("to_group_id")),
                "组转派同时记录 to_group_id");
        assertEquals("third", logs.get(2).get("from_user"));
        assertEquals("tester", logs.get(2).get("to_user"));

        // messages 响应附 forwardLog（姓名/组名旁注）——历史参与人 other 可读（200）
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode forwardLog = mapper.readTree(
                        messages.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("forwardLog");
        assertEquals(3, forwardLog.size());
        assertEquals("tester", forwardLog.get(0).path("fromUser").asText());
        assertEquals("测试用户", forwardLog.get(0).path("fromName").asText(), "姓名映射旁注");
        assertEquals("other", forwardLog.get(0).path("toUser").asText());
        assertEquals("其他人", forwardLog.get(0).path("toName").asText());
        assertTrue(forwardLog.get(0).path("time").asLong() > 0, "应附转派时间戳");
        assertEquals("third", forwardLog.get(1).path("toUser").asText());
        assertEquals("第三人", forwardLog.get(1).path("toName").asText());
        assertEquals("转派链追踪组", forwardLog.get(1).path("toGroupName").asText(),
                "组名经 ProjectGroupStore 解析");
        assertEquals("tester", forwardLog.get(2).path("toUser").asText());
        assertTrue(forwardLog.get(2).path("toGroupName").isNull(), "个人转派条目无组名");

        // 历史参与人不可写：ask / forward → 400「当前由 xx 处理中」（非原提问人文案）
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"前任归属人想补充\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 tester 处理中"));
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"dev1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 tester 处理中"));

        // 历史参与人上传附件同口径（SupportAttachmentController 与 SupportController 同规则）→ 400
        mvc.perform(multipart("/api/support/sessions/" + id + "/attachments")
                        .file(new MockMultipartFile("file", "late.txt", "text/plain",
                                "x".getBytes(StandardCharsets.UTF_8)))
                        .cookie(otherUserCookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("当前由 tester 处理中"));

        // 列表可见：other 既非 owner 也非 created_by，但列表仍含该会话
        MvcResult list = mvc.perform(get("/api/support/sessions").cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(list.getResponse().getContentAsString(StandardCharsets.UTF_8)
                        .contains("\"id\":" + id),
                "转派链历史参与人的会话列表应含该会话");

        // 局外第三人（未参与转派链）读写依旧 404 防泄露
        Cookie bystander = new Cookie(AuthService.TOKEN_COOKIE,
                sessionStore.create("ft-bystander", "局外人", "ft-bystander-token"));
        mvc.perform(get("/api/support/sessions/" + id + "/messages").cookie(bystander))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(bystander)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"局外人的提问\"}"))
                .andExpect(status().isNotFound());
    }

    /** 删除会话级联清理转派链日志（session_forward_log 不留孤儿行） */
    @Test
    void 删除会话级联清理转派链日志() throws Exception {
        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/forward")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUser\":\"other\"}"))
                .andExpect(status().isOk());
        assertEquals(1, chatStore.forwardLog(id).size());
        // 删除是写操作：转派后归属人是 other，须由其发起（tester 已是原提问人只读）
        mvc.perform(delete("/api/support/sessions/" + id).cookie(otherUserCookie()))
                .andExpect(status().isOk());
        assertTrue(chatStore.forwardLog(id).isEmpty(), "会话删除后转派链日志应级联清理");
    }

    // ------------------------------------------------------------------
    // M2 Task 4：工单草稿组装 + 回填关联 + linkedTicket 透出
    // ------------------------------------------------------------------

    /**
     * 草稿结构（不调 AI，纯拼装）：标题（首问首行，超 60 字截断）/问题描述（首问原文）/
     * 附件清单（首条 user 消息 attachments_json 的文件名列表，无附件写「无」）/
     * AI 已排查结论（最后一条 assistant 消息全文，无则「（AI 未产出结论）」）/
     * 备注（含 #会话id）。
     */
    @Test
    void 工单草稿_组装结构与兜底() throws Exception {
        // 会话一：有附件、有 assistant 结论
        long id = createSession();
        String attachmentsJson = "[{\"name\":\"log.txt\",\"kind\":\"text\"}]";
        chatStore.insertMessage(id, "user", "打印机不出纸\n[附件] log.txt", null, attachmentsJson);
        chatStore.insertMessage(id, "assistant", "已排查：打印服务未启动，重启后恢复。", null);

        MvcResult result = mvc.perform(post("/api/support/sessions/" + id + "/draft"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft").exists())
                .andReturn();
        String draft = mapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("draft").asText();
        assertTrue(draft.contains("## 工单信息"), "应有工单信息段");
        assertTrue(draft.contains("标题：打印机不出纸"), "标题应取首问首行，实际：" + draft);
        assertTrue(draft.contains("## 问题描述"), "应有问题描述段");
        assertTrue(draft.contains("打印机不出纸\n[附件] log.txt"), "问题描述应为首问原文");
        assertTrue(draft.contains("## 附件清单"), "应有附件清单段");
        assertTrue(draft.contains("log.txt"), "附件清单应含附件名");
        assertTrue(draft.contains("## AI 已排查结论"), "应有 AI 结论段");
        assertTrue(draft.contains("已排查：打印服务未启动，重启后恢复。"), "AI 结论应为最后一条 assistant 全文");
        assertTrue(draft.contains("## 备注"), "应有备注段");
        assertTrue(draft.contains("#" + id), "备注应含会话 id");

        // 标题截断：首问首行超 60 字 → 截 60 字加省略号
        StringBuilder longQuestion = new StringBuilder();
        for (int i = 0; i < 70; i++) {
            longQuestion.append('长');
        }
        long id2 = createSession();
        chatStore.insertMessage(id2, "user", longQuestion.toString(), null);
        MvcResult result2 = mvc.perform(post("/api/support/sessions/" + id2 + "/draft"))
                .andExpect(status().isOk())
                .andReturn();
        String draft2 = mapper.readTree(
                result2.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("draft").asText();
        String expected60 = repeat("长", 60) + "…";
        assertTrue(draft2.contains("标题：" + expected60), "标题应截断 60 字加省略号");
        assertFalse(draft2.contains("标题：" + repeat("长", 61)), "标题不应超过 60 字");
        // 无 assistant 消息 → AI 结论兜底文案
        assertTrue(draft2.contains("（AI 未产出结论）"), "无 assistant 消息应有兜底文案");
        // 无附件 → 附件清单写「无」
        assertTrue(draft2.contains("## 附件清单\n无"), "无附件时附件清单应为「无」，实际：" + draft2);
    }

    /** 回填关联：非数字 400 / 不存在 400 / 存在 200 且落库；messages 附 linkedTicket 快照；工单删除后为 null */
    @Test
    void 回填关联工单_校验落库与linkedTicket透出() throws Exception {
        // 造一张本地 ticket 表快照（照 PreRepairControllerTest 造数方式）
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('tk-support-draft', 384198, '打印服务异常', 'd', 'done', '已解决',"
                        + " '中', 'c-uuid', '正大天晴', 1, 1, 1)");
        long id = createSession();

        // 非数字工单号 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/link-ticket")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketNumber\":\"abc\"}"))
                .andExpect(status().isBadRequest());
        // 不存在的工单号 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/link-ticket")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketNumber\":\"99999999\"}"))
                .andExpect(status().isBadRequest());

        // 存在 → 200 且落库
        mvc.perform(post("/api/support/sessions/" + id + "/link-ticket")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketNumber\":\"384198\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linked").value(384198));
        assertEquals("384198", chatStore.findSession(id).get("ticket_number"));

        // messages 响应附 linkedTicket（读本地 ticket 表快照）
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode linked = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("linkedTicket");
        assertEquals(384198, linked.path("number").asInt());
        assertEquals("打印服务异常", linked.path("name").asText());
        assertEquals("已解决", linked.path("status_name").asText());
        assertEquals("正大天晴", linked.path("customer_name").asText());

        // 工单删除后 linkedTicket 应为 null（快照已失效）
        jdbc.update("DELETE FROM ticket WHERE uuid = 'tk-support-draft'");
        MvcResult after = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode linkedAfter = mapper.readTree(
                after.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("linkedTicket");
        assertTrue(linkedAfter.isNull() || linkedAfter.isMissingNode(),
                "工单删除后 linkedTicket 应为 null");
    }

    /** 未关联工单的会话 messages 不带 linkedTicket；非参与者访问 draft/link-ticket 均 404（防泄露） */
    @Test
    void 草稿与回填_未关联不带linkedTicket_非参与者404() throws Exception {
        long id = createSession();

        // 未关联工单：messages 的 linkedTicket 为 null
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode linked = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("linkedTicket");
        assertTrue(linked.isNull() || linked.isMissingNode(),
                "未关联工单时 linkedTicket 应为 null");

        // 非参与者：草稿与回填均 404（防泄露）
        mvc.perform(post("/api/support/sessions/" + id + "/draft")
                        .cookie(otherUserCookie()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/link-ticket")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketNumber\":\"384198\"}"))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------
    // M3 统计采集（task 2）：ask 端点透传客户/产品线并随 ask 行落库
    // ------------------------------------------------------------------

    /**
     * 存量会话（customer_name 为 NULL）提问命中环境名与产品线名 → ask 端点把
     * extractCustomer 回退提取的客户与 extractProducts 命中的产品线透传
     * agentService.ask（与提示词组装同一口径），随 ask 行落库：
     * support_ask.customer 非空、support_ask_product 有对应行。
     */
    @Test
    void ask透传客户与产品线并落库() throws Exception {
        ensureYinheEnv();
        // 产品线命中数据：ticket_product 注入一条产品线名（extractProducts 按 listProductNames 匹配）
        jdbc.update("INSERT INTO ticket_product(ticket_uuid, product_name)"
                + " VALUES ('tk-m3-stat', '打印服务')");

        when(ai.isConfigured()).thenReturn(true);
        // mock agentService.ask：按收到的参数走真实 insert，验证 customer/products 落库链路
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString(), any(), any(), any()))
                .thenAnswer(inv -> askStore.insert(inv.getArgument(3, Long.class),
                        inv.getArgument(0, String.class), inv.getArgument(4, String.class),
                        "glm-5.3-flash", inv.getArgument(9, String.class),
                        inv.getArgument(10, List.class)));

        // 照存量数据造会话：不写 customer_name 列（NULL）→ 回退提问文本提取
        jdbc.update("INSERT INTO chat_session(title, created_by, created_at, updated_at,"
                + " kind, owner) VALUES ('存量统计会话', 'tester', 1, 1, 'support', 'tester')");
        Long legacyId = jdbc.queryForObject("SELECT MAX(id) FROM chat_session", Long.class);

        String question = "银河证券的打印服务出问题了";
        MvcResult result = mvc.perform(post("/api/support/sessions/" + legacyId + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true))
                .andReturn();
        long askId = mapper.readTree(result.getResponse()
                .getContentAsString(StandardCharsets.UTF_8)).path("askId").asLong();

        // customer 落库：提问文本命中环境名「银河证券」（boundCustomer 为空回退 extractCustomer）
        Map<String, Object> askRow = askStore.get(askId);
        assertNotNull(askRow, "ask 行应已落库");
        assertEquals("银河证券", askRow.get("customer"), "提取到的客户应落 support_ask.customer");

        // products 落库：support_ask_product 有对应行
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM support_ask_product WHERE ask_id = ? AND product = ?",
                Integer.class, askId, "打印服务");
        assertNotNull(cnt);
        assertTrue(cnt >= 1, "命中产品线应逐行落 support_ask_product");
    }
}
