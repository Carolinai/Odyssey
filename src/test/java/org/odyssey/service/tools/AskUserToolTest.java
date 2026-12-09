package org.odyssey.service.tools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.odyssey.service.AnswerBridge;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 反问卡片工具单元测试（spec-smart-support-m2 Task 5，不起 Spring）：
 * ①用户作答 → 返回「用户回答：&lt;text&gt;」，且桥收到注入的 askId 与有效超时；
 * ②短超时注入（包级可变常量照 M1 maxAskDurationMs 模式）→ 超时返回收口指引；
 * ③question 缺失/为空 → 参数提示文本，不触发挂起；
 * ④无反问上下文（非 agent 循环线程）防御分支 → 不挂起。
 */
class AskUserToolTest {

    /** 记录桥入参的可编程假实现：可设定返回值与阻塞时长（模拟 Service 端挂起） */
    private static class RecordingBridge implements AnswerBridge {
        final AtomicLong askId = new AtomicLong(-1);
        final AtomicLong timeoutSec = new AtomicLong(-1);
        int callCount = 0;
        private final String reply;
        private final long sleepMs;

        RecordingBridge(String reply, long sleepMs) {
            this.reply = reply;
            this.sleepMs = sleepMs;
        }

        @Override
        public String waitForAnswer(long askId, long timeoutSec) {
            this.askId.set(askId);
            this.timeoutSec.set(timeoutSec);
            callCount++;
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return reply;
        }
    }

    @BeforeEach
    @AfterEach
    void resetContextAndTimeout() {
        // 清理反问上下文与超时常量复位，避免影响其他用例
        AskUserTool.endAsk();
        AskUserTool.askTimeoutSec = 600;
    }

    // ---------- ① 作答返回「用户回答：…」且桥收到注入的 askId/超时 ----------

    @Test
    void 作答返回用户回答文本() {
        RecordingBridge bridge = new RecordingBridge("好的，端口是 8080", 0);
        AskUserTool tool = new AskUserTool(bridge);
        // 注入上下文：askId=42，剩余预算 300s（有效超时=min(600,300)=300）
        AskUserTool.beginAsk(42L, 300L);

        Map<String, Object> args = new HashMap<>();
        args.put("question", "请问服务监听的是哪个端口？");
        String result = tool.execute("tester", null, 7L, args);

        assertEquals("用户回答：好的，端口是 8080", result);
        assertEquals(42L, bridge.askId.get(), "桥应收到 ThreadLocal 注入的 askId");
        assertEquals(300L, bridge.timeoutSec.get(), "有效超时应取剩余预算（300 < 默认 600）");
        assertEquals(1, bridge.callCount);
    }

    // ---------- ② 短超时注入 → 超时返回收口指引 ----------

    @Test
    void 超时未作答返回收口指引文本() {
        // 注入短超时（照 M1 包级可变常量模式）：假桥按超时阻塞后返回 null（模拟无人作答）
        RecordingBridge bridge = new RecordingBridge(null, 1100);
        AskUserTool tool = new AskUserTool(bridge);
        AskUserTool.askTimeoutSec = 1;
        AskUserTool.beginAsk(7L, 600L); // 剩余预算充足，有效超时=min(注入的 1s, 600)=1s

        Map<String, Object> args = new HashMap<>();
        args.put("question", "请提供报错截图");
        String result = tool.execute("tester", null, 0L, args);

        assertEquals(AskUserTool.NO_ANSWER_TEXT, result, "超时应返回收口指引文本");
        assertEquals(1L, bridge.timeoutSec.get(), "有效超时应取注入的短超时");
        assertEquals(1, bridge.callCount);
    }

    // ---------- ③ question 缺失/为空 → 参数提示文本，不挂起 ----------

    @Test
    void question缺失或为空返回参数提示且不挂起() {
        RecordingBridge bridge = new RecordingBridge("不应被调用", 0);
        AskUserTool tool = new AskUserTool(bridge);
        AskUserTool.beginAsk(1L, 600L);

        assertEquals(AskUserTool.ARG_HINT, tool.execute("tester", null, 0L, new HashMap<>()),
                "无 question 参数应返回参数提示");
        Map<String, Object> empty = new HashMap<>();
        empty.put("question", "   ");
        assertEquals(AskUserTool.ARG_HINT, tool.execute("tester", null, 0L, empty),
                "question 为空白应返回参数提示");
        assertEquals(0, bridge.callCount, "参数缺失不应触发挂起等待");
    }

    // ---------- ④ 无反问上下文的防御分支 ----------

    @Test
    void 无反问上下文时不挂起直接返回失败提示() {
        RecordingBridge bridge = new RecordingBridge("不应被调用", 0);
        AskUserTool tool = new AskUserTool(bridge);
        // 不调用 beginAsk：模拟通用工具路径（无 askId 上下文）

        Map<String, Object> args = new HashMap<>();
        args.put("question", "任何问题");
        String result = tool.execute("tester", null, 0L, args);

        assertEquals(AskUserTool.NOT_IN_LOOP_TEXT, result);
        assertEquals(0, bridge.callCount, "无上下文不应触发挂起等待");
        assertTrue(bridge.askId.get() == -1, "桥不应被调用");
        assertFalse(result.isEmpty());
    }
}
