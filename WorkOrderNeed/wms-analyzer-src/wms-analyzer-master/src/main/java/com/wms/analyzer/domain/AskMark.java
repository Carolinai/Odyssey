package com.wms.analyzer.domain;

/**
 * 一次提问的解决标注（人工）。
 *
 * <p>三档之外还有**没有值**这一种，它有上下两个来源：{@code AskRecord.markStatus} 为 null = 还没人标过；
 * 以及**失败或空中止的那次提问没有默认档**（见 {@link #defaultCode(boolean)} —— 跑挂了不等于问题没解决，
 * 所以它不进三档、也不进解决率）。两者的表现一样：报表里那一行没有解决情况、不进解决率的分母。
 *
 * <p>为什么只有人工标注进「解决率」：一次提问"跑完了"和"事解决了"是两条线，
 * 自动信号（成功 / 失败）只用来定默认值，两者别混。
 */
public enum AskMark {

    /** 已解决。 */
    RESOLVED("resolved", "已解决"),
    /** 还没解决。 */
    UNRESOLVED("unresolved", "未解决"),
    /** 不算一个问题：误问、测试、重复问 —— 不进解决率的分母。 */
    NOT_AN_ISSUE("not_an_issue", "不算问题");

    /** 落库用的值（{@code t_ask_record.mark_status}）：英文小写，报表里也拿它比较。 */
    private final String code;
    /** 页面上显示的中文名（前端 app.js 里是同一份字面量，改这里要一起改）。 */
    private final String label;

    AskMark(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    /**
     * 没人标过时算哪一档：这次提问**有结论**就是「已解决」；**没结论（失败 / 空中止）没有默认档**，返回 {@code null}。
     *
     * <p>为什么失败 / 空中止不是「未解决」：这一档的意思是"提问人看过之后说这事还没解决"，而它们
     * 压根没给出结论、没人有机会判断解决没解决 —— 算成未解决就是拿"模型跑挂了"冒充"问题没解决"，
     * 未解决数被灌水、解决率被低估。所以它**不进三档、也不进解决率的分母**：统计页上它只是一条
     * 没算进来的提问（"成功 / 失败"那一栏照旧看得到它失败了），审计页上它的「解决情况」是空的。
     * 提问人真想说什么，手动标一个就是 —— 显式值永远优先。
     *
     * <p>这是"默认已解决"唯一的例外：压根没跑出来的那一问要是算"解决了"，解决率当场就成了假数。
     * SQL 那边有一份孪生表达式（{@code AskRecordRepository.EFFECTIVE_MARK}），改这里必须一起改。
     *
     * @return {@code resolved} 或 {@code null}（没有默认档）—— **不会再返回** {@code unresolved}：
     *         失败 / 空中止不再默认成未解决，理由见上
     */
    public static String defaultCode(boolean ok) {
        return ok ? RESOLVED.code : null;
    }

    /** 认 code（页面传的）与枚举名（日志里好读）；空值或认不出都返回 null，含义是"撤销标注、回到默认"。 */
    public static AskMark parse(String v) {
        if (v == null || v.trim().isEmpty()) {
            return null;
        }
        String t = v.trim().toLowerCase();
        for (AskMark m : values()) {
            if (m.code.equals(t) || m.name().toLowerCase().equals(t)) {
                return m;
            }
        }
        return null;
    }
}
