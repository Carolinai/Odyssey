package com.wms.analyzer.ai;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 清洗模型写进正文里的"工具调用"标记。
 *
 * <p>内核下工具调用走 ACP 的 {@code tool_call} 事件，正常不会混进正文；但模型仍可能把调用请求
 * 当成正文写出来，形态是它自带的标记，例如
 * {@code <｜｜DSML｜｜ invoke name="read_file">…</｜｜DSML｜｜ invoke>}。
 *
 * <p>这类标记是推理过程的中间产物，不该出现在给用户看的回答里，也不该落库。
 */
public final class ToolCallMarkup {

    /** 模型自带标记的分隔符：全角竖线是常见写法，半角也容忍。 */
    private static final String MARKER = "[｜|]{2}DSML[｜|]{2}";
    /** 标记本体（不含标签名），用于"出现了但配不成对"的兜底判断。 */
    private static final Pattern MARKER_ANY = Pattern.compile(MARKER);
    /** 开标记：{@code <} 紧跟分隔符再跟标签名（闭标记是 {@code </}，这里刻意不匹配）。 */
    private static final Pattern OPEN_TAG = Pattern.compile("<\\s*" + MARKER + "\\s*[A-Za-z_][A-Za-z0-9_-]*");
    /** 闭标记：{@code </} + 分隔符 + 标签名。 */
    private static final Pattern CLOSE_TAG = Pattern.compile("<\\s*/\\s*" + MARKER + "\\s*[A-Za-z_][A-Za-z0-9_-]*\\s*>");
    /** 落单的标记标签（配不成对时兜底删掉）。 */
    private static final Pattern ANY_TAG = Pattern.compile("<\\s*/?\\s*" + MARKER + "\\s*[A-Za-z_][A-Za-z0-9_-]*\\s*>");

    private ToolCallMarkup() {
    }

    /**
     * 去掉工具调用标记，只留下给用户看的正文。
     *
     * <p>配不成对的标记一律"删到结尾"：宁可少说一句，也不把调用语法摆给用户看。
     */
    public static String strip(String content) {
        if (content == null) {
            return null;
        }
        return stripDsml(content).trim();
    }

    /** 删掉 DSML 段：从一个开标记删到与它同名的闭标记；配不上闭标记就从开标记删到结尾。 */
    private static String stripDsml(String content) {
        String out = content;
        while (true) {
            Matcher open = OPEN_TAG.matcher(out);
            if (!open.find()) {
                break;
            }
            int start = open.start();
            // 取开标记之后最后一个闭标记：模型可能把整块拆成好几行，一块一块删比逐个标签删更稳
            int end = -1;
            Matcher close = CLOSE_TAG.matcher(out);
            while (close.find()) {
                if (close.start() > start) {
                    end = close.end();
                }
            }
            if (end < 0) {
                return out.substring(0, start);
            }
            out = out.substring(0, start) + out.substring(end);
        }
        // 落单的标签（只剩闭标记、或名字对不上）：删掉标签本身，剩下的正文照旧
        if (MARKER_ANY.matcher(out).find()) {
            out = ANY_TAG.matcher(out).replaceAll("");
        }
        return out;
    }
}
