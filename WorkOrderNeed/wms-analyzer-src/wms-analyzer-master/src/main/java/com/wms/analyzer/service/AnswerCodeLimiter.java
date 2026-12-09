package com.wms.analyzer.service;

/**
 * 回答正文的代码行闸门。
 *
 * <p>只统计 Markdown 围栏（{@code ```}）里的代码行：解释、结论、日志片段这些正文不受影响 ——
 * 目的是不让「把整个文件搬出来」发生，而不是把回答变短。
 *
 * <p>模型输出是分片（delta）到达的，所以这里做成字符状态机：同一个实例按顺序喂入全部增量，
 * 需要收尾时调 {@link #finish()}。围栏只放行不计数，超出额度的代码行整行丢弃，并插入一句提示。
 *
 * <p>纯逻辑、不依赖 Spring，可以单独跑验证。
 */
public class AnswerCodeLimiter {

    /** 放行上限；{@link Integer#MAX_VALUE} 表示不限，0 表示一行代码都不放行。 */
    private final int budget;
    /** 触发截断时插入的提示语（只插一次），可为空。 */
    private final String notice;

    private boolean inFence;
    private boolean atLineStart = true;
    private boolean dropping;
    private boolean noticeSent;
    private boolean truncated;
    /** 已放行的代码行数。 */
    private int allowed;
    /** 出现过的代码行数（含被丢弃的）。 */
    private int seen;
    /** 行首待判定的少量字符（用来识别围栏）。 */
    private final StringBuilder head = new StringBuilder();

    public AnswerCodeLimiter(int budget, String notice) {
        this.budget = budget < 0 ? 0 : budget;
        this.notice = notice == null ? "" : notice;
    }

    /** 喂入一段增量，返回真正该下发的文本（可能比入参短）。 */
    public String accept(String delta) {
        if (delta == null || delta.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(delta.length() + 8);
        for (int i = 0; i < delta.length(); i++) {
            char c = delta.charAt(i);
            if (atLineStart) {
                head.append(c);
                if (isFence(head)) {
                    // 围栏行原样放行：开围栏要留 ```java 这种语言标记，闭围栏不能吞掉，否则结构就坏了
                    inFence = !inFence;
                    flush(out);
                } else if (couldBeFence(head)) {
                    // 还判断不出（比如只有一个空格或一两个反引号），再攒几个字符
                    continue;
                } else if (inFence && allowed >= budget) {
                    dropLine(out);
                } else {
                    if (inFence && !isBlank(head)) {
                        seen++;
                        allowed++;
                    }
                    flush(out);
                }
            } else if (dropping) {
                if (c == '\n') {
                    atLineStart = true;
                    dropping = false;
                }
            } else {
                out.append(c);
                if (c == '\n') {
                    atLineStart = true;
                }
            }
        }
        return out.toString();
    }

    /** 收尾：把流结束前没有换行的残留也过一遍。 */
    public String finish() {
        if (head.length() == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(head.length() + 8);
        if (dropping) {
            head.setLength(0);
            dropping = false;
            atLineStart = true;
            return "";
        }
        if (isFence(head)) {
            inFence = !inFence;
            flush(out);
            return out.toString();
        }
        if (inFence && !isBlank(head)) {
            seen++;
            if (allowed >= budget) {
                truncated = true;
                if (!noticeSent && notice.length() > 0) {
                    out.append(notice).append('\n');
                    noticeSent = true;
                }
                head.setLength(0);
                atLineStart = true;
                return out.toString();
            }
            allowed++;
        }
        flush(out);
        return out.toString();
    }

    /** 本次（或本段）已放行的代码行数。 */
    public int getAllowedLines() {
        return allowed;
    }

    /** 模型给出的代码行数（含被截断掉的）。 */
    public int getSeenLines() {
        return seen;
    }

    /** 是否发生过截断。 */
    public boolean isTruncated() {
        return truncated;
    }

    // ------------------------------------------------------------ 内部

    /** 丢弃当前行：已经读到换行就直接回到行首，否则进入丢弃模式。 */
    private void dropLine(StringBuilder out) {
        boolean blank = isBlank(head);
        if (!blank) {
            seen++;
            truncated = true;
            if (!noticeSent && notice.length() > 0) {
                out.append(notice).append('\n');
                noticeSent = true;
            }
        }
        dropCurrentLine();
    }

    private void dropCurrentLine() {
        boolean ended = head.length() > 0 && head.charAt(head.length() - 1) == '\n';
        head.setLength(0);
        atLineStart = ended;
        dropping = !ended;
    }

    /** 把行首缓冲发出去；结尾是换行就继续停在行首。 */
    private void flush(StringBuilder out) {
        boolean ended = head.length() > 0 && head.charAt(head.length() - 1) == '\n';
        out.append(head);
        head.setLength(0);
        atLineStart = ended;
        dropping = false;
    }

    /** 行首去掉空格/制表符后是否以三个反引号开头。 */
    private static boolean isFence(CharSequence s) {
        String t = trimLeft(s);
        return t.length() >= 3 && t.charAt(0) == '`' && t.charAt(1) == '`' && t.charAt(2) == '`';
    }

    /** 去掉行首空格后是否还有可能是围栏（空串、一个或两个反引号）。 */
    private static boolean couldBeFence(CharSequence s) {
        String t = trimLeft(s);
        if (t.length() > 2) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) != '`') {
                return false;
            }
        }
        return true;
    }

    private static String trimLeft(CharSequence s) {
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        return s.subSequence(i, s.length()).toString();
    }

    private static boolean isBlank(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return false;
            }
        }
        return true;
    }
}
