package org.odyssey.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.service.kb.KbChatService;
import org.odyssey.service.kb.KbParseTaskHandler;
import org.odyssey.service.kb.QdrantClient;
import org.odyssey.store.kb.KbChatMessage;
import org.odyssey.store.kb.KbConversationStore;
import org.odyssey.store.kb.KbDocumentStore;
import org.odyssey.store.kb.KbFolderStore;
import org.odyssey.store.kb.KbMessageStore;
import org.odyssey.store.kb.KbUsageLog;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.servlet.Filter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 知识库问答接口测试（AI 知识库 B2 Task 13）：临时数据目录 + 打桩 chatStream，
 * 覆盖建会话 / 会话列表 / 消息列表（citations 对象数组）/ SSE 流式事件序列 /
 * 未选范围 400 且零模型调用 / 非本人 403 / 反馈回写 / 原始文件下载。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class KbChatControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private KbConversationStore conversationStore;

    @Autowired
    private KbMessageStore messageStore;

    @Autowired
    private KbDocumentStore docStore;

    @Autowired
    private KbFolderStore folderStore;

    /** 打桩：问答编排服务（流式回调由测试注入，不真跑检索与生成模型） */
    @MockBean
    private KbChatService chatService;

    /** 打桩：解析任务与 Qdrant（上下文启动依赖，参照 KnowledgeBaseControllerTest 口径） */
    @MockBean
    private KbParseTaskHandler parseHandler;

    @MockBean
    private QdrantClient qdrant;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void resetMocks() {
        // @MockBean 实例跨用例共享，逐用例复位避免 verify 计数串扰
        reset(chatService, parseHandler, qdrant);
    }

    /** 断连模拟开关（仅断连用例置位，finally 复位；配合 {@link DisconnectFilterConfig} 生效） */
    static volatile boolean disconnectMode = false;

    /**
     * 客户端断连模拟：disconnectMode 且 /ask 请求时包一层「getWriter 即抛 IOException」
     * 的响应包装（真实容器 CoyoteWriter 在连接断开时即如此），验证控制器不回抛、
     * chatStream 正常走完落库链路。嵌套 @TestConfiguration 由 Spring Boot 自动装配。
     */
    @TestConfiguration
    static class DisconnectFilterConfig {

        @Bean
        Filter disconnectFilter() {
            return (req, res, chain) -> {
                HttpServletRequest request = (HttpServletRequest) req;
                if (disconnectMode && request.getRequestURI().endsWith("/ask")) {
                    chain.doFilter(request, new HttpServletResponseWrapper((HttpServletResponse) res) {
                        @Override
                        public java.io.PrintWriter getWriter() throws IOException {
                            throw new IOException("模拟客户端断连");
                        }
                    });
                    return;
                }
                chain.doFilter(req, res);
            };
        }
    }

    // ========== 建会话 ==========

    @Test
    void 建会话返回conversation_id且ALL为合法范围() throws Exception {
        String body = mvc.perform(post("/api/kb/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope_folder_id\":\"ALL\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation_id").value(Matchers.startsWith("conv_")))
                .andExpect(jsonPath("$.title").value(Matchers.nullValue()))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        // 落库口径：归属人 = 当前登录人 tester，scope = ALL（不在此断言列表条数——
        // 测试共享库，其余用例也会为 tester 建会话）
        String convId = mapper.readTree(body).get("conversation_id").asText();
        Map<String, Object> conv = conversationStore.get(convId);
        assertEquals("tester", conv.get("ownerId"));
        assertEquals("ALL", conv.get("scopeFolderId"));
    }

    @Test
    void 建会话未选范围返回400() throws Exception {
        mvc.perform(post("/api/kb/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请先选择知识库文件夹"));

        // 空请求体同口径
        mvc.perform(post("/api/kb/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope_folder_id\":\"  \"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());
    }

    // ========== 会话列表 ==========

    @Test
    void 会话列表返回snake_case字段() throws Exception {
        String convA = createChat("ALL");
        String convB = conversationStore.create("tester", null);

        String body = mvc.perform(get("/api/kb/chats"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        // 测试共享库：不锁列表总条数，只按 id 定位本次两条会话并核对 snake_case 字段
        JsonNode list = mapper.readTree(body);
        assertTrue(list.isArray() && list.size() >= 2);
        JsonNode nodeA = byConversationId(list, convA);
        JsonNode nodeB = byConversationId(list, convB);
        for (JsonNode chat : new JsonNode[]{nodeA, nodeB}) {
            assertTrue(chat.has("conversation_id"));
            assertTrue(chat.has("title"));
            assertTrue(chat.has("scope_folder_id"));
            assertTrue(chat.has("last_ask_at"));
            assertTrue(chat.has("is_pinned"));
            assertTrue(chat.has("created_at"));
        }
        // convA 经接口建（scope=ALL），convB 经 Store 建无 scope → snake 值 null
        assertNull(nodeB.get("scope_folder_id").textValue());
        assertEquals("ALL", nodeA.get("scope_folder_id").textValue());
    }

    /** 会话列表里按 conversation_id 取节点（找不到返回 null 使断言失败） */
    private static JsonNode byConversationId(JsonNode list, String conversationId) {
        for (JsonNode chat : list) {
            if (conversationId.equals(chat.path("conversation_id").asText())) {
                return chat;
            }
        }
        throw new AssertionError("会话列表缺少 " + conversationId);
    }

    // ========== 消息列表 ==========

    @Test
    void 消息列表含citations对象数组() throws Exception {
        String convId = createChat("ALL");
        // citations 元素为 snake_case 键对象（KbChatService.buildCitations 同构）
        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("doc_id", "doc_001");
        citation.put("file_name", "部署手册.pdf");
        citation.put("locator", "第 2 章");
        citation.put("text_snippet", "部署使用 Docker Compose…");
        citation.put("source_kind", "document");
        messageStore.append(convId, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "Odyssey 怎么部署？"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "使用 Docker Compose 部署。",
                        Arrays.asList((Object) citation))));

        mvc.perform(get("/api/kb/chats/" + convId + "/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].message_id").exists())
                .andExpect(jsonPath("$[0].role").value("user"))
                .andExpect(jsonPath("$[0].content").value("Odyssey 怎么部署？"))
                .andExpect(jsonPath("$[0].citations").isArray())
                .andExpect(jsonPath("$[0].citations").isEmpty())
                .andExpect(jsonPath("$[1].role").value("assistant"))
                .andExpect(jsonPath("$[1].citations[0].doc_id").value("doc_001"))
                .andExpect(jsonPath("$[1].citations[0].file_name").value("部署手册.pdf"))
                .andExpect(jsonPath("$[1].citations[0].source_kind").value("document"));
    }

    @Test
    void 非本人会话的消息列表返回403且不存在返回404() throws Exception {
        conversationStore.create("someone_else", "ALL");

        // 非本人：403
        List<Map<String, Object>> others = conversationStore.listByOwner("someone_else");
        mvc.perform(get("/api/kb/chats/" + others.get(0).get("conversationId") + "/messages"))
                .andExpect(status().isForbidden());

        // 不存在：404
        mvc.perform(get("/api/kb/chats/conv_notexist/messages"))
                .andExpect(status().isNotFound());
    }

    // ========== SSE 流式问答 ==========

    @Test
    void 流式问答产出delta逐条citations与done事件序列() throws Exception {
        String convId = createChat("ALL");
        // 打桩 chatStream：两条正文增量 + 引用列表（模拟服务层流式回调契约）
        List<Object> citations = new ArrayList<>();
        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("doc_id", "doc_002");
        citation.put("file_name", "运维手册.md");
        citation.put("locator", "§3");
        citation.put("text_snippet", "重启命令 systemctl restart odyssey");
        citation.put("source_kind", "document");
        citations.add(citation);
        KbUsageLog usage = new KbUsageLog();
        when(chatService.chatStream(any(KbChatService.ChatContext.class), any(Consumer.class)))
                .thenAnswer(inv -> {
                    Consumer<String> onDelta = inv.getArgument(1);
                    onDelta.accept("第一段");
                    onDelta.accept("第二段");
                    return new KbChatService.ChatResult("第一段第二段", citations, usage, "answered");
                });

        String body = mvc.perform(post("/api/kb/chats/" + convId + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Odyssey 怎么重启？\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        // 事件序列：delta 逐条（单行 JSON data）→ citations（数组）→ done
        assertEquals("event: delta\ndata: {\"text\":\"第一段\"}\n\n"
                        + "event: delta\ndata: {\"text\":\"第二段\"}\n\n",
                body.substring(0, body.indexOf("event: citations")));
        assertTrue(body.contains("event: citations\ndata: [{\"doc_id\":\"doc_002\""));
        assertTrue(body.contains("\"file_name\":\"运维手册.md\""));
        assertTrue(body.endsWith("event: done\ndata: {}\n\n"));

        // 打桩入参：提问人/会话/范围/问题（trim 后）逐一对上
        ArgumentCaptor<KbChatService.ChatContext> ctx =
                ArgumentCaptor.forClass(KbChatService.ChatContext.class);
        verify(chatService).chatStream(ctx.capture(), any(Consumer.class));
        assertEquals("tester", ctx.getValue().userId);
        assertEquals(convId, ctx.getValue().conversationId);
        assertEquals("ALL", ctx.getValue().scopeFolderId);
        assertEquals("Odyssey 怎么重启？", ctx.getValue().question);

        // 首轮提问落会话标题（首条提问前 30 字符口径）
        assertEquals("Odyssey 怎么重启？", conversationStore.get(convId).get("title"));
    }

    @Test
    void 客户端断连时问答仍完整走完落库且不再写出事件() throws Exception {
        String convId = createChat("ALL");
        when(chatService.chatStream(any(KbChatService.ChatContext.class), any(Consumer.class)))
                .thenAnswer(inv -> {
                    Consumer<String> onDelta = inv.getArgument(1);
                    onDelta.accept("断连前片段");
                    // 第二个 delta 在断连置位后应被控制器静默丢弃（不再写响应）
                    onDelta.accept("断连后片段");
                    // 正常返回 answered（usage_log/消息落库在真实服务层与流式并行完成）
                    return new KbChatService.ChatResult("断连前片段断连后片段",
                            new ArrayList<>(), new KbUsageLog(), "answered");
                });

        String body;
        disconnectMode = true;
        try {
            body = mvc.perform(post("/api/kb/chats/" + convId + "/ask")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"断连标记提问\"}".getBytes(StandardCharsets.UTF_8)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        } finally {
            disconnectMode = false;
        }

        // 首个 delta 写出即断连：响应体零事件（citations/done/error 均不再尝试写出）
        assertEquals("", body);
        // chatStream 正常完成（断连不回抛异常冲出）——真实服务层的 usage_log/消息
        // 落库因此照常发生（控制器侧以「chatStream 返回后的后处理」为证）
        verify(chatService, times(1)).chatStream(any(), any());
        assertEquals("断连标记提问", conversationStore.get(convId).get("title"));
    }

    @Test
    void 未选范围提问返回400且零模型调用() throws Exception {
        // 直接经 Store 建无 scope 的会话（模拟存量/异常数据），提问必须 400 且不触达模型
        String convId = conversationStore.create("tester", null);

        mvc.perform(post("/api/kb/chats/" + convId + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"任何问题\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请先选择知识库文件夹"));

        verify(chatService, never()).chatStream(any(), any());
    }

    @Test
    void 空问题提问返回400且零模型调用() throws Exception {
        String convId = createChat("ALL");

        mvc.perform(post("/api/kb/chats/" + convId + "/ask")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"   \"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());

        verify(chatService, never()).chatStream(any(), any());
    }

    @Test
    void 非本人会话提问返回403且会话不存在返回404() throws Exception {
        String others = conversationStore.create("someone_else", "ALL");
        Map<String, Object> row = conversationStore.get(others);

        // 非本人：403，且不发起任何模型调用
        mvc.perform(post("/api/kb/chats/" + others + "/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"偷看他人会话\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isForbidden());
        verify(chatService, never()).chatStream(any(), any());

        // 会话不存在：404
        mvc.perform(post("/api/kb/chats/conv_notexist/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"不存在\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isNotFound());

        // 归属判定基于会话 owner，本人会话不受影响
        assertEquals("someone_else", row.get("ownerId"));
    }

    // ========== 反馈回写 ==========

    @Test
    void 反馈回写有用无用与清空() throws Exception {
        String convId = createChat("ALL");
        messageStore.append(convId, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "回答正文")));
        long messageId = ((Number) messageStore.listByConversation(convId)
                .get(0).get("messageId")).longValue();

        // 无用 + 补充说明一并回写
        mvc.perform(post("/api/kb/messages/" + messageId + "/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"feedback\":\"无用\",\"note\":\"答非所问\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message_id").value((int) messageId))
                .andExpect(jsonPath("$.feedback").value("无用"));
        assertEquals("无用", messageStore.listByConversation(convId).get(0).get("feedback"));
        assertEquals("答非所问", messageStore.listByConversation(convId).get(0).get("feedbackNote"));

        // 改为有用
        mvc.perform(post("/api/kb/messages/" + messageId + "/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"feedback\":\"有用\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        assertEquals("有用", messageStore.listByConversation(convId).get(0).get("feedback"));

        // 空反馈 = 清空
        mvc.perform(post("/api/kb/messages/" + messageId + "/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"feedback\":\"\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        assertNull(messageStore.listByConversation(convId).get(0).get("feedback"));

        // 非法取值 400
        mvc.perform(post("/api/kb/messages/" + messageId + "/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"feedback\":\"一般\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());

        // 消息不存在 400
        mvc.perform(post("/api/kb/messages/999999/feedback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"feedback\":\"有用\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());
    }

    // ========== 原始文件下载 ==========

    @Test
    void 原始文件下载pdf走inline其余格式维持attachment() throws Exception {
        String folderId = folderStore.create("下载组", null, "tester");
        String docId = docStore.create(folderId, "手册.pdf", "pdf", 5, "hash-download", "tester");
        byte[] content = "PDF!!".getBytes(StandardCharsets.UTF_8);
        Path docDir = tempDir.resolve("kb").resolve(folderId).resolve(docId);
        Files.createDirectories(docDir);
        Files.write(docDir.resolve("手册.pdf"), content);

        mvc.perform(get("/api/kb/documents/" + docId + "/file"))
                .andExpect(status().isOk())
                .andExpect(content().bytes(content))
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                // PDF 走 inline 内嵌预览（引用点击 #page=N 定位到页码，AC-012-1）
                .andExpect(result -> assertTrue(result.getResponse()
                        .getHeader("Content-Disposition").startsWith("inline")));

        // 中文文件名经 RFC 5987 UTF-8 编码透出
        String disposition = mvc.perform(get("/api/kb/documents/" + docId + "/file"))
                .andReturn().getResponse().getHeader("Content-Disposition");
        assertTrue(disposition.contains("filename*=UTF-8''"));

        // 非 PDF（txt）维持 attachment 下载（夹具须先建目录再写文件，与 pdf 同口径）
        String txtDocId = docStore.create(folderId, "附件.txt", "txt", 3, "hash-download-txt", "tester");
        Path txtDir = tempDir.resolve("kb").resolve(folderId).resolve(txtDocId);
        Files.createDirectories(txtDir);
        Files.write(txtDir.resolve("附件.txt"), "文本".getBytes(StandardCharsets.UTF_8));
        String txtDisposition = mvc.perform(get("/api/kb/documents/" + txtDocId + "/file"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader("Content-Disposition");
        assertTrue(txtDisposition.startsWith("attachment"));
    }

    @Test
    void 原始文件缺失或文档不存在返回404() throws Exception {
        // 记录在、物理文件缺失：404
        String folderId = folderStore.create("缺文件组", null, "tester");
        String docId = docStore.create(folderId, "丢失.txt", "txt", 3, "hash-missing", "tester");
        mvc.perform(get("/api/kb/documents/" + docId + "/file"))
                .andExpect(status().isNotFound());

        // 文档记录不存在：404
        mvc.perform(get("/api/kb/documents/doc_notexist/file"))
                .andExpect(status().isNotFound());
    }

    // ========== 辅助 ==========

    /** 经接口建会话并返回 conversation_id（归属人 = 测试账号 tester） */
    private String createChat(String scope) throws Exception {
        String body = mvc.perform(post("/api/kb/chats")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope_folder_id\":\"" + scope + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body).get("conversation_id").asText();
    }
}
