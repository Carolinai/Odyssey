package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.ChatStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.SupportAskStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 智能支持 agent 循环测试（spec-smart-support-m1 Task 5 Step 1）：
 * ①工具轮回填 tool_result（Anthropic 多轮协议）并收口落库 ok=1；
 * ②正文为空/调用异常兜底落库 ok=0 且 note 含失败原因；
 * ③时间预算注入为负数模拟超时 → 工具结果替换为收口提示、连续 2 轮准入后强制收口；
 * ④工具结果超长被截断且含截断提示；
 * ⑤SseHub 回放 seq &gt; sinceSeq 的事件与环形缓冲上限。
 */
@SpringBootTest
class SupportAgentLoopTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    /** 自造 2 个内联 SupportTool 测试 bean */
    @TestConfiguration
    static class TestTools {

        /** 空 object 的 JSON Schema（Java 8，不用 Map.of） */
        private static Map<String, Object> emptyObjectSchema() {
            Map<String, Object> schema = new java.util.LinkedHashMap<>();
            schema.put("type", "object");
            return schema;
        }

        @Bean
        public SupportTool toolA() {
            return new SupportTool() {
                @Override public String name() { return "tool_a"; }
                @Override public String description() { return "测试工具A"; }
                @Override public Map<String, Object> inputSchema() {
                    return emptyObjectSchema();
                }
                @Override public String execute(String user, String credential,
                                                long sessionId, Map<String, Object> args) {
                    return "工具A结果";
                }
            };
        }

        @Bean
        public SupportTool toolB() {
            return new SupportTool() {
                @Override public String name() { return "tool_b"; }
                @Override public String description() { return "测试工具B（返回超长输出）"; }
                @Override public Map<String, Object> inputSchema() {
                    return emptyObjectSchema();
                }
                @Override public String execute(String user, String credential,
                                                long sessionId, Map<String, Object> args) {
                    // 45000 字符超长输出，验证截断
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 45000; i++) {
                        sb.append('x');
                    }
                    return sb.toString();
                }
            };
        }

        /** 慢工具（并发测试用）：睡 200ms，记录执行区间，返回带 idx 的结果 */
        @Bean
        public SupportTool slowTool() {
            return new SupportTool() {
                @Override public String name() { return "slow_tool"; }
                @Override public String description() { return "慢工具（200ms）"; }
                @Override public Map<String, Object> inputSchema() {
                    return emptyObjectSchema();
                }
                @Override public String execute(String user, String credential,
                                                long sessionId, Map<String, Object> args) {
                    long start = System.currentTimeMillis();
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    long end = System.currentTimeMillis();
                    SLOW_TOOL_SPANS.add(new long[]{start, end});
                    Object idx = args == null ? null : args.get("idx");
                    return "结果" + (idx == null ? "" : idx);
                }
            };
        }
    }

    @Autowired
    private SupportAgentService agent;

    @Autowired
    private ChatStore chatStore;

    @Autowired
    private SupportAskStore askStore;

    @Autowired
    private SseHub sseHub;

    @Autowired
    private GlobalConfigStore globalConfigStore;

    @MockBean
    private AiGatewayClient ai;

    private final ObjectMapper mapper = new ObjectMapper();

    /** slow_tool（并发测试用）的执行耗时区间收集 */
    static final List<long[]> SLOW_TOOL_SPANS = java.util.Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    @AfterEach
    void resetBudget() {
        // 时间预算恢复默认、全局配置清空（thinking budget 复位），避免影响其他用例
        SupportAgentService.maxAskDurationMs = 900_000L;
        SupportAgentService.budgetNoticeThresholdMs = 60_000L;
        globalConfigStore.save(new GlobalConfig());
    }

    // ---------- ① 工具轮回填 tool_result 并收口落库 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 工具轮回填tool_result并最终答案落库() throws Exception {
        long sid = chatStore.createSession("tester", "工具轮会话", "support");
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{\"query\":\"状态\"}"))
                .thenReturn(textResp("最终答案：服务正常"));

        long askId = agent.ask("tester", "测试用户", "cred-1", sid, "服务状态如何", null, null);
        Map<String, Object> row = awaitDone(askId);
        assertEquals(1, ((Number) row.get("ok")).intValue(), "最终答案非空应 ok=1");
        assertEquals("最终答案：服务正常", row.get("answer"));

        // 验证第二次 chatRound 收到的 messages 末两条为 assistant(tool_use)/user(tool_result)
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(eq("tester"), anyString(),
                captor.capture(), anyList(), eq(SupportAgentService.MAX_TOKENS));
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        Map<String, Object> last = messages.get(messages.size() - 1);
        assertEquals("user", last.get("role"));
        List<Map<String, Object>> resultBlocks = (List<Map<String, Object>>) last.get("content");
        assertEquals(1, resultBlocks.size());
        assertEquals("tool_result", resultBlocks.get(0).get("type"));
        assertEquals("tu_1", resultBlocks.get(0).get("tool_use_id"));
        assertEquals("工具A结果", resultBlocks.get(0).get("content"), "tool_result 内容=假工具返回值");
        Map<String, Object> prev = messages.get(messages.size() - 2);
        assertEquals("assistant", prev.get("role"));
        List<Map<String, Object>> assistantBlocks = (List<Map<String, Object>>) prev.get("content");
        assertEquals("tool_use", assistantBlocks.get(0).get("type"));
        assertEquals("tu_1", assistantBlocks.get(0).get("id"));

        // chat_message 有 assistant 行
        boolean found = chatStore.messages(sid).stream().anyMatch(m ->
                "assistant".equals(m.get("role")) && "最终答案：服务正常".equals(m.get("content_md")));
        assertTrue(found, "收口答案应落 chat_message");
    }

    // ---------- ② 正文为空 / 调用异常兜底落库 ----------

    /** T12 起控制器先落库本次 user 消息再调 ask：历史不得重复计入本次提问原文 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 历史不重复包含本次提问原文() throws Exception {
        long sid = chatStore.createSession("tester", "历史去重会话", "support");
        // 更早的一轮历史（应正常进入历史窗口）
        chatStore.insertMessage(sid, "user", "旧问题甲", null);
        chatStore.insertMessage(sid, "assistant", "旧回答乙", null);
        // 模拟 T12 控制器流程：先把本次 user 消息落库，再调 ask
        chatStore.insertMessage(sid, "user", "本次提问原文XYZQ", null);

        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("收口"));
        long askId = agent.ask("tester", "测试用户", null, sid, "本次提问原文XYZQ", null, null);
        awaitDone(askId);

        // 首轮 chatRound 的 messages：历史 + 首条 user 消息，提问原文应只出现一次
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(1)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(0);
        int occurrences = 0;
        boolean historyKept = false;
        for (Map<String, Object> m : messages) {
            String text = String.valueOf(m.get("content"));
            if (!"user".equals(m.get("role")) && !"assistant".equals(m.get("role"))) {
                continue;
            }
            if (text.contains("本次提问原文XYZQ")) {
                occurrences++;
            }
            if (text.contains("旧回答乙")) {
                historyKept = true;
            }
        }
        assertEquals(1, occurrences, "本次提问原文在首轮 messages 中应只出现一次（历史不重复计入）");
        assertTrue(historyKept, "更早的历史轮次应正常保留在历史窗口中");
    }

    @Test
    void 正文为空时落库ok0且note含失败原因() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp(""));
        long askId = agent.ask("tester", "测试用户", null, 0, "空回复问题", null, null);

        Map<String, Object> row = awaitDone(askId);
        assertEquals(0, ((Number) row.get("ok")).intValue());
        assertTrue(String.valueOf(row.get("note")).contains("正文为空"), "note 应含失败原因");
    }

    @Test
    void 调用异常时兜底落库且审计与touch同步生效() throws Exception {
        long sid = chatStore.createSession("tester", "异常审计会话", "support");
        // 保证 touch 落点晚于创建时刻（Windows 时钟粒度约 15ms）
        Thread.sleep(30);
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("AI 调用失败：网关超时"));
        long askId = agent.ask("tester", "测试用户", null, sid, "异常问题", null, null);

        Map<String, Object> row = awaitDone(askId);
        assertEquals(0, ((Number) row.get("ok")).intValue());
        assertTrue(String.valueOf(row.get("note")).contains("网关超时"), "note 应含异常消息");

        // touch 生效：异常路径也会推进会话 updated_at
        Map<String, Object> session = chatStore.findSession(sid);
        assertTrue(((Number) session.get("updated_at")).longValue()
                > ((Number) session.get("created_at")).longValue(), "异常路径也应 touch 会话");

        // 审计文件出现该提问行（目标 #sid，描述含异常消息全文）；轮询等待防收尾时序。
        // 注意：测试抛出的异常消息本身是「AI 调用失败：网关超时」，catch 块拼接为
        // 「异常：AI 调用失败：网关超时」，因此断言必须用异常消息全文（前两轮误写成
        // 「异常：网关超时」导致永远匹配不上）。
        Path auditFile = tempDir.resolve("audit").resolve("audit.jsonl");
        assertTrue(Files.exists(auditFile), "审计文件应已生成");
        boolean found = false;
        String matchedLines = "";
        for (int i = 0; i < 50 && !found; i++) {
            List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
            found = lines.stream()
                    .anyMatch(line -> line.contains("\"#" + sid + "\"")
                            && line.contains("智能支持")
                            && line.contains("异常：AI 调用失败：网关超时"));
            // 失败诊断用：收集本会话目标名的行，断言消息里直接可见实际内容
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                if (line.contains("\"#" + sid + "\"")) {
                    sb.append(line).append('\n');
                }
            }
            matchedLines = sb.toString();
            if (!found) {
                Thread.sleep(100);
            }
        }
        assertTrue(found, "审计文件应含本次异常提问的记录行，实际本会话相关行：\n" + matchedLines);
    }

    // ---------- ③ 时间预算到点准入收口 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 预算到点后工具结果替换为收口提示且强制收口() throws Exception {
        SupportAgentService.maxAskDurationMs = -1L; // 注入负数模拟超时
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}"))
                .thenReturn(toolUseResp("tool_a", "tu_2", "{}"));

        long askId = agent.ask("tester", "测试用户", null, 0, "排查超时问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        // 连续 2 轮准入后强制收口：恰好 2 次 chatRound，工具未被真正执行
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        Map<String, Object> last = messages.get(messages.size() - 1);
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) last.get("content");
        assertEquals(SupportAgentService.BUDGET_NOTICE, blocks.get(0).get("content"),
                "第二轮工具结果应为收口提示文本");

        assertEquals(0, ((Number) row.get("ok")).intValue(), "强制收口无正文应 ok=0");
        assertTrue(String.valueOf(row.get("note")).contains("预算"), "note 应记终止原因");
        assertEquals("0", String.valueOf(row.get("tool_calls")), "准入后工具不应真实执行");
    }

    // ---------- ③-b 反问卡片（m2 Task 5）：挂起/作答/预算约束 ----------

    /**
     * 反问挂起等待用户作答：question 事件先发，作答经 answerAsk 投递后，
     * 回填的 tool_result 为「用户回答：&lt;text&gt;」，循环继续并正常收口。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 反问作答回填用户回答且发question事件() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("ask_user_question", "tu_q",
                        "{\"question\":\"请问报错截图里的端口?\"}"))
                .thenReturn(textResp("好的，按 8080 排查"));

        long askId = agent.ask("tester", "测试用户", null, 0, "反问作答问题", null, null);

        // 等待 question 事件出现（agent 已发出反问卡片）
        String topic = String.valueOf(askId);
        Map<String, Object> questionEvent = null;
        for (int i = 0; i < 50 && questionEvent == null; i++) {
            for (Map<String, Object> ev : sseHub.replay(topic, 0)) {
                if ("question".equals(ev.get("type"))) {
                    questionEvent = ev;
                    break;
                }
            }
            if (questionEvent == null) {
                Thread.sleep(100);
            }
        }
        assertNotNull(questionEvent, "应发出 question 事件");
        assertEquals("请问报错截图里的端口?", questionEvent.get("data"));

        // 作答：answerAsk 可能在挂起队列注册前抢先到达（question 事件先于队列注册发出），短暂重试
        boolean answered = false;
        for (int i = 0; i < 50 && !answered; i++) {
            try {
                agent.answerAsk(askId, "8080");
                answered = true;
            } catch (IllegalStateException expected) {
                Thread.sleep(100);
            }
        }
        assertTrue(answered, "作答应成功投递给挂起中的 agent 循环");

        Map<String, Object> row = awaitDone(askId);
        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("好的，按 8080 排查", row.get("answer"));

        // 第二轮 chatRound 的 tool_result 应为「用户回答：8080」
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        List<Map<String, Object>> blocks =
                (List<Map<String, Object>>) messages.get(messages.size() - 1).get("content");
        assertEquals("用户回答：8080", blocks.get(0).get("content"), "tool_result 应为用户回答文本");
    }

    /**
     * 挂起等待计入总预算：注入预算 3s、准入阈值 1s（包级可变常量照 M1 模式）——
     * 反问在剩余约 2.9s 时挂起，有效超时被剩余预算压到 2s，到点按未作答文本返回、
     * 循环继续（不会挂满默认 600s）。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 反问挂起计入总预算剩余预算到点按未作答继续() throws Exception {
        SupportAgentService.maxAskDurationMs = 3000L;
        SupportAgentService.budgetNoticeThresholdMs = 1000L;
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("ask_user_question", "tu_q",
                        "{\"question\":\"请问哪个环境?\"}"))
                .thenReturn(textResp("按已有证据收口"));

        long askId = agent.ask("tester", "测试用户", null, 0, "信息不足问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("按已有证据收口", row.get("answer"));
        // 挂起计入总预算：有效超时被剩余预算压到约 2s，总耗时 ≥ 2s（而非挂满 600s）
        assertTrue(((Number) row.get("elapsed_ms")).longValue() >= 1900,
                "反问挂起应计入总预算，实际 elapsed_ms=" + row.get("elapsed_ms"));
        // 第二轮 chatRound 的 tool_result 应为未作答收口指引
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        List<Map<String, Object>> blocks =
                (List<Map<String, Object>>) messages.get(messages.size() - 1).get("content");
        assertEquals("用户未作答，请用已有证据收口并写明缺少哪些信息",
                blocks.get(0).get("content"), "超时应回填未作答收口指引");
    }

    /** 无挂起时作答：answerAsk 抛 IllegalStateException「当前没有等待中的反问」（端点 400） */
    @Test
    void 无挂起时answerAsk抛当前没有等待中的反问() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> agent.answerAsk(987654321L, "无人等待的答案"));
        assertTrue(ex.getMessage().contains("当前没有等待中的反问"));
    }

    // ---------- ④ 工具结果超长截断 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 工具结果超40000字符被截断() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_b", "tu_9", "{}"))
                .thenReturn(textResp("ok"));

        long askId = agent.ask("tester", "测试用户", null, 0, "超长输出问题", null, null);
        awaitDone(askId);

        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        Map<String, Object> last = messages.get(messages.size() - 1);
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) last.get("content");
        String content = String.valueOf(blocks.get(0).get("content"));
        int expectLen = SupportAgentService.MAX_TOOL_OUTPUT_CHARS
                + SupportAgentService.TRUNCATED_SUFFIX.length();
        assertEquals(expectLen, content.length(), "回填的 tool_result 应被截断到上限并带提示");
        assertTrue(content.endsWith(SupportAgentService.TRUNCATED_SUFFIX), "应含截断提示");
    }

    // ---------- ⑥ 收口正文 max_tokens 截断自动续写 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 收口正文被maxTokens截断时自动续写拼接() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(maxTokensTextResp("第一部分：结论是"))
                .thenReturn(textResp("第二部分：补充说明"));

        long askId = agent.ask("tester", "测试用户", null, 0, "长答案问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        // 两次请求、落库答案为两段拼接、无工具调用副作用
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("第一部分：结论是第二部分：补充说明", row.get("answer"), "答案应为续写后两段拼接");
        assertEquals("0", String.valueOf(row.get("tool_calls")), "收口续写不应产生工具调用");

        // 第二次请求末两条：assistant(已生成部分) / user(续写提示)
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        Map<String, Object> prev = messages.get(messages.size() - 2);
        assertEquals("assistant", prev.get("role"));
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) prev.get("content");
        assertEquals("第一部分：结论是", blocks.get(0).get("text"), "应把已生成文本作为 assistant 回带");
        Map<String, Object> last = messages.get(messages.size() - 1);
        assertEquals("user", last.get("role"));
        assertEquals(SupportAgentService.CONTINUATION_PROMPT, last.get("content"));
    }

    // ---------- ⑦ 防套取告警合并为一条计数式记录 ----------

    @Test
    void 防套取告警在note中只保留一条计数式记录() throws Exception {
        AtomicInteger rounds = new AtomicInteger();
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenAnswer(inv -> rounds.getAndIncrement() < 45
                        ? toolUseResp("tool_a", "tu_" + rounds.get(), "{}")
                        : textResp("完成"));

        long askId = agent.ask("tester", "测试用户", null, 0, "多次工具调用问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("45", String.valueOf(row.get("tool_calls")), "工具应真实执行 45 次");
        String note = String.valueOf(row.get("note"));
        int occurrences = note.split("防套取告警", -1).length - 1;
        assertEquals(1, occurrences, "note 中防套取告警应只出现一次，不重复堆叠");
        assertTrue(note.contains("共调用 45 次"), "应为计数式一条（含最终调用次数）");
    }

    // ---------- ⑧ 思考预算：工具轮启用、收口轮去掉重发 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 工具轮带thinking预算且收口轮无thinking重发() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiThinkingBudget(2048);
        globalConfigStore.save(cfg);
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}"))
                .thenReturn(textResp("带思考的收口"));
        // 收口重发轮不带 thinking，走 5 参通道
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("最终收口"));

        long askId = agent.ask("tester", "测试用户", null, 0, "预算问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        // 两次带 thinking 的请求：第 1 次（产出 tool_use 的工具轮）与第 2 次（工具后续轮）均带预算
        ArgumentCaptor<Map<String, Object>> bodyCaptor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) Map.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(), anyList(), anyList(),
                anyInt(), bodyCaptor.capture());
        for (Map<String, Object> body : bodyCaptor.getAllValues()) {
            Map<String, Object> thinking = (Map<String, Object>) body.get("thinking");
            assertNotNull(thinking, "工具轮请求应带 thinking");
            assertEquals(2048, ((Number) thinking.get("budget_tokens")).intValue());
        }
        // 收口重发轮不启用 thinking
        verify(ai, times(1)).chatRound(anyString(), anyString(), anyList(), anyList(), anyInt());
        assertEquals("最终收口", row.get("answer"), "答案应取无 thinking 重发轮的完整深度收口");
        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("1", String.valueOf(row.get("tool_calls")));
    }

    @Test
    void thinking轮网关异常时回退无thinking重试成功() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiThinkingBudget(2048);
        globalConfigStore.save(cfg);
        // 带 thinking 的请求一律被网关拒绝
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt(),
                argThat(java.util.Objects::nonNull)))
                .thenThrow(new RuntimeException("网关不支持 thinking"));
        // 去掉 thinking 的重试：首轮返回工具调用，之后返回收口
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}"))
                .thenReturn(textResp("重试后的收口"));

        long askId = agent.ask("tester", "测试用户", null, 0, "回退问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue(), "回退后功能不应回退");
        assertEquals("重试后的收口", row.get("answer"));
        // 去掉 thinking 的 5 参通道被走 3 次：工具轮回退 + 收口轮回退 + 收口重发轮
        verify(ai, times(3)).chatRound(anyString(), anyString(), anyList(), anyList(), anyInt());
    }

    // ---------- ⑨ 同轮多工具并发执行 ----------

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 同轮多个tool_use并发执行且结果按序对齐() throws Exception {
        SLOW_TOOL_SPANS.clear();
        JsonNode resp = mapper.readTree("{\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"slow_tool\",\"input\":{\"idx\":1}},"
                + "{\"type\":\"tool_use\",\"id\":\"tu_2\",\"name\":\"slow_tool\",\"input\":{\"idx\":2}},"
                + "{\"type\":\"tool_use\",\"id\":\"tu_3\",\"name\":\"slow_tool\",\"input\":{\"idx\":3}}"
                + "],\"stop_reason\":\"tool_use\"}");
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(resp)
                .thenReturn(textResp("汇总完成"));

        long askId = agent.ask("tester", "测试用户", null, 0, "并发工具问题", null, null);
        Map<String, Object> row = awaitDone(askId);
        assertEquals("3", String.valueOf(row.get("tool_calls")), "3 个工具都应被执行");

        // tool_result 块与 tool_use 按 id 顺序一一对应
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(1);
        List<Map<String, Object>> blocks =
                (List<Map<String, Object>>) messages.get(messages.size() - 1).get("content");
        assertEquals(3, blocks.size());
        assertEquals("tu_1", blocks.get(0).get("tool_use_id"));
        assertEquals("结果1", blocks.get(0).get("content"));
        assertEquals("tu_2", blocks.get(1).get("tool_use_id"));
        assertEquals("结果2", blocks.get(1).get("content"));
        assertEquals("tu_3", blocks.get(2).get("tool_use_id"));
        assertEquals("结果3", blocks.get(2).get("content"));

        // 并发：三个工具各睡 200ms，执行区间跨度 <500ms（串行为 ≥600ms）
        assertEquals(3, SLOW_TOOL_SPANS.size());
        long minStart = Long.MAX_VALUE;
        long maxEnd = 0;
        for (long[] span : SLOW_TOOL_SPANS) {
            minStart = Math.min(minStart, span[0]);
            maxEnd = Math.max(maxEnd, span[1]);
        }
        long span = maxEnd - minStart;
        assertTrue(span < 500, "三个工具应并发执行（串行跨度 ≥600ms），实际跨度 " + span + "ms");
    }

    // ---------- ⑤ SseHub 回放 ----------

    @Test
    @SuppressWarnings("unchecked")
    void sseHub回放sinceSeq之后的事件且缓冲有上限() {
        String topic = "sse-replay-" + System.nanoTime();
        sseHub.publish(topic, "status", "a");    // seq 1
        sseHub.publish(topic, "content", "b");   // seq 2
        sseHub.publish(topic, "done", "c");      // seq 3

        // subscribe(since=1) 回放 seq 2/3
        List<Map<String, Object>> replayed = sseHub.replay(topic, 1L);
        assertEquals(2, replayed.size());
        assertEquals(2L, ((Number) replayed.get(0).get("seq")).longValue());
        assertEquals("content", replayed.get(0).get("type"));
        assertEquals(3L, ((Number) replayed.get(1).get("seq")).longValue());
        assertEquals("done", replayed.get(1).get("type"));

        // 订阅后可继续接收（smoke：不抛异常即通过）
        SseEmitter emitter = sseHub.subscribe(topic, 3L);
        assertNotNull(emitter);
        sseHub.publish(topic, "content", "d");

        // 环形缓冲上限：超过 1000 条时丢最旧，保留最近 1000 条
        String ring = "sse-ring-" + System.nanoTime();
        for (int i = 1; i <= 1002; i++) {
            sseHub.publish(ring, "content", i);
        }
        List<Map<String, Object>> kept = sseHub.replay(ring, 0L);
        assertEquals(1000, kept.size());
        assertEquals(1002L, ((Number) kept.get(kept.size() - 1).get("seq")).longValue());
        assertEquals(3L, ((Number) kept.get(0).get("seq")).longValue(), "最旧的 seq 1/2 应被挤出");
    }

    /** 构造 send 行为可定制的 emitter（仅用于测试注入慢/坏订阅者） */
    private abstract static class StubEmitter extends SseEmitter {
        StubEmitter() { super(SseHub.EMITTER_TIMEOUT_MS); }
        @Override
        public abstract void send(Object object, MediaType mediaType);
    }

    @Test
    void 发送异常的订阅者被移除且后续publish正常() {
        String topic = "sse-bad-" + System.nanoTime();
        SseEmitter bad = new StubEmitter() {
            @Override
            public void send(Object object, MediaType mediaType) {
                throw new RuntimeException("坏订阅者断开");
            }
        };
        assertEquals(1, sseHub.register(topic, bad));

        // 发送失败：不抛出、订阅者被移除（防泄漏）
        sseHub.publish(topic, "status", "x");
        assertEquals(0, sseHub.subscriberCount(topic), "发送失败的订阅者应被移除");

        // 后续 publish 正常（缓冲照常累积）
        sseHub.publish(topic, "content", "y");
        assertEquals(2, sseHub.replay(topic, 0L).size());
    }

    @Test
    void 慢订阅者的send不阻塞同一bus的其他publish() throws Exception {
        String topic = "sse-slow-" + System.nanoTime();
        CountDownLatch inSend = new CountDownLatch(1);
        AtomicInteger sends = new AtomicInteger();
        SseEmitter slow = new StubEmitter() {
            @Override
            public void send(Object object, MediaType mediaType) {
                // 仅第一次 send 阻塞 400ms，验证锁外发送：此时 per-bus 锁已释放
                if (sends.incrementAndGet() == 1) {
                    inSend.countDown();
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        sseHub.register(topic, slow);

        Thread publisher = new Thread(() -> sseHub.publish(topic, "content", "slow"));
        publisher.start();
        assertTrue(inSend.await(2, TimeUnit.SECONDS), "慢订阅者应已进入 send（per-bus 锁已释放）");

        long t0 = System.currentTimeMillis();
        sseHub.publish(topic, "content", "quick");
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 250,
                "publish 不应被慢订阅者的 send 阻塞（锁外发送），实际耗时 " + elapsed + "ms");
        publisher.join(2000);
    }

    // ---------- 辅助 ----------

    /** 构造含单个 tool_use 块的 chatRound 响应 */
    private JsonNode toolUseResp(String toolName, String id, String inputJson) throws Exception {
        return mapper.readTree("{\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id
                + "\",\"name\":\"" + toolName + "\",\"input\":" + inputJson
                + "}],\"stop_reason\":\"tool_use\"}");
    }

    /** 构造纯 text 块的 chatRound 响应 */
    private JsonNode textResp(String text) throws Exception {
        return mapper.readTree("{\"content\":[{\"type\":\"text\",\"text\":\"" + text
                + "\"}],\"stop_reason\":\"end_turn\"}");
    }

    /** 构造纯 text 块但 stop_reason=max_tokens 的响应（模拟正文被截断） */
    private JsonNode maxTokensTextResp(String text) throws Exception {
        return mapper.readTree("{\"content\":[{\"type\":\"text\",\"text\":\"" + text
                + "\"}],\"stop_reason\":\"max_tokens\"}");
    }

    /** 轮询等待循环结束落库（pending 行 answer 为 null，update 后非 null） */
    private Map<String, Object> awaitDone(long askId) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Map<String, Object> row = askStore.get(askId);
            if (row != null && row.get("answer") != null) {
                return row;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("ask=" + askId + " 未在 10s 内落库");
    }
}
