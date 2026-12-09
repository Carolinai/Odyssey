package org.odyssey.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.model.Environment;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.AuthService;
import org.odyssey.service.SseHub;
import org.odyssey.service.SupportAgentService;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.SessionStore;
import org.odyssey.store.SupportAskStore;
import org.odyssey.store.SupportPlaybookStore;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 智能支持接口测试（spec-smart-support-m1 Task 12）：
 * 会话 kind 隔离、提问落库与 agent 交接、AI 未配置拦截、mark 三档校验与越权 404、
 * 他人会话/提问防泄露、SSE 事件流回放。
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
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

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

    /** 新建支持会话，返回 id */
    private long createSession() throws Exception {
        MvcResult result = mvc.perform(post("/api/support/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"排查会话\"}"))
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

    /** 构造「第三人」的登录 Cookie（并发认领/越权用，与 other 不同账号） */
    private Cookie thirdUserCookie() {
        String token = sessionStore.create("third", "第三人", "third-token");
        return new Cookie(AuthService.TOKEN_COOKIE, token);
    }

    /** 新建支持会话并转研发（escalated 待认领态），返回会话 id */
    private long escalatedSession() throws Exception {
        long id = createSession();
        mvc.perform(post("/api/support/sessions/" + id + "/escalate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("escalated"));
        return id;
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
                any(), any(), anyString())).thenReturn(555L);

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
                eq(question), any(), manifestCaptor.capture(), anyString());
        String manifest = manifestCaptor.getValue();
        assertNotNull(manifest);
        assertTrue(manifest.contains("note.txt"), "附件清单应含附件文件名");
        assertTrue(manifest.contains(uuid), "附件清单应含附件目录路径（read_attachment 可读）");
    }

    /** mark：非法值 400、合法值 200 且落库、会话参与人可标注（m2 双角色）、非参与人 404 */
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

        // m2 双角色：同会话内他人提问（认领人协作场景），会话参与人（tester 为创建人）也可标注 → 200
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
                        .content("{\"title\":\"他人会话\"}"))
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

    /** 提问含客户别名：系统提示词应注入客户主键名（SupportPrompts 按 scope_key 精确匹配） */
    @Test
    void 提问含别名时系统提示词注入客户主键名() throws Exception {
        // 造一个含别名的客户环境（照 EnvironmentToolTest 方式直接走 EnvironmentStore），
        // 并造一条该客户的 env 套路行（否则客户段不注入，无法断言主键名出现）
        if (!environmentStore.exists("银河证券")) {
            Environment env = new Environment();
            env.setName("银河证券");
            env.setAlias(new ArrayList<>(Arrays.asList("银河")));
            environmentStore.create(env);
        }
        playbookStore.upsert("env", "银河证券", "银河证券专线排查：先查专线状态。", "tester");

        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString())).thenReturn(556L);

        long id = createSession();
        String question = "银河那边生产环境部署卡住了";
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"" + question + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));

        org.mockito.ArgumentCaptor<String> promptCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agentService).ask(eq("tester"), eq("测试用户"), eq("test-token"), eq(id),
                eq(question), any(), any(), promptCaptor.capture());
        String prompt = promptCaptor.getValue();
        assertTrue(prompt.contains("银河证券"), "别名命中应向系统提示词注入客户主键名，实际：" + prompt);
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
                any(), any(), anyString())).thenReturn(557L);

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
                eq(question), blocksCaptor.capture(), manifestCaptor.capture(), anyString());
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
     * 反问作答端点（M2 Task 5）：本人作答 200 且发 question_answered 事件；空回答 400；
     * 无挂起（Service 抛 IllegalStateException）400；他人 askId 404 防泄露。
     */
    @Test
    void answer端点_作答200_无挂起400_他人404() throws Exception {
        long id = createSession();
        long ownAskId = askStore.insert(id, "tester", "我的反问提问");
        long otherAskId = askStore.insert(id, "other", "别人的提问");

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

        // 他人 askId → 404（防泄露：当前登录 tester，行归属 other；越权在 answerAsk 之前拦截）
        mvc.perform(post("/api/support/asks/" + otherAskId + "/answer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"越权作答\"}"))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------
    // M2 状态机与双角色（Review Focus 1/2）
    // ------------------------------------------------------------------

    /**
     * 状态机全链路（Review Focus 1/2 主干）：escalate → 待认领池可见 → claim → claimed_by 可续聊
     * → resolve。认领人（非创建人）全链路均可操作。
     */
    @Test
    void 状态机全链路_转研发认领续聊解决() throws Exception {
        long id = escalatedSession();

        // 待认领池包含该会话，且透出 status/created_by 字段（照会话列表形态，不泄露无关字段）
        MvcResult pool = mvc.perform(get("/api/support/claim-pool"))
                .andExpect(status().isOk())
                .andReturn();
        String poolBody = pool.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(poolBody.contains("\"id\":" + id), "待认领池应包含 escalated 会话");
        assertTrue(poolBody.contains("\"status\":\"escalated\""), "池内会话应带 status 字段");
        assertTrue(poolBody.contains("\"created_by\":\"tester\""), "池内会话应带 created_by 字段");

        // 非创建人认领成功
        mvc.perform(post("/api/support/sessions/" + id + "/claim")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("claimed"));

        // 认领后从池中消失（状态已变 claimed）
        MvcResult poolAfter = mvc.perform(get("/api/support/claim-pool"))
                .andExpect(status().isOk())
                .andReturn();
        assertFalse(poolAfter.getResponse().getContentAsString(StandardCharsets.UTF_8)
                .contains("\"id\":" + id), "已认领会话不应再出现在待认领池");

        // claimed_by 可续聊（ask）与读消息（双角色发言权）
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString())).thenReturn(778L);
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(otherUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"认领人补充信息\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
        mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk());

        // 认领人可标记解决（owner 或 claimed_by 均可 resolve）
        mvc.perform(post("/api/support/sessions/" + id + "/resolve")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("resolved"));
        assertEquals("resolved", chatStore.findSession(id).get("status"));
        assertEquals("other", chatStore.findSession(id).get("claimed_by"));
    }

    /** 并发认领（Review Focus 1）：状态机原子条件保证只有一个认领人成功，其余 409 */
    @Test
    void 并发认领_只有一人成功() throws Exception {
        long id = escalatedSession();

        // 第一人认领成功（200）
        mvc.perform(post("/api/support/sessions/" + id + "/claim")
                        .cookie(otherUserCookie()))
                .andExpect(status().isOk());
        // 第二人紧随其后认领同一会话（状态已不是 escalated）→ 409 已被他人认领
        mvc.perform(post("/api/support/sessions/" + id + "/claim")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isConflict());

        // open 态直接认领同样 409（原子 UPDATE 条件不命中）
        long openId = createSession();
        mvc.perform(post("/api/support/sessions/" + openId + "/claim")
                        .cookie(otherUserCookie()))
                .andExpect(status().isConflict());

        // owner 认领自己的会话 → 400
        mvc.perform(post("/api/support/sessions/" + openId + "/claim"))
                .andExpect(status().isBadRequest());
    }

    /** 双角色越权（Review Focus 2）：非 owner 不能 escalate；escalated 态第三人不能发言/读/传附件/resolve */
    @Test
    void 双角色越权_escalate仅owner_第三人发言404() throws Exception {
        long id = createSession();

        // 非 owner 不能转研发 → 400
        mvc.perform(post("/api/support/sessions/" + id + "/escalate")
                        .cookie(otherUserCookie()))
                .andExpect(status().isBadRequest());

        // owner 转研发成功；重复 escalate（状态已不是 open）→ 400
        mvc.perform(post("/api/support/sessions/" + id + "/escalate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("escalated"));
        mvc.perform(post("/api/support/sessions/" + id + "/escalate"))
                .andExpect(status().isBadRequest());

        // escalated 态第三人（非创建人、未认领）：发言/读消息/传附件/标记解决全部 404（防泄露）
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .cookie(thirdUserCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"第三人的提问\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/support/sessions/" + id + "/messages")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isNotFound());
        mvc.perform(multipart("/api/support/sessions/" + id + "/attachments")
                        .file(new MockMultipartFile("file", "intruder.txt", "text/plain",
                                "x".getBytes(StandardCharsets.UTF_8)))
                        .cookie(thirdUserCookie()))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/support/sessions/" + id + "/resolve")
                        .cookie(thirdUserCookie()))
                .andExpect(status().isNotFound());

        // escalated 态 owner（创建人）仍可发言喂料
        when(ai.isConfigured()).thenReturn(true);
        when(agentService.ask(anyString(), anyString(), any(), anyLong(), anyString(),
                any(), any(), anyString())).thenReturn(779L);
        mvc.perform(post("/api/support/sessions/" + id + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"owner 补充日志\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asked").value(true));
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
}
