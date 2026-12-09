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

    /** mark：非法值 400、合法值 200 且落库、他人 askId 404 */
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

        // 他人 askId → 404（防泄露：当前登录 tester，行归属 other）
        mvc.perform(post("/api/support/asks/" + otherAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isNotFound());
    }

    /** mark↔assistant 映射：失败提问（answer 空、无 assistant 消息）不占对齐位置，成功标注不串到失败行 */
    @Test
    void mark映射_失败提问不占assistant位置() throws Exception {
        long id = createSession();
        // 先失败后成功（照生产状态直接造库：失败 ask answer 空、成功 ask 有答案）
        long failedAskId = askStore.insert(id, "tester", "失败提问");
        askStore.update(failedAskId, "", 0, null, 10L, false, "模型返回正文为空");
        long okAskId = askStore.insert(id, "tester", "成功提问");
        askStore.update(okAskId, "成功回答", 0, null, 20L, true, "正常收口");
        chatStore.insertMessage(id, "user", "失败提问", null);
        chatStore.insertMessage(id, "user", "成功提问", null);
        chatStore.insertMessage(id, "assistant", "成功回答", null);

        mvc.perform(post("/api/support/asks/" + okAskId + "/mark")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mark\":\"resolved\"}"))
                .andExpect(status().isOk());

        // assistant 消息的 mark 应取到成功行的 resolved；若失败行参与对齐则会错取 null
        MvcResult messages = mvc.perform(get("/api/support/sessions/" + id + "/messages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = mapper.readTree(
                messages.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("messages");
        JsonNode assistantMark = null;
        for (JsonNode row : rows) {
            if ("assistant".equals(row.path("role").asText())) {
                assistantMark = row.path("mark");
            }
        }
        assertNotNull(assistantMark, "assistant 消息应带 mark 字段");
        assertEquals("resolved", assistantMark.asText(),
                "成功回答的标注不得串到失败行（失败 ask 不参与对齐）");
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
}
