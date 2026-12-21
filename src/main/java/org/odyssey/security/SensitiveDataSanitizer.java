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

    /** 凭据块入口门卫：密码类词 / VPN / 堡垒机 / 账户·账号 / 用户名 / 租户（不区分大小写） */
    private static final Pattern BLOCK_GATE = Pattern.compile(
            "密码|口令|pwd|passwd|password|vpn|堡垒机|账户|账号|用户名|租户",
            Pattern.CASE_INSENSITIVE);

    /** 块内 URL：https?:// 到空白/表格竖线为止（堡垒机地址暴露内网拓扑，保守整段） */
    private static final Pattern URL_VALUE = Pattern.compile("https?://[^\\s|｜]+");

    /** 块内 IP / IP:端口（生产环境地址，保守整段） */
    private static final Pattern IP_VALUE = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?");

    /**
     * 块内标签 + 分隔符：账户·账号/用户名/租户（可带 VPN/堡垒机 前缀与编号，如 VPN账号2）与
     * 密码类词（pwd/passwd/password/口令/密码），后接 [:：=] 分隔符与空白。
     * 值段在标签之间/标签到行尾（不含表格竖线）。
     * 空白类含全角空格/不间断空格（Java \s 不覆盖 U+3000/U+00A0，生产快照实测教训）。
     */
    private static final Pattern BLOCK_LABEL = Pattern.compile(
            "(?i)(?:(?:VPN|堡垒机)?(?:账户|账号|用户名|租户)|(?:密码|口令|pwd|passwd|password))"
                    + "\\d*\\s*[:：=][ \\t\\u3000\\u00A0]*");

    /** 表格竖线分隔符（保留切分用） */
    private static final String TABLE_DELIMS = "|｜";

    /**
     * 无分隔符凭据值字符集（字母数字与常见密码符号；不含中文——「密码本/账号体系」等
     * 中文词组合天然不匹配，不会误伤）
     */
    private static final String NOSEP_CHARS = "[A-Za-z0-9@#$%^&!~_\\-]";

    /**
     * 「账号密码」组合标签（密码本身含空格的场景）：标签后到行尾/竖线整段替换。
     * 空白类含全角空格/不间断空格——生产快照实测：标签与值之间是全角空格时
     * Java \s（ASCII 空白）不匹配导致整条规则漏触发。
     */
    private static final Pattern ACCOUNT_PASSWORD_COMBO =
            Pattern.compile("账号密码[\\s\\u3000\\u00A0]+([^|｜]*)");

    /** 无分隔符密码：密码/口令/pwd/passwd/password 紧跟 ≥6 位 token（须字母+数字混合，后置过滤） */
    private static final Pattern PASSWORD_NOSEP = Pattern.compile(
            "((?:密码|口令|pwd|passwd|password))(" + NOSEP_CHARS + "{6,})",
            Pattern.CASE_INSENSITIVE);

    /** 无分隔符账号：账户·账号/用户名 紧跟 ≥3 位字母数字混合 token（如 账户md2；后置过滤） */
    private static final Pattern ACCOUNT_NOSEP = Pattern.compile(
            "((?:账户|账号|用户名))(" + NOSEP_CHARS + "{3,})");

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

    /** 凭据块内单行：①「账号密码」组合标签（行内任意位置，最先执行）②URL/IP ③标签值段 ④无分隔符形态 */
    private static String redactBlockLine(String line) {
        // 「账号密码」组合标签最先执行且行内任意位置匹配（生产实测缺口：组合标签后
        // 还跟着 堡垒机： 等其他标签时，若排在 URL/IP/标签值段之后会被前面步骤的
        // 已脱敏段影响而漏触发）：标签保留、其后到行尾/竖线整段替换（宁多脱不漏脱）
        String r = ACCOUNT_PASSWORD_COMBO.matcher(line).replaceAll("账号密码 " + MASK);
        r = URL_VALUE.matcher(r).replaceAll(MASK);
        r = IP_VALUE.matcher(r).replaceAll(MASK);
        // 按表格竖线切分（保留分隔符），段内不含竖线，值替换不破坏表格结构
        String[] parts = r.split("((?<=[|｜])|(?=[|｜]))", -1);
        StringBuilder out = new StringBuilder(r.length());
        for (String part : parts) {
            if (part.length() == 1 && TABLE_DELIMS.indexOf(part.charAt(0)) >= 0) {
                out.append(part);
            } else {
                out.append(applyNoSepCredential(redactBlockPart(part)));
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
     * 值段保守替换：保留前导/尾随空白（含全角空格，Character.isWhitespace 覆盖），
     * 中间内容（含多值粘连、无空白边界）整段替换为 [已脱敏]；空段或段首已是
     * [已脱敏] 时原样返回（幂等）。
     */
    private static String redactValueRun(String segment) {
        int lead = 0;
        while (lead < segment.length() && Character.isWhitespace(segment.charAt(lead))) {
            lead++;
        }
        int trail = segment.length();
        while (trail > lead && Character.isWhitespace(segment.charAt(trail - 1))) {
            trail--;
        }
        if (trail <= lead || segment.startsWith(MASK, lead)) {
            return segment;
        }
        return segment.substring(0, lead) + MASK + segment.substring(trail);
    }

    /**
     * 无分隔符形态（IT 侧新截图 img_2 漏网）：①「密码/口令/pwd/passwd/password」紧跟
     * ≥6 位 token（如 密码Aa123456）②「账号/用户名」紧跟 ≥3 位 token（如 账号md2）——
     * 值须为字母+数字混合（后置过滤，纯数字/纯字母不脱）；中文词组合（密码本/账号体系等）
     * 因中文字符不在值字符集内天然不匹配，不误伤。标签保留、值替换 [已脱敏]，幂等。
     */
    private static String applyNoSepCredential(String part) {
        String r = applyMixedToken(part, ACCOUNT_NOSEP);
        return applyMixedToken(r, PASSWORD_NOSEP);
    }

    /** 逐匹配应用：值 token 须字母+数字混合才替换（标签 group(1) 保留），否则原样跳过 */
    private static String applyMixedToken(String line, Pattern pattern) {
        Matcher m = pattern.matcher(line);
        StringBuilder out = new StringBuilder(line.length());
        int last = 0;
        boolean replaced = false;
        while (m.find()) {
            if (!mixedAlnum(m.group(2))) {
                continue; // 该 token 不满足混合要求：原样保留，继续找下一处
            }
            out.append(line, last, m.start()).append(m.group(1)).append(MASK);
            last = m.end();
            replaced = true;
        }
        if (!replaced) {
            return line;
        }
        out.append(line.substring(last));
        return out.toString();
    }

    /** 值 token 是否字母与数字混合（无分隔符凭据的误伤防线：纯数字/纯字母不脱） */
    private static boolean mixedAlnum(String value) {
        boolean letter = false;
        boolean digit = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isLetter(ch)) {
                letter = true;
            } else if (Character.isDigit(ch)) {
                digit = true;
            }
        }
        return letter && digit;
    }
}
