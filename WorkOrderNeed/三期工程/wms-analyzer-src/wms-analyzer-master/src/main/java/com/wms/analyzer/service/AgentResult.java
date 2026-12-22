package com.wms.analyzer.service;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次提问跑完之后要交给收尾流程的全部东西。
 *
 * <p>字段是包内可见的（不是 getter/setter 堆）：它只是 {@code DshAgentEngine} 与
 * {@code AnalysisService.run()} 之间的一次性数据袋。
 */
class AgentResult {

    String content;
    /**
     * 干净回答：{@link #content} 里第一个 Markdown 标题起的那一段，过程叙述不在里面。
     *
     * <p>由 {@code AnalysisService} 在代码额度过滤之后切出来（过滤会动正文，切在它之前偏移就对不上）。
     * 落库、审计快照、导出都取这一份；没有标题时它就是全文，一个字都没收回来时是空串。
     */
    String finalAnswer;
    /** 回答之前的过程叙述（"我先…"这一大段），只给会话里的折叠块看，不进审计与导出。 */
    String narrative;
    /**
     * 模型一个字都没写出来（拿到的只有工具调用标记或空白）。
     *
     * <p>后面补的兜底文案（"这次没有拿到结论性内容"）不算回答 —— 有没有形成结论看这一位，
     * 别拿补完的 {@link #content} 去判。
     */
    boolean emptyOutput;
    String reasoning;
    int rounds;
    /** 是否是用户点了停止后收口的（审计与会话里都要标记出来）。 */
    boolean stopped;
    /**
     * 本次是不是被检索预算"暂停"的（这不是失败）：到点后模型用已经读到的证据收了口。
     *
     * <p>和 {@link #stopped} 分开看：那个是用户主动停，这个是"到点了，但还能接着查"。
     */
    boolean paused;
    /** 到的是哪个上限：轮数 / 时长 / 检索次数；没被暂停就是 null。 */
    String pausedReason;
    /**
     * 非 null 表示这次分析被中途作废（工作副本被切分支或被清理），值就是给用户看的原因。
     *
     * <p>和 {@link #stopped} 分开：那个是"用户主动停"，这个是"环境被人改了"，
     * 审计里要能一眼区分。
     */
    String abortedReason;
    long elapsedMs;
    Integer promptTokens;
    Integer completionTokens;
    /** 纯工具调用明细；只放工具，别塞别的东西（ExtractionWatch 拿它的 size 当调用次数）。 */
    final List<String> trace = new ArrayList<String>();
    /** 各轮模型调用耗时（毫秒），按轮次顺序，用于定位"是模型慢还是别的慢"。 */
    final List<Long> roundMs = new ArrayList<Long>();
    /** 模型调用耗时合计。 */
    long modelMs;
    /** 只读工具执行耗时合计。 */
    long toolMs;
    /** 最后一轮 prompt 命中上游前缀缓存的 token 数（用来验证我们有没有把历史改坏）。 */
    Integer promptCacheHitTokens;
}
