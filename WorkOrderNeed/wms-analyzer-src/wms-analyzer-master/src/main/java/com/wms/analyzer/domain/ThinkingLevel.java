package com.wms.analyzer.domain;

/**
 * 思考（推理）级别。实际下发给模型的推理预算由分析内核按这一级翻译（见 DshProviderOverlay
 * 生成的 thinkingBudgets），平台不再自己拼任何思考参数。
 */
public enum ThinkingLevel {

    /** 不开启思考，也不下发任何推理参数。 */
    OFF("关闭", 0),
    /** 轻量思考，速度优先。 */
    LOW("低", 1024),
    /** 中等思考（默认）。 */
    MEDIUM("中", 4096),
    /** 深度思考，最慢但最充分。 */
    HIGH("高", 16384),
    /** 交给服务端默认策略。 */
    AUTO("自动", -1);

    private final String label;
    private final int budgetTokens;

    ThinkingLevel(String label, int budgetTokens) {
        this.label = label;
        this.budgetTokens = budgetTokens;
    }

    public String getLabel() {
        return label;
    }

    public int getBudgetTokens() {
        return budgetTokens;
    }

    public static ThinkingLevel parse(String v) {
        if (v == null || v.trim().isEmpty()) {
            // 客户端没带思考级别时的服务端默认：给「中」而不是「低」。
            // 原因是检索预算也挂在这个旋钮上：实测「低」只有 8 轮工具调用，
            // "写扩展字段/表达式/SQL"这类要顺链路读透的问题正好卡在这里，
            // 收口时模型只说得出"我没读到那段 where"，用户拿不到答案。
            return MEDIUM;
        }
        try {
            return valueOf(v.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return MEDIUM;
        }
    }

    public String toReasoningEffort() {
        if (this == LOW) {
            return "low";
        }
        if (this == HIGH) {
            return "high";
        }
        return "medium";
    }
}
