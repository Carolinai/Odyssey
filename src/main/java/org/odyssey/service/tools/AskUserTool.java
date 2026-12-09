package org.odyssey.service.tools;

import org.odyssey.service.AnswerBridge;
import org.odyssey.service.SupportTool;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 反问卡片工具（spec-smart-support-m2 Task 5，name=ask_user_question）：
 * 模型在已有证据不足以定位问题时向用户反问。
 *
 * 挂起编排（裁定方案：循环特判路径）——SupportAgentService 在工具分派时对
 * ask_user_question 走专用路径 askAndPublish(...)：先发 question 事件（前端渲染反问卡片），
 * 再把 askId 与剩余预算经 {@link #beginAsk} 注入 ThreadLocal 后，在 agent 循环线程上
 * 内联调用本工具 execute 挂起等待（不占工具池线程，挂起只占用该 ask 自己的循环线程）。
 * 队列注册与用户作答投递（answerAsk）全在 Service 端，本工具只经构造注入的
 * {@link AnswerBridge}（SupportAgentService 实现，@Lazy 打断构造循环依赖）阻塞取答案。
 *
 * 有效超时 = min({@link #askTimeoutSec}, 剩余预算秒)：反问等待计入单次提问总预算
 * MAX_ASK_DURATION_MS，预算到点按「未作答」文本返回，循环继续（模型据此收口）。
 */
@Service
public class AskUserTool implements SupportTool {

    /** 工具名（SupportAgentService 特判路径按此匹配） */
    public static final String NAME = "ask_user_question";

    /** 反问默认超时（秒）；包级可变，测试注入短超时模拟超时（照 M1 maxAskDurationMs 模式） */
    static volatile long askTimeoutSec = 600;

    /** 超时未作答时返回给模型的收口指引文本 */
    static final String NO_ANSWER_TEXT = "用户未作答，请用已有证据收口并写明缺少哪些信息";

    /** question 参数缺失/为空时的提示文本 */
    public static final String ARG_HINT = "参数错误：question 不能为空，请提供要反问用户的问题";

    /** 非反问专用路径调用的防御提示（execute 只应在 agent 循环线程上被调用） */
    static final String NOT_IN_LOOP_TEXT = "工具执行失败：ask_user_question 仅能在 agent 循环内调用";

    /**
     * 当前反问上下文 {askId, 剩余预算秒}：由 SupportAgentService 反问专用路径在调用
     * execute 前经 {@link #beginAsk} 设置、finally 经 {@link #endAsk} 清理。
     * 工具运行在 agent 循环线程上（每 ask 一条），ThreadLocal 天然按 ask 隔离。
     */
    private static final ThreadLocal<long[]> CURRENT_ASK = new ThreadLocal<>();

    private final AnswerBridge answerBridge;

    public AskUserTool(@Lazy AnswerBridge answerBridge) {
        this.answerBridge = answerBridge;
    }

    /** 注入当前反问上下文（仅供 SupportAgentService 反问专用路径调用） */
    public static void beginAsk(long askId, long remainingSec) {
        CURRENT_ASK.set(new long[]{askId, remainingSec});
    }

    /** 清理当前反问上下文（防线程复用串号，必须在 finally 中调用） */
    public static void endAsk() {
        CURRENT_ASK.remove();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "向用户反问以获取排查所需的关键信息（如报错截图、具体配置、操作步骤、环境参数）。"
                + "仅在已有证据无法定位问题时使用；问题要具体明确、可直接回答，一次只问最关键的一个。"
                + "用户可能暂时无法回答，超时未作答时请用已有证据给出结论。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        // Java 8：手工组 JSON Schema map
        Map<String, Object> question = new LinkedHashMap<>();
        question.put("type", "string");
        question.put("description", "要反问用户的问题，具体明确、可直接回答");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("question", question);

        List<String> required = new ArrayList<>();
        required.add("question");

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    @Override
    public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
        // 参数缺失/为空：直接返回参数提示文本（不挂起、不发事件）
        String question = TicketSearchTool.strArg(args, "question");
        if (question == null) {
            return ARG_HINT;
        }
        long[] ctx = CURRENT_ASK.get();
        if (ctx == null) {
            // 防御：非反问专用路径（无 askId 上下文）无法定位挂起队列，不挂起
            return NOT_IN_LOOP_TEXT;
        }
        // 有效超时 = min(默认 600s, 剩余预算)：反问等待计入 MAX_ASK_DURATION_MS 总预算
        long timeoutSec = Math.min(askTimeoutSec, Math.max(ctx[1], 0));
        String answer = answerBridge.waitForAnswer(ctx[0], timeoutSec);
        return answer == null ? NO_ANSWER_TEXT : "用户回答：" + answer;
    }
}
