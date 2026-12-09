package com.wms.analyzer.service;

import java.util.List;
import java.util.function.Supplier;

import com.wms.analyzer.ai.AiMessage;
import com.wms.analyzer.domain.AiModelConfig;
import com.wms.analyzer.domain.ThinkingLevel;
import com.wms.analyzer.web.SseSession;

/**
 * 跑一次提问时，引擎需要的全部输入。
 *
 * <p>把"引擎要什么"集中到一个类型里，是这次换内核的接缝所在：{@code AnalysisService.run()} 负责
 * 准备代码、拼提示词、登记工作副本，然后把这个袋子交给引擎；引擎只负责"怎么问、怎么调工具"。
 *
 * <p>模型配置在里面：一次提问用哪个模型由用户在页面上选，内核那边按它对应的路由去发请求
 * （路由本身由平台从「模型配置」页生成，见 {@code DshProviderOverlay}）。
 */
class AskRunContext {

    private final AiModelConfig model;
    private final ThinkingLevel level;
    private final List<AiMessage> messages;
    private final ToolContext tools;
    private final SseSession sse;
    private final AnswerCodeLimiter limiter;
    private final Long userId;
    private final long budgetMs;
    /** 这条问题链已经续查过几次（首次提问是 0）。预算已经按它加过了，这里只是留给收尾文案。 */
    private final int resumeCount;
    private final Supplier<String> driftCheck;

    AskRunContext(AiModelConfig model, ThinkingLevel level, List<AiMessage> messages, ToolContext tools,
                  SseSession sse, AnswerCodeLimiter limiter, Long userId, long budgetMs,
                  int resumeCount, Supplier<String> driftCheck) {
        this.model = model;
        this.level = level;
        this.messages = messages;
        this.tools = tools;
        this.sse = sse;
        this.limiter = limiter;
        this.userId = userId;
        this.budgetMs = budgetMs;
        this.resumeCount = resumeCount;
        this.driftCheck = driftCheck;
    }

    /** 这次提问用哪个模型配置（由用户在页面上选，缺省用标记为默认的那个）。 */
    AiModelConfig getModel() {
        return model;
    }

    ThinkingLevel getLevel() {
        return level;
    }

    /** 已经拼好的消息列表：system、若干历史、最后是本次提问。 */
    List<AiMessage> getMessages() {
        return messages;
    }

    ToolContext getTools() {
        return tools;
    }

    SseSession getSse() {
        return sse;
    }

    /** 回答里允许展示的代码行数限制器（回答与思考共用同一份额度）。 */
    AnswerCodeLimiter getLimiter() {
        return limiter;
    }

    Long getUserId() {
        return userId;
    }

    /** 一次提问的卡死兜底时长（毫秒）。 */
    long getBudgetMs() {
        return budgetMs;
    }

    /** 这是第几次续查：0 是首次提问，1 是第一次点「继续查」，依此类推。 */
    int getResumeCount() {
        return resumeCount;
    }

    /** 校验工作副本有没有被切走；返回非 null 即为要中止的原因。 */
    Supplier<String> getDriftCheck() {
        return driftCheck;
    }
}
