package com.wms.analyzer.service;

/**
 * 一次提问的**题面与答面**（审计里那份永久底账的两半）。
 *
 * <p>为什么要这个类：这两段文本是在提问收尾时一路传到 {@link AskStatsService#record} 才写进
 * {@code t_ask_record} 的。裸着传就是又两个 String 参数压在一条已经十几参的调用行上，
 * 调用点读起来全是字面量，看不出谁是谁；收成一个对象之后就是"把这一问的问答一起登记"。
 *
 * <p>只用在这一处：**不是数据模型**，不落库、不出接口，字段全是不可变快照
 * （{@code null} 与空串都表示"没有"，见 {@link #hasAnswer()}）。
 *
 * <p>当前 {@link AskStatsService#record} 只读答面：题面它自己从入参取（理由见那边的注释）。
 * 题面仍留在这里，是为了这个值对象完整表达"这一问的两半" —— 少一半的类型，
 * 下一个人就会顺手再传一个裸 String 进来。
 */
public final class AskTranscript {

    /**
     * 题面：提问方交上来的那段字。
     *
     * <p>**不是**会话里那条用户消息 —— 那边还有「（继续查）」前缀与「[附件] xxx.log」尾巴，
     * 而那些属于这一轮提问的上下文、不属于他问的那句话（见 {@code AskRecord#question} 的注释）。
     */
    private final String question;

    /** 答面：{@code t_chat_message.answer} 那份干净回答；失败 / 中止 / 空中止的提问为 null。 */
    private final String answer;

    public AskTranscript(String question, String answer) {
        this.question = question;
        this.answer = answer;
    }

    public String getQuestion() {
        return question;
    }

    public String getAnswer() {
        return answer;
    }

    /** 有没有答面 —— 只有它非空的那次提问，审计里才下载得到"问答"。 */
    public boolean hasAnswer() {
        return answer != null && !answer.trim().isEmpty();
    }
}
