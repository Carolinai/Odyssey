package com.wms.analyzer.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本处理小工具：敏感信息脱敏、按预算截断、粗略 token 估算、文件系统安全净化。
 */
public final class TextUtil {

    private TextUtil() {
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    public static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /** 只保留尾部若干字符与首部若干字符，中间用省略标记，用于超长日志进提示词。 */
    public static String headTail(String text, int headChars, int tailChars) {
        if (text == null) {
            return "";
        }
        int total = headChars + tailChars;
        if (text.length() <= total) {
            return text;
        }
        String head = text.substring(0, headChars);
        String tail = text.substring(text.length() - tailChars);
        int omitted = text.length() - total;
        return head + "\n\n...[中间省略 " + omitted + " 个字符]...\n\n" + tail;
    }

    public static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "\n...[已截断，原文共 " + text.length() + " 字符]";
    }

    /**
     * 粗略估算 token 数。规则：CJK 字符约 1 token/字，ASCII 约 1 token/4 字符，
     * 其他（含 emoji）按 1.5 计。目的是控制上下文预算，不追求精确。
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int ascii = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 128) {
                ascii++;
            } else if (isCjk(c)) {
                cjk++;
            } else {
                other++;
            }
        }
        return (int) Math.ceil(cjk * 1.0D + ascii / 4.0D + other * 1.5D);
    }

    public static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0x3000 && c <= 0x303F)
                || (c >= 0xFF00 && c <= 0xFFEF);
    }

    /** 是否包含中日韩字符，用于判断要不要做中文分词式检索。 */
    public static boolean containsCjk(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x2E80 && isCjk(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 把任意字符串净化成安全的单层目录名（不含路径分隔符、不含 Windows 保留字符）。 */
    public static String safeName(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 64; i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.' || c == '@';
            if (ok) {
                sb.append(Character.toLowerCase(c));
            } else if (c > 0x2E80) {
                // 中文用户名直接丢弃，靠 hash 兜底，避免不同编码带来的路径问题
                continue;
            } else {
                sb.append('_');
            }
        }
        String s = sb.toString();
        while (s.startsWith(".")) {
            s = s.substring(1);
        }
        if (s.isEmpty()) {
            return fallback;
        }
        return s;
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0D;
        if (kb < 1024) {
            return String.format("%.1f KB", kb);
        }
        double mb = kb / 1024.0D;
        if (mb < 1024) {
            return String.format("%.1f MB", mb);
        }
        return String.format("%.2f GB", mb / 1024.0D);
    }

    public static String maskSecret(String value) {
        if (isBlank(value)) {
            return "";
        }
        String v = value.trim();
        if (v.length() <= 8) {
            return "****";
        }
        return v.substring(0, 4) + "****" + v.substring(v.length() - 4);
    }

    /** 单行化并压缩空白，用于把命令参数放进一行日志。 */
    public static String oneLine(String s, int max) {
        if (s == null) {
            return "";
        }
        String v = s.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return v.length() > max ? v.substring(0, max) + "..." : v;
    }

    /**
     * 由提问内容生成会话名称：压成一行、去掉开头的列表/引用符号与代码围栏，
     * 太长则截断。目的只是让人在左侧列表里认出这次问的是什么。
     */
    public static String sessionTitle(String question, int max) {
        String v = oneLine(question, max * 2);
        if (v.isEmpty()) {
            return "";
        }
        v = v.replace("```", " ");
        v = v.replaceFirst("^[\\s>#*\\-•·、]+", "");
        v = v.replaceAll("\\s+", " ").trim();
        if (v.isEmpty()) {
            return "";
        }
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }

    /** 是否是「还没起过名字」的占位会话名。 */
    public static boolean isPlaceholderTitle(String title) {
        if (isBlank(title)) {
            return true;
        }
        String t = title.trim();
        return "新咨询".equals(t) || "新会话".equals(t) || "未命名".equals(t) || "未命名咨询".equals(t);
    }

    public static List<String> splitLines(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) {
            return out;
        }
        String[] parts = text.split("\r\n|\r|\n", -1);
        for (String p : parts) {
            out.add(p);
        }
        return out;
    }
}
