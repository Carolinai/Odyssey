package org.odyssey.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 语料脱敏器（IT 侧警告整改）：客户工单描述/评论里大量存在「VPN账号/密码、
 * 堡垒机账号/密码」类明文环境凭据，经验提炼/问答/预修复单等链路把它们成批送进了
 * AI 网关。本工具在所有进 AI 的文本与相关落库点上做统一脱敏：**标签保留、值与
 * 地址替换为 [已脱敏]**。
 *
 * 块级上下文脱敏（生产事前模拟发现的漏网形态：凭据多行连续、URL/账号独占一行、
 * 租户行多值粘连——行级门卫关键字与值不同行导致漏脱）：
 * - 逐行 walk，命中门卫（密码类/VPN/堡垒机/账号/用户名/租户任一）→ 进入凭据块模式；
 * - 块内连续非空行延续脱敏上下文（直到空行为止），块内脱：
 *   ①URL（https?://…，堡垒机地址暴露内网拓扑）②IP:端口 ③标签值段
 *   （账号[:：=]值/用户名[:：=]值/租户[:：=]值/密码类[:：=]值——值段保守整段替换，
 *   段首已是 [已脱敏] 则原样保留，幂等且不破坏既有 25 行脱敏结果）；
 * - 空行 = 块结束，块外行一律不动（普通 BUG 描述/飞书链接不受影响）。
 *
 * 约束：值与地址替换不破坏换行与表格结构（值 token 不含表格竖线，分隔符原样保留）；
 * 幂等——已脱敏文本再跑结果不变。
 */
public final class SensitiveDataSanitizer {

    private static final Logger log = LoggerFactory.getLogger(SensitiveDataSanitizer.class);

    /** 脱敏占位符（幂等：再跑仍替换为自身） */
    private static final String MASK = "[已脱敏]";

    /** 凭据块入口门卫：密码类词 / VPN / 堡垒机 / 账号 / 用户名 / 租户（不区分大小写） */
    private static final Pattern BLOCK_GATE = Pattern.compile(
            "密码|口令|pwd|passwd|password|vpn|堡垒机|账号|用户名|租户",
            Pattern.CASE_INSENSITIVE);

    /** 块内 URL：https?:// 到空白/表格竖线为止（堡垒机地址暴露内网拓扑，保守整段） */
    private static final Pattern URL_VALUE = Pattern.compile("https?://[^\\s|｜]+");

    /** 块内 IP / IP:端口（生产环境地址，保守整段） */
    private static final Pattern IP_VALUE = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?");

    /**
     * 块内标签 + 分隔符：账号/用户名/租户（可带 VPN/堡垒机 前缀与编号，如 VPN账号2）与
     * 密码类词（pwd/passwd/password/口令/密码），后接 [:：=] 分隔符与空白。
     * 值段在标签之间/标签到行尾（不含表格竖线）。
     */
    private static final Pattern BLOCK_LABEL = Pattern.compile(
            "(?i)(?:(?:VPN|堡垒机)?(?:账号|用户名|租户)|(?:密码|口令|pwd|passwd|password))"
                    + "\\d*\\s*[:：=][ \\t]*");

    /** 表格竖线分隔符（保留切分用） */
    private static final String TABLE_DELIMS = "|｜";

    private SensitiveDataSanitizer() {
    }

    /**
     * 脱敏入口：按行 walk + 凭据块状态机，换行结构原样保留；null 归一为空串。
     * 幂等——对已脱敏文本重复调用结果不变。
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        boolean inBlock = false;
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = lines[i];
            if (line.trim().isEmpty()) {
                // 空行 = 凭据块结束，回到普通行级逻辑
                inBlock = false;
                out.append(line);
                continue;
            }
            if (!inBlock && BLOCK_GATE.matcher(line).find()) {
                inBlock = true;
            }
            if (inBlock) {
                String redacted = redactBlockLine(line);
                if (!redacted.equals(line)) {
                    log.info("敏感信息脱敏：凭据块内值/地址已替换为 {}（标签保留）", MASK);
                }
                out.append(redacted);
            } else {
                out.append(line);
            }
        }
        return out.toString();
    }

    /** 凭据块内单行：①URL/IP 整体替换 ②按表格竖线切分后逐段「标签保留、值段保守替换」 */
    private static String redactBlockLine(String line) {
        String r = URL_VALUE.matcher(line).replaceAll(MASK);
        r = IP_VALUE.matcher(r).replaceAll(MASK);
        // 按表格竖线切分（保留分隔符），段内不含竖线，值替换不破坏表格结构
        String[] parts = r.split("((?<=[|｜])|(?=[|｜]))", -1);
        StringBuilder out = new StringBuilder(r.length());
        for (String part : parts) {
            if (part.length() == 1 && TABLE_DELIMS.indexOf(part.charAt(0)) >= 0) {
                out.append(part);
            } else {
                out.append(redactBlockPart(part));
            }
        }
        return out.toString();
    }

    /**
     * 块内无竖线段落：首标签前的普通文字保留；标签与分隔符保留；标签之间的值段与
     * 末值段保守整段替换——段首已是 [已脱敏] 则原样保留（幂等，且不破坏已脱敏行
     * 剩余结构）；无标签段落原样。
     */
    private static String redactBlockPart(String part) {
        StringBuilder out = new StringBuilder(part.length());
        Matcher m = BLOCK_LABEL.matcher(part);
        int last = 0;
        boolean anyLabel = false;
        while (m.find()) {
            if (!anyLabel) {
                out.append(part, 0, m.start());          // 首标签前的普通文字保留
            } else {
                out.append(redactValueRun(part.substring(last, m.start()))); // 上一标签的值段
            }
            out.append(m.group());                       // 标签与分隔符保留
            anyLabel = true;
            last = m.end();
        }
        if (anyLabel) {
            out.append(redactValueRun(part.substring(last))); // 最后一个标签的值段（到行尾）
        } else {
            out.append(part);                                 // 无标签段落原样（正常文字不动）
        }
        return out.toString();
    }

    /**
     * 值段保守替换：保留前导/尾随空白，中间内容（含多值粘连、无空白边界）整段替换为
     * [已脱敏]；空段或段首已是 [已脱敏] 时原样返回（幂等）。
     */
    private static String redactValueRun(String segment) {
        String trimmed = segment.trim();
        if (trimmed.isEmpty() || trimmed.startsWith(MASK)) {
            return segment;
        }
        int lead = 0;
        while (lead < segment.length() && Character.isWhitespace(segment.charAt(lead))) {
            lead++;
        }
        int trail = segment.length();
        while (trail > lead && Character.isWhitespace(segment.charAt(trail - 1))) {
            trail--;
        }
        return segment.substring(0, lead) + MASK + segment.substring(trail);
    }
}
