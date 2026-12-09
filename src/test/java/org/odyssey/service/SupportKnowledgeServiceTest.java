package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.odyssey.store.ChatStore;
import org.odyssey.store.SupportKnowledgeStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 问答知识沉淀测试（智能支持 m2 T3）：
 * resolve 联动 AI 提炼落库（三段结构/source=session）、空正文守卫不阻断 resolve、
 * 重复 resolve 防重复提炼、手动增编 2000 字校验、list(q) 检索、编辑与删除。
 * AiGatewayClient @MockBean（AI 调用不打真实网关）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class SupportKnowledgeServiceTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ChatStore chatStore;

    @Autowired
    private SupportKnowledgeStore knowledgeStore;

    @Autowired
    private SupportKnowledgeService knowledgeService;

    @MockBean
    private AiGatewayClient ai;

    private final ObjectMapper mapper = new ObjectMapper();

    /** AI 提炼正文（三段结构样例） */
    private static final String KNOWLEDGE_MD = "## 问题现象\n生产环境服务启动失败，日志报 OOM。\n"
            + "## 原因分析\nJVM 堆内存配置过小，大促流量下堆耗尽。\n"
            + "## 解决方式\n调大 -Xmx 至 4g 并重启，同时加上堆内存告警。";

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 建一个带一问一答消息的支持会话，返回会话 id */
    private long sessionWithMessages() {
        long id = chatStore.createSession("tester", "服务起不来排查", "support");
        chatStore.insertMessage(id, "user", "生产环境服务起不来，报 OOM", null);
        chatStore.insertMessage(id, "assistant",
                "排查结论：堆内存不足导致 OOM，调大 -Xmx 后恢复", null, null, 0L);
        return id;
    }

    /** 打桩 AI 提炼成功（三段正文 + 空摘要模型覆盖请求体） */
    private void stubAiOk() {
        when(ai.chat(anyString(), anyString(), anyString(), anyList(), anyInt(), anyMap()))
                .thenReturn(KNOWLEDGE_MD);
        when(ai.summaryModelBody()).thenReturn(new HashMap<String, Object>());
    }

    /** 手动新增一条知识条目，返回 id */
    private long createManual(String title, String contentMd) throws Exception {
        MvcResult result = mvc.perform(post("/api/support/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\",\"contentMd\":\"" + contentMd + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("id").asLong();
    }

    /** Java 8 无 String.repeat：重复字符 n 次 */
    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /** 用例①：resolve 联动提炼成功——落库三段结构、source=session、标题取首问截 30 字 */
    @Test
    void resolve联动提炼成功落库三段结构() throws Exception {
        long id = sessionWithMessages();
        stubAiOk();

        MvcResult result = mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("resolved"))
                .andExpect(jsonPath("$.knowledgeId").exists())
                .andReturn();
        long knowledgeId = mapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("knowledgeId").asLong();
        assertTrue(knowledgeId > 0, "resolve 成功响应应附 knowledgeId");

        // 落库校验：三段结构 / source=session / created_by=触发人
        Map<String, Object> row = knowledgeStore.get(knowledgeId);
        assertNotNull(row, "知识条目应已落库");
        assertEquals("session", row.get("source"));
        assertEquals("tester", row.get("created_by"));
        assertEquals(id, ((Number) row.get("session_id")).longValue(), "应关联来源会话");
        String content = String.valueOf(row.get("content_md"));
        assertTrue(content.contains("## 问题现象"), "应含问题现象段");
        assertTrue(content.contains("## 原因分析"), "应含原因分析段");
        assertTrue(content.contains("## 解决方式"), "应含解决方式段");
        assertEquals("生产环境服务起不来，报 OOM", row.get("title"), "标题应取首问（未超 30 字不截断）");

        // 语料校验：系统提示词为三段式要求，语料含提问与结论
        org.mockito.ArgumentCaptor<String> sysCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> corpusCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ai).chat(eq("tester"), sysCaptor.capture(), corpusCaptor.capture(),
                anyList(), eq(2048), anyMap());
        assertTrue(sysCaptor.getValue().contains("## 问题现象"), "系统提示词应要求三段结构");
        assertTrue(corpusCaptor.getValue().contains("【提问】生产环境服务起不来"), "语料应含提问");
        assertTrue(corpusCaptor.getValue().contains("【结论】排查结论"), "语料应含结论");
    }

    /** 用例②：AI 空正文（思考失控）——resolve 仍成功（200 + resolved），附 knowledgeError，不落库 */
    @Test
    void 空正文抛IllegalState但resolve不阻断() throws Exception {
        long id = sessionWithMessages();
        // 空白正文：mock 默认返回 null 也等价，这里显式打桩空白串
        when(ai.chat(anyString(), anyString(), anyString(), anyList(), anyInt(), anyMap()))
                .thenReturn("   ");
        when(ai.summaryModelBody()).thenReturn(new HashMap<String, Object>());

        mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("resolved"))
                .andExpect(jsonPath("$.knowledgeError").exists());

        // 未落任何 AI 提炼条目
        assertTrue(knowledgeStore.listBySession(id, "session").isEmpty(),
                "提炼失败不应落知识条目");
    }

    /**
     * 用例③（优化轮改写）：resolved 为终态——owner 第二次 resolve → 400「会话已解决」，
     * 端点层面天然不会重复提炼；服务层防重复提炼守卫保留：resolved 会话再触发 distill
     * 直接返回既有条目（同一 knowledgeId），AI 全程只调一次。
     */
    @Test
    void 重复resolve不重复提炼() throws Exception {
        long id = sessionWithMessages();
        stubAiOk();

        // 第一次 resolve（owner=tester 即归属人）→ 200 + knowledgeId
        MvcResult first = mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.knowledgeId").exists())
                .andReturn();
        long firstId = mapper.readTree(
                first.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("knowledgeId").asLong();

        // 第二次 resolve → 400 终态拦截（优化轮状态机：resolved 不可再标记解决）
        mvc.perform(post("/api/support/sessions/" + id + "/resolve"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("会话已解决"));

        // 防重复提炼守卫保留（服务层直调验证）：再触发 distill 仍返回同一条既有条目
        Map<String, Object> again = knowledgeService.distill("tester", id);
        assertEquals(firstId, ((Number) again.get("id")).longValue(),
                "防重复守卫应返回既有知识条目（同一 knowledgeId）");
        // 全库该会话只有一条 session 来源条目；AI 提炼只调了一次
        assertEquals(1, knowledgeStore.listBySession(id, "session").size());
        verify(ai, times(1)).chat(anyString(), anyString(), anyString(), anyList(), anyInt(), anyMap());
    }

    /** 用例④：手动增编字数校验——2001 字 400、恰好 2000 字 200；空内容 400 */
    @Test
    void 手动增编2000字超限400() throws Exception {
        // 2001 字 → 400
        mvc.perform(post("/api/support/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contentMd\":\"" + repeat('知', 2001) + "\"}"))
                .andExpect(status().isBadRequest());
        // 恰好 2000 字 → 200（title 缺省取首行截 30 字）
        mvc.perform(post("/api/support/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contentMd\":\"" + repeat('知', 2000) + "\"}"))
                .andExpect(status().isOk());
        // 空内容 → 400
        mvc.perform(post("/api/support/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contentMd\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // title 缺省取首行：两行正文取第一行
        MvcResult result = mvc.perform(post("/api/support/knowledge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contentMd\":\"堆内存不足排查\\n第二行内容\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals("堆内存不足排查", mapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("title").asText(), "title 缺省应取正文首行");
    }

    /** 用例⑤：list(q) 检索——命中 title 或 content_md；q 缺省全量；未命中为空 */
    @Test
    void list检索命中() throws Exception {
        createManual("OOM排查手册", "服务 OOM 时先看堆转储，再用 MAT 分析。");
        createManual("专线抖动排查", "专线抖动先查运营商链路再查防火墙会话。");

        // 命中 title
        MvcResult byTitle = mvc.perform(get("/api/support/knowledge").param("q", "OOM"))
                .andExpect(status().isOk())
                .andReturn();
        String titleBody = byTitle.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(titleBody.contains("OOM排查手册"), "q 命中 title 应返回该条目");
        assertFalse(titleBody.contains("专线抖动排查"), "不命中的条目不应返回");

        // 命中 content_md
        MvcResult byContent = mvc.perform(get("/api/support/knowledge").param("q", "MAT"))
                .andExpect(status().isOk())
                .andReturn();
        String contentBody = byContent.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(contentBody.contains("OOM排查手册"), "q 命中 content_md 应返回该条目");

        // 未命中 → items 为空
        MvcResult none = mvc.perform(get("/api/support/knowledge").param("q", "不存在关键词xyz"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(0, mapper.readTree(
                none.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("items").size(), "未命中检索应返回空列表");

        // q 缺省 → 全量（至少包含刚建的两条）
        MvcResult all = mvc.perform(get("/api/support/knowledge"))
                .andExpect(status().isOk())
                .andReturn();
        String allBody = all.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(allBody.contains("OOM排查手册") && allBody.contains("专线抖动排查"),
                "q 缺省应返回全量列表");
    }

    /** 用例⑥：手动条目编辑与删除——update 生效、delete 生效、不存在 404、审计可查 */
    @Test
    void 手动条目编辑与删除() throws Exception {
        long id = createManual("原标题", "原内容");

        // 编辑：标题与正文都更新
        mvc.perform(put("/api/support/knowledge/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"新标题\",\"contentMd\":\"新内容\"}"))
                .andExpect(status().isOk());
        Map<String, Object> row = knowledgeStore.get(id);
        assertEquals("新标题", row.get("title"));
        assertEquals("新内容", row.get("content_md"));
        assertEquals("manual", row.get("source"), "编辑不应改变来源");

        // 编辑超限 → 400；不存在的条目 → 404
        mvc.perform(put("/api/support/knowledge/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contentMd\":\"" + repeat('知', 2001) + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/support/knowledge/999999")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"x\"}"))
                .andExpect(status().isNotFound());

        // 删除生效；再删/再编辑 → 404
        mvc.perform(delete("/api/support/knowledge/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        assertNull(knowledgeStore.get(id), "删除后条目不应存在");
        mvc.perform(delete("/api/support/knowledge/" + id))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/support/knowledge/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"x\"}"))
                .andExpect(status().isNotFound());
    }
}
