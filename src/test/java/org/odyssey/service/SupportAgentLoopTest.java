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
import org.odyssey.store.SupportEvidenceStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    private SupportEvidenceStore evidenceStore;

    @Autowired
    private SseHub sseHub;

    @Autowired
    private GlobalConfigStore globalConfigStore;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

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

    // ---------- ⑩ 中断机制 + 中间证据缓存（优化轮 Task 3） ----------

    /**
     * 中断立即收口落库（优化轮 Task 3）：反问挂起等待中收到 cancel → 挂起经哨兵立即唤醒
     * （不等超时/作答），循环下一检查点停止派发工具并收口——assistant 消息为固定中断文案、
     * ok=0 note=用户中断、中断后不再有第二轮 chatRound、中间证据（含已执行工具轨迹）落
     * ask_evidence 缓存。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 用户中断后立即收口落库并缓存中间证据() throws Exception {
        long sid = chatStore.createSession("tester", "中断会话", "support");
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("ask_user_question", "tu_q",
                        "{\"question\":\"需要哪个环境的日志?\"}"));

        long askId = agent.ask("tester", "测试用户", null, sid, "排查中断问题", null, null);
        // 等待反问卡片发出（挂起队列已注册、poll 已阻塞），再请求中断
        String topic = String.valueOf(askId);
        boolean questioned = false;
        for (int i = 0; i < 50 && !questioned; i++) {
            for (Map<String, Object> ev : sseHub.replay(topic, 0)) {
                if ("question".equals(ev.get("type"))) {
                    questioned = true;
                    break;
                }
            }
            if (!questioned) {
                Thread.sleep(100);
            }
        }
        assertTrue(questioned, "应先进入反问挂起再中断");
        agent.cancelAsk(askId);

        Map<String, Object> row = awaitDone(askId);
        // 中断收口：ok=0、固定文案、note=用户中断
        assertEquals(0, ((Number) row.get("ok")).intValue(), "中断收口应 ok=0");
        assertEquals(SupportAgentService.INTERRUPTED_MESSAGE, row.get("answer"),
                "answer 应为固定中断文案");
        assertTrue(String.valueOf(row.get("note")).contains("用户中断"), "note 应记用户中断");

        // 工具不再派发：中断后不再有第二轮 chatRound（模型不再被调用）
        verify(ai, times(1)).chatRound(anyString(), anyString(), anyList(), anyList(), anyInt());

        // assistant 中断文案落 chat_message（带 askId 关联）
        boolean found = chatStore.messages(sid).stream().anyMatch(m ->
                "assistant".equals(m.get("role"))
                        && SupportAgentService.INTERRUPTED_MESSAGE.equals(m.get("content_md")));
        assertTrue(found, "中断文案应落 chat_message");

        // 中间证据缓存落库：含已执行工具轨迹（本轮挂起前的反问工具记录）
        Map<String, Object> evidence = evidenceStore.listLatest(sid);
        assertNotNull(evidence, "中断应缓存中间证据");
        String md = String.valueOf(evidence.get("content_md"));
        assertTrue(md.contains("ask_user_question"), "证据应含已执行工具轨迹，实际：" + md);
    }

    /**
     * 缓存注入（优化轮 Task 3）：会话存在未过期中断证据时，续问的首轮 messages 里
     * 首条 user 消息尾段应含注入段与证据内容（工具轨迹摘要）。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 中断缓存注入续问首轮messages() throws Exception {
        long sid = chatStore.createSession("tester", "续问注入会话", "support");
        // 直接造一条未过期的中断证据（含工具轨迹摘要）
        evidenceStore.create(sid, "已执行工具 2 次：\n- tool_a 输入 {}，返回 100 字\n"
                + "- tool_b 输入 {}，返回 200 字");

        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("参考中间记录后的结论"));
        long askId = agent.ask("tester", "测试用户", null, sid, "继续排查", null, null);
        Map<String, Object> row = awaitDone(askId);
        assertEquals(1, ((Number) row.get("ok")).intValue());

        // 首轮（也是唯一一轮）chatRound 的首条 user 消息应含注入段
        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(1)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(0);
        Map<String, Object> last = messages.get(messages.size() - 1);
        assertEquals("user", last.get("role"), "注入段应拼在首条 user 消息（末条即本次提问）");
        String content = String.valueOf(last.get("content"));
        assertTrue(content.contains("上次中断的排查中间记录"), "应含注入段头，实际：" + content);
        assertTrue(content.contains("tool_a"), "应含证据里的工具轨迹");
        assertTrue(content.startsWith("继续排查"), "本次提问原文应在消息开头");
    }

    /** 收口成功后删除该会话的中断证据缓存（Q4：无感知续用后即清理） */
    @Test
    void 收口成功后删除该会话中断缓存() throws Exception {
        long sid = chatStore.createSession("tester", "缓存清理会话", "support");
        evidenceStore.create(sid, "旧的中间记录");
        assertNotNull(evidenceStore.listLatest(sid), "前置：缓存应存在");

        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("排查完成"));
        long askId = agent.ask("tester", "测试用户", null, sid, "再来一次", null, null);
        Map<String, Object> row = awaitDone(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue(), "本次收口应成功");
        assertNull(evidenceStore.listLatest(sid), "收口成功后应删除该会话的缓存");
    }

    // ---------- ⑪ per-ask 模型切换（优化轮 Task 4） ----------

    /**
     * 传指定模型：support_ask 落本次实际使用的模型名，且每轮 chatRound（工具轮 + 收口轮）
     * 的 extraBody 都带 {"model": 覆盖值}（与 thinking 合并同一 map，未配 thinking 预算时
     * extraBody 仅含 model）。
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 传入模型覆盖每轮chatRound请求体并落库() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}"))
                .thenReturn(textResp("覆盖模型收口"));
        long askId = agent.ask("tester", "测试用户", null, 0, "切换模型问题", null, null,
                null, "deepseek-v4.1-flash");
        Map<String, Object> row = awaitDone(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("deepseek-v4.1-flash", row.get("model"), "support_ask 应落本次实际使用的模型名");

        // 工具轮与收口轮（两次调用）的 extraBody 均带 model 覆盖
        ArgumentCaptor<Map<String, Object>> bodyCaptor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) Map.class);
        verify(ai, times(2)).chatRound(anyString(), anyString(), anyList(), anyList(),
                anyInt(), bodyCaptor.capture());
        for (Map<String, Object> body : bodyCaptor.getAllValues()) {
            assertEquals("deepseek-v4.1-flash", body.get("model"),
                    "每轮请求体都应以覆盖模型调用，实际：" + body);
        }
    }

    /** 不传模型：走 5 参通道（无 extraBody 覆盖，body.model 由网关客户端按全局配置填写），落库全局主模型名 */
    @Test
    void 不传模型走全局并落库全局模型名() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiModel("glm-5.3-flash");
        globalConfigStore.save(cfg);
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("全局模型收口"));
        long askId = agent.ask("tester", "测试用户", null, 0, "默认模型问题", null, null);
        Map<String, Object> row = awaitDone(askId);

        assertEquals("glm-5.3-flash", row.get("model"), "缺省应落库全局主模型名");
        verify(ai, times(1)).chatRound(anyString(), anyString(), anyList(), anyList(), anyInt());
        verify(ai, times(0)).chatRound(anyString(), anyString(), anyList(), anyList(),
                anyInt(), any());
    }

    /** 中断证据 TTL 过期（created_at 超 24h）：续问首条 user 消息不含注入段（T3 审查遗留补测） */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 中断证据过期后续问不注入() throws Exception {
        long sid = chatStore.createSession("tester", "证据过期会话", "support");
        evidenceStore.create(sid, "过期的中间记录XYZQ");
        // JDBC 把 created_at 回拨到 24h TTL 之外，模拟过期缓存
        jdbc.update("UPDATE ask_evidence SET created_at = ? WHERE session_id = ?",
                System.currentTimeMillis() - SupportAgentService.EVIDENCE_TTL_MS - 60_000L, sid);

        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(textResp("过期后收口"));
        long askId = agent.ask("tester", "测试用户", null, sid, "过期后继续排查XYZQ", null, null);
        Map<String, Object> row = awaitDone(askId);
        assertEquals(1, ((Number) row.get("ok")).intValue());

        ArgumentCaptor<List<Map<String, Object>>> captor =
                (ArgumentCaptor) ArgumentCaptor.forClass((Class) List.class);
        verify(ai, times(1)).chatRound(anyString(), anyString(),
                captor.capture(), anyList(), anyInt());
        List<Map<String, Object>> messages = captor.getAllValues().get(0);
        Map<String, Object> last = messages.get(messages.size() - 1);
        String content = String.valueOf(last.get("content"));
        assertFalse(content.contains("上次中断的排查中间记录"), "过期证据不应注入注入段头，实际：" + content);
        assertFalse(content.contains("过期的中间记录XYZQ"), "过期证据内容不应进入 messages");
        assertTrue(content.contains("过期后继续排查XYZQ"), "本次提问原文应完整保留");
    }

    // ---------- ⑫ M3 统计采集：token/轮次落库（智能支持 m3 task 2） ----------

    /**
     * 循环用量统计落库：ai_rounds=收到网关正常响应的请求次数（工具轮+收口轮），
     * input/output_tokens 为各轮 usage 节点累加；model 照旧由 insert 落库。
     */
    @Test
    void 循环回填token轮次与模型() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiModel("glm-5.3-flash");
        globalConfigStore.save(cfg);
        // fake 响应：第一轮 tool_use（usage 100/50），第二轮收口 text（usage 200/80）
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}", 100, 50))
                .thenReturn(textResp("统计收口", 200, 80));
        long askId = agent.ask("tester", "测试用户", null, 0, "统计采集问题", null, null,
                null, null, null, null);
        Map<String, Object> row = awaitUsage(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals(2, ((Number) row.get("ai_rounds")).intValue(), "工具轮+收口轮=2 次正常响应");
        assertEquals(0, ((Number) row.get("ai_failed")).intValue());
        assertEquals(300L, ((Number) row.get("input_tokens")).longValue(), "两轮 input_tokens 累加");
        assertEquals(130L, ((Number) row.get("output_tokens")).longValue(), "两轮 output_tokens 累加");
        assertEquals("glm-5.3-flash", row.get("model"), "model 照旧由 insert 落库");
    }

    /**
     * 续写轮/收口轮多轮累加（M3 终审补测）：工具轮（usage 100/50）→ 正文被 max_tokens
     * 截断触发续写轮（usage 200/80）→ 续写轮收口（usage 50/20）。ai_rounds 应计 3 次
     * 正常响应（工具轮+截断轮+续写收口轮），token 为三轮累加 350/150——续写轮不是
     * 「免费」轮，漏计会系统性低估看板消耗。
     */
    @Test
    void 续写轮多轮累加token与轮次() throws Exception {
        GlobalConfig cfg = new GlobalConfig();
        cfg.setAiModel("glm-5.3-flash");
        globalConfigStore.save(cfg);
        // fake 响应：首轮 tool_use（usage 100/50）→ 第二轮 max_tokens 截断长正文（usage 200/80）
        // → 第三轮续写后收口 text（usage 50/20）
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("tool_a", "tu_1", "{}", 100, 50))
                .thenReturn(maxTokensTextResp("第一部分：结论是", 200, 80))
                .thenReturn(textResp("第二部分：补充说明", 50, 20));
        long askId = agent.ask("tester", "测试用户", null, 0, "多轮累加问题", null, null,
                null, null, null, null);
        Map<String, Object> row = awaitUsage(askId);

        assertEquals(1, ((Number) row.get("ok")).intValue());
        assertEquals("第一部分：结论是第二部分：补充说明", row.get("answer"), "答案应为续写后两段拼接");
        assertEquals(3, ((Number) row.get("ai_rounds")).intValue(), "工具轮+截断轮+续写收口轮=3 次正常响应");
        assertEquals(0, ((Number) row.get("ai_failed")).intValue());
        assertEquals(350L, ((Number) row.get("input_tokens")).longValue(), "三轮 input_tokens 累加 100+200+50");
        assertEquals(150L, ((Number) row.get("output_tokens")).longValue(), "三轮 output_tokens 累加 50+80+20");
    }

    /** 网关异常：chatRound 抛异常 → ai_failed 计 1、ai_rounds=0，兜底落库 ok=0 */
    @Test
    void 网关异常计failed轮() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("网关超时"));
        long askId = agent.ask("tester", "测试用户", null, 0, "异常统计问题", null, null,
                null, null, null, null);
        Map<String, Object> row = awaitUsage(askId);

        assertEquals(0, ((Number) row.get("ok")).intValue());
        assertEquals(0, ((Number) row.get("ai_rounds")).intValue());
        assertEquals(1, ((Number) row.get("ai_failed")).intValue(), "异常轮应计入 ai_failed");
    }

    /**
     * 中断收口路径也回填用量统计（M3 fix）：中断前的提问往往已跑掉多轮真实 AI 消耗，
     * 不落账会让看板「平均轮次/消耗」对此类行系统性低估（NULL 列被 AVG/SUM 跳过）——
     * 中断前 1 轮正常响应（usage 100/50）→ ai_rounds=1、tokens 累计落库。
     */
    @Test
    void 中断收口也回填用量统计() throws Exception {
        long sid = chatStore.createSession("tester", "中断用量会话", "support");
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(toolUseResp("ask_user_question", "tu_q",
                        "{\"question\":\"中断前问一句?\"}", 100, 50));

        long askId = agent.ask("tester", "测试用户", null, sid, "中断用量问题", null, null,
                null, null, null, null);
        // 等待反问卡片发出（挂起队列已注册），再请求中断
        String topic = String.valueOf(askId);
        boolean questioned = false;
        for (int i = 0; i < 50 && !questioned; i++) {
            for (Map<String, Object> ev : sseHub.replay(topic, 0)) {
                if ("question".equals(ev.get("type"))) {
                    questioned = true;
                    break;
                }
            }
            if (!questioned) {
                Thread.sleep(100);
            }
        }
        assertTrue(questioned, "应先进入反问挂起再中断");
        agent.cancelAsk(askId);

        Map<String, Object> row = awaitUsage(askId);
        assertEquals(0, ((Number) row.get("ok")).intValue(), "中断收口应 ok=0");
        assertEquals(1, ((Number) row.get("ai_rounds")).intValue(), "中断前的正常响应轮应计入 ai_rounds");
        assertEquals(0, ((Number) row.get("ai_failed")).intValue());
        assertEquals(100L, ((Number) row.get("input_tokens")).longValue(), "中断前轮次的 token 应累计落库");
        assertEquals(50L, ((Number) row.get("output_tokens")).longValue(), "中断前轮次的 token 应累计落库");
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

    /**
     * 续写拼接围栏奇偶兜底（生产 msg#57 乱版根因的确定性兜底）：首轮 max_tokens 截断在
     * 代码块内部（围栏未闭合），续写模型不守约束自起新标题并重开围栏（模拟乱版形态）——
     * 拼接层每轮平衡，最终 answer 围栏计数必为偶数且以闭合围栏收尾，渲染不塌方
     *（模型行为不可控，只验 parity 兜底生效，不验逐字续写）。
     */
    @Test
    void 续写拼接围栏奇偶兜底强制闭合() throws Exception {
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenReturn(maxTokensTextResp("排查步骤：\n```bash\ncurl -s http://x/api"))
                .thenReturn(textResp("\n## 续：Step 7 脚本\n```bash\necho done\n```"));
        // 同上：独立用户，不向 tester 的共享提问窗口累积
        long askId = agent.ask("ft-fence", "围栏用户", null, 0, "围栏兜底问题", null, null);
        Map<String, Object> row = awaitDone(askId);
        String answer = String.valueOf(row.get("answer"));
        assertEquals(0, fenceCount(answer) % 2,
                "拼接后围栏计数应为偶（奇则兜底追加闭合），实际：" + answer);
        assertTrue(answer.endsWith("```"), "兜底应以闭合围栏行收尾，实际：" + answer);
        // 中断未闭合的 bash 围栏确实存在过（用例形态自检：首轮输出围栏为奇数形态）
        assertTrue(answer.contains("```bash"), "应含重开的带语言围栏，实际：" + answer);
    }

    /** 统计文本中 ``` 围栏出现次数（balanceFences 单测已迁移至 org.odyssey.util.MdUtilTest） */
    private static int fenceCount(String text) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf("```", idx)) >= 0) {
            count++;
            idx += 3;
        }
        return count;
    }

    // ---------- ⑦ 防套取告警合并为一条计数式记录 ----------

    @Test
    void 防套取告警在note中只保留一条计数式记录() throws Exception {
        AtomicInteger rounds = new AtomicInteger();
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenAnswer(inv -> rounds.getAndIncrement() < 45
                        ? toolUseResp("tool_a", "tu_" + rounds.get(), "{}")
                        : textResp("完成"));

        // 用独立用户：ExtractionWatch 提问窗口为类级共享状态（阈值 20），tester 已被本类
        // 其他用例累积——换独立用户确保本用例只触发「工具调用超阈值」一类告警，
        // 断言「防套取告警」只出现一次（不混入另一类提问次数告警）
        long askId = agent.ask("ft-alert", "告警用户", null, 0, "多次工具调用问题", null, null);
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

    // ---------- 合成 done（生产冒烟缺陷修复）：活跃注册表 + SseHub 合成终止事件 ----------

    /**
     * 活跃注册表（isAskActive）：ask 起跑前置位（排队/循环运行中均为 true），
     * 循环收口后 finally 摘除（false）——SSE 订阅端点据此判定「回放缺终止事件时
     * 是否补发合成 done」。
     */
    @Test
    void ask活跃注册表起跑置位收口摘除() throws Exception {
        CountDownLatch roundStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenAnswer(inv -> {
                    roundStarted.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    return textResp("放行后收口");
                });
        // 用独立用户提问：ExtractionWatch 的提问窗口是类级共享状态（阈值 20），
        // 本类用例都用 tester 会累积触发「提问次数」告警，污染防套取用例的 note 断言
        long askId = agent.ask("ft-registry", "注册表用户", null, 0, "活跃注册表问题", null, null);
        assertTrue(roundStarted.await(5, TimeUnit.SECONDS), "循环应已进入首轮调用");
        assertTrue(agent.isAskActive(askId), "循环运行中应处于活跃注册表");
        release.countDown();
        awaitDone(askId);
        // finally 摘除是循环收尾的最后一步，轮询等它完成
        for (int i = 0; i < 100 && agent.isAskActive(askId); i++) {
            Thread.sleep(50);
        }
        assertFalse(agent.isAskActive(askId), "收口后应从活跃注册表摘除");
    }

    /**
     * SseHub 合成终止事件（生产冒烟缺陷修复）：SSE 缓冲 2h TTL——ask 已收口（不再活跃）
     * 但回放为空/缺 done（缓冲已过期清理）时，subscribe 带 syntheticDoneOk 指示会在回放
     * 末尾补发合成 done 并写入缓冲（后续重连的订阅者同样立即收到终止事件）；回放已有
     * 真实 done/error 时不重复补发；指示为 null（活跃中的 ask）不补发。
     */
    @Test
    @SuppressWarnings("unchecked")
    void subscribe回放缺终止事件时补发合成done且不重复() {
        // 空缓冲 + 指示 ok=false → 补发合成 done{ok:false} 并入缓冲
        String topic = "sse-synthetic-" + System.nanoTime();
        sseHub.subscribe(topic, 0L, Boolean.FALSE);
        List<Map<String, Object>> replayed = sseHub.replay(topic, 0L);
        assertEquals(1, replayed.size());
        assertEquals("done", replayed.get(0).get("type"));
        assertEquals(Boolean.FALSE,
                ((Map<String, Object>) replayed.get(0).get("data")).get("ok"), "合成 ok 应取指示值");

        // 幂等：缓冲已有 done 时再次订阅（同样指示）不重复补发
        sseHub.subscribe(topic, 0L, Boolean.FALSE);
        assertEquals(1, sseHub.replay(topic, 0L).size(), "缓冲已有 done 不应再次补发");

        // 回放已有真实 done：即便带指示也不补发（done 计数仍为 1，防与真实终止事件重复）
        String topic2 = "sse-synthetic-real-" + System.nanoTime();
        sseHub.publish(topic2, "status", "a");
        sseHub.publish(topic2, "done", "c");
        sseHub.subscribe(topic2, 0L, Boolean.TRUE);
        long doneCount = 0;
        for (Map<String, Object> e : sseHub.replay(topic2, 0L)) {
            if ("done".equals(e.get("type"))) {
                doneCount++;
            }
        }
        assertEquals(1, doneCount, "回放已有真实 done 不应补发合成 done");

        // 指示为 null（活跃中的 ask）：不补发
        String topic3 = "sse-synthetic-null-" + System.nanoTime();
        sseHub.publish(topic3, "status", "x");
        sseHub.subscribe(topic3, 0L, null);
        assertEquals(1, sseHub.replay(topic3, 0L).size(), "null 指示不应补发合成 done");
    }

    // ---------- 辅助 ----------

    // 响应构造统一走 ObjectMapper（valueToTree）：正文含换行/引号/围栏等字符时，
    // 裸拼 JSON 字符串会因 CTRL-CHAR 未转义而 JsonParseException（回归教训）

    /** 构造含单个 tool_use 块的 chatRound 响应 */
    private JsonNode toolUseResp(String toolName, String id, String inputJson) throws Exception {
        return toolUseResp(toolName, id, inputJson, null, null);
    }

    /** 构造含单个 tool_use 块且带 usage 的 chatRound 响应（M3 token 采集测试用） */
    private JsonNode toolUseResp(String toolName, String id, String inputJson,
                                 long inTok, long outTok) throws Exception {
        return toolUseResp(toolName, id, inputJson, Long.valueOf(inTok), Long.valueOf(outTok));
    }

    private JsonNode toolUseResp(String toolName, String id, String inputJson,
                                 Long inTok, Long outTok) throws Exception {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_use");
        block.put("id", id);
        block.put("name", toolName);
        block.put("input", mapper.readValue(inputJson, Map.class));
        return wrapResp(Collections.singletonList(block), "tool_use", inTok, outTok);
    }

    /** 构造纯 text 块的 chatRound 响应 */
    private JsonNode textResp(String text) throws Exception {
        return textResp(text, "end_turn", null, null);
    }

    /** 构造纯 text 块且带 usage 的 chatRound 响应（M3 token 采集测试用） */
    private JsonNode textResp(String text, long inTok, long outTok) throws Exception {
        return textResp(text, "end_turn", Long.valueOf(inTok), Long.valueOf(outTok));
    }

    /** 构造纯 text 块但 stop_reason=max_tokens 的响应（模拟正文被截断） */
    private JsonNode maxTokensTextResp(String text) throws Exception {
        return textResp(text, "max_tokens", null, null);
    }

    /** 构造纯 text 块、stop_reason=max_tokens 且带 usage 的响应（多轮累加测试用） */
    private JsonNode maxTokensTextResp(String text, long inTok, long outTok) throws Exception {
        return textResp(text, "max_tokens", Long.valueOf(inTok), Long.valueOf(outTok));
    }

    private JsonNode textResp(String text, String stopReason, Long inTok, Long outTok) throws Exception {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text);
        return wrapResp(Collections.singletonList(block), stopReason, inTok, outTok);
    }

    /** 组装 Anthropic 响应骨架：content 块数组 + stop_reason（usage 可选） */
    private JsonNode wrapResp(List<Map<String, Object>> content, String stopReason,
                              Long inTok, Long outTok) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("content", content);
        resp.put("stop_reason", stopReason);
        if (inTok != null) {
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("input_tokens", inTok);
            usage.put("output_tokens", outTok == null ? Long.valueOf(0) : outTok);
            resp.put("usage", usage);
        }
        return mapper.valueToTree(resp);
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

    /**
     * 轮询等待循环结束且用量统计已回填（update 与 updateUsage 是两次独立落库，
     * answer 非 null 后 usage 列可能尚未写入，须等 ai_rounds 非 null 才可断言）
     */
    private Map<String, Object> awaitUsage(long askId) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Map<String, Object> row = askStore.get(askId);
            if (row != null && row.get("answer") != null && row.get("ai_rounds") != null) {
                return row;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("ask=" + askId + " 未在 10s 内落库（含用量统计）");
    }
}
