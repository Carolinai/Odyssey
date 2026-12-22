package com.wms.analyzer.service;

/**
 * 把一条回答的正文切成「过程叙述」与「结论」两段。
 *
 * <p>口径只有一条：<b>第一个 Markdown 标题（1~3 级）是回答的起点</b>，它前面的都是过程叙述
 * （"我先看一下…""我再确认一下…"），从标题开始才是用户要的结论与依据。围栏里的 {@code #}
 * 是代码或日志，不参与判断；没有标题的整段都算回答 —— 宁可少折一段过程，也不要把唯一的内容裁掉。
 *
 * <p>为什么用标题而不是关键词：模型的开场白形式太多（"我先 / 让我 / 从日志看 / 需要先"），
 * 关键词永远补不全；而它真正开始下结论时几乎总用标题分段。这个启发式只影响展示与落库的快照，
 * 不影响模型上下文（历史里仍然取干净回答那一份，见 {@code AnalysisService}）。
 */
final class AnswerSplit {

    private AnswerSplit() {
    }

    static Split of(String text) {
        if (text == null || text.trim().isEmpty()) {
            return new Split("", "");
        }
        int at = firstHeading(text);
        if (at <= 0) {
            return new Split("", text);
        }
        return new Split(text.substring(0, at), text.substring(at));
    }

    /** 找到第一个标题的起始位置；没有返回 -1。 */
    private static int firstHeading(String text) {
        boolean inFence = false;
        int lineStart = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i < text.length() && text.charAt(i) != '\n') {
                continue;
            }
            String line = text.substring(lineStart, i);
            String t = trimLeft(line);
            if (isFence(t)) {
                inFence = !inFence;
            } else if (!inFence && isHeading(t)) {
                return lineStart;
            }
            lineStart = i + 1;
        }
        return -1;
    }

    private static boolean isFence(String line) {
        return line.startsWith("```") || line.startsWith("~~~");
    }

    /** 1~3 个 {@code #} 加一个空格（{@code #标题} 不算，避免把日志里的井号认成标题）。 */
    private static boolean isHeading(String line) {
        int hashes = 0;
        while (hashes < line.length() && line.charAt(hashes) == '#') {
            hashes++;
        }
        return hashes >= 1 && hashes <= 3 && hashes < line.length() && line.charAt(hashes) == ' ';
    }

    private static String trimLeft(String s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        return s.substring(i);
    }

    static final class Split {
        final String narrative;
        final String answer;

        Split(String narrative, String answer) {
            this.narrative = narrative;
            this.answer = answer;
        }
    }
}
