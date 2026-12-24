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
 *   ①URL（https?://…，堡垒机地址暴露内网拓扑）②IP:端口 ③邮箱（凭据块内账号常为邮箱）
 *   ④标签值段——分隔符含 [:：=] 与**纯空白**（img.png 实测空格分隔键值对：
 *   用户名 黄明强 密码 Gc&x>7Dq），标签含「密码修改为/重置为」变体与邮箱粘连
 *   （账号lixil@mingdutech.com）无分隔符形态——值段保守整段替换，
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

    /** 凭据块入口门卫：密码类词 / VPN / 堡垒机 / 账户·账号 / 用户名 / 租户 /
     *  远程工具（迈博实测：向日葵：1783902706 q2184k——远程 ID+验证码）不区分大小写 */
    private static final Pattern BLOCK_GATE = Pattern.compile(
            "密码|口令|pwd|passwd|password|vpn|堡垒机|账户|账号|用户名|租户"
                    + "|向日葵|todesk|teamviewer|anydesk|rustdesk",
            Pattern.CASE_INSENSITIVE);

    /** 块内 URL：https?:// 到空白/表格竖线为止（堡垒机地址暴露内网拓扑，保守整段） */
    private static final Pattern URL_VALUE = Pattern.compile("https?://[^\\s|｜]+");

    /** 块内 IP / IP:端口（生产环境地址，保守整段） */
    private static final Pattern IP_VALUE = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?");

    /** 全局兜底 URL（运维 2026-12-24 要求，任意行生效不依赖凭据块）：scheme+host 脱敏、路径保留 */
    private static final Pattern GLOBAL_URL = Pattern.compile("(?i)((?:https?)://)([^/\\s|｜]+)");

    /** 全局兜底 IP：任意点分十进制统一替换为 X.X.X.X（版本号等一并脱，运维明确要求全脱） */
    private static final Pattern GLOBAL_IP = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b");

    /** 块内邮箱形态（凭据块内的账号常为邮箱，如 pwmy@mingdutech.com，保守整段） */
    private static final Pattern EMAIL_VALUE = Pattern.compile(
            "[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");

    /** FTP/共享上下文门卫（行级）：ftp/sftp/smb/共享 路径语义（金墁丽 FTP 对接实测） */
    private static final Pattern FTP_GATE = Pattern.compile("(?i)ftp|sftp|smb|共享");

    /**
     * ftp/sftp/smb 地址头：scheme 保留、authority（host 或 user:pass@host）脱敏——
     * 标准内嵌形态 ftp://user:pass@host 的账密随 authority 一并脱敏，路径保留。
     */
    private static final Pattern FTP_URL = Pattern.compile(
            "(?i)((?:ftp|sftp|smb)://)[^/\\s|｜]*");

    /** 斜杠分隔的用户/密码对（金墁丽 jinmanli/abc123456、顺欣 sciwind/Sciwind@20260714 实测；
     *  密码须字母+数字混合，后置过滤；(?<![A-Za-z0-9_/]) 要求账密对前缀是空白/行首——
     *  URL/文件路径段（ONES 链接 project/#/team/3HHnQbuG）与单词中段回溯匹配都不误伤 */
    private static final Pattern SLASH_PAIR = Pattern.compile(
            "(?<![A-Za-z0-9_/])([A-Za-z0-9.\\-]{2,})/([A-Za-z0-9.\\-!@#$%^&]{3,})");

    /**
     * 块内标签 + 分隔符：账户·账号/用户名/租户（可带 VPN/堡垒机 前缀与编号，如 VPN账号2）与
     * 密码类词（pwd/passwd/password/口令/密码，含「密码修改为/重置为/改为/设置为」变体），
     * 分隔符为 [:：=] 或**纯空白**（img.png 实测：空格分隔键值对——用户名 黄明强 密码 Gc&x>7Dq）。
     * 值段在标签之间/标签到行尾（不含表格竖线）。
     * 注意：纯空白分隔仅在凭据块内生效（保守口径：块内「密码 重置流程见文档」类句子
     * 的后半段会被一并脱敏，宁多脱不漏脱）。
     */
    private static final Pattern BLOCK_LABEL = Pattern.compile(
            "(?i)(?:(?:VPN|堡垒机)?(?:账户|账号|用户名|租户)"
                    // 角色词（普洛语料实测：学员huangting Aa123456 管理员 lixiaoxiao Aa222222）
                    //——仅在凭据块内生效（宁多脱不漏脱）
                    + "|(?:学员|管理员|讲师|教师|操作员|经销商|联系人|负责人)"
                    // 远程工具（向日葵：ID 验证码——ID 是纯数字、验证码仅 6 位，靠标签值段兜住）
                    + "|(?:向日葵|todesk|teamviewer|anydesk|rustdesk)"
                    + "|(?:密码(?:修改为|重置为|改为|设置为|是|为)?|口令|pwd|passwd|password))"
                    + "\\d*(?:\\s*[:：=]|[ \\t\\u3000\\u00A0]+)[ \\t\\u3000\\u00A0]*");

    /** 表格竖线分隔符（保留切分用） */
    private static final String TABLE_DELIMS = "|｜";

    /**
     * 无分隔符凭据值字符集（字母数字、常见密码符号与 @/.——邮箱粘连形态
     * 账号lixil@mingdutech.com 也覆盖；不含中文——「密码本/账号体系」等
     * 中文词组合天然不匹配，不会误伤）
     */
    private static final String NOSEP_CHARS = "[A-Za-z0-9@#$%^&!~_\\-.]";

    /**
     * 「账号密码」组合标签（密码本身含空格的场景）：标签后到行尾/竖线整段替换。
     * 空白类含全角空格/不间断空格——生产快照实测：标签与值之间是全角空格时
     * Java \s（ASCII 空白）不匹配导致整条规则漏触发。
     */
    private static final Pattern ACCOUNT_PASSWORD_COMBO =
            Pattern.compile("账号密码[\\s\\u3000\\u00A0]*([^|｜]*)");

    /** 无分隔符密码：密码/口令/pwd/passwd/password 紧跟 ≥6 位 token（须字母+数字混合，后置过滤；
     *  含「密码是/密码为」变体——评论实测：密码是Md123123!，「是」字隔断原规则漏触发） */
    private static final Pattern PASSWORD_NOSEP = Pattern.compile(
            "((?:密码(?:修改为|重置为|改为|设置为|是|为)?|口令|pwd|passwd|password))(" + NOSEP_CHARS + "{6,})",
            Pattern.CASE_INSENSITIVE);

    /** 无分隔符账号：账户·账号/用户名/角色词 紧跟 ≥3 位 token（如 账户md2、学员huangting） */
    private static final Pattern ACCOUNT_NOSEP = Pattern.compile(
            "((?:学员|管理员|讲师|教师|操作员|经销商|联系人|负责人|账户|账号|用户名))(" + NOSEP_CHARS + "{3,})");

    /** 块内裸凭据 token（普洛语料实测：学员huangting Aa123456——密码值无标签跟随）：
     *  ≥8 位凭据字符集 token 须字母数字混合才替换；纯字母/纯数字跳过（sso.turst、ISO9001、
     *  版本串类不误伤；IP/URL/邮箱已在先前步骤处理）。仅在凭据块内生效。 */
    private static final Pattern BARE_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9@#$%^&!~_\\-.])[" + "A-Za-z0-9@#$%^&!~_\\-." + "]{8,}"
                    + "(?![A-Za-z0-9@#$%^&!~_\\-.])");

    /**
     * 裸账密对（安士/甘李实测：az abc123456、ganlee-dtms abc12345678——无标签、
     * 无门卫词、空格分隔的「账号 密码」对，整行没有任何凭据关键字导致块级规则全部失效）：
     * 账号段（token1）2~20 位凭据字符集且须含字母；密码段（token2）≥8 位、字母数字混合、
     * 且不含 ._（SQL 标识符 utf8mb4_general_ci/表名、版本号 1.2.3.4、日期 2026-12-22
     * 天然不进 token2 字符集，不误伤）。**任意行生效**（不限凭据块），整对替换为一个
     * [已脱敏]。已在凭据块内的行同样幂等执行（剩余裸值兜底）。
     */
    private static final Pattern BARE_PAIR = Pattern.compile(
            "(?<![A-Za-z0-9@#$%^&!~_\\-.])([A-Za-z0-9@#$%^&!~_\\-.]{2,20})"
                    + "[ \\t\\u3000\\u00A0]+"
                    + "([A-Za-z0-9@#$%^&!~*]{8,})(?![A-Za-z0-9@#$%^&!~_\\-.])");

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
                out.append(maskBarePairs(maskGlobalUrlIp(redacted)));
            } else if (FTP_GATE.matcher(line).find()) {
                // 非块行（行内只有 ftp/sftp/smb/共享 语义、无账密标签）：仅做 FTP 最小脱敏
                //（地址 authority 与斜杠对），不启用块级标签值段（避免误伤）
                String redacted = redactFtpLine(line);
                if (!redacted.equals(line)) {
                    log.info("敏感信息脱敏：FTP 地址/斜杠账密已替换为 {}", MASK);
                }
                out.append(maskBarePairs(redacted));
            } else {
                // 普通行：裸账密对（空格分隔）+ 斜杠账密对（sciwind/Sciwind@20260714 实测——
                // 无门卫词行此前全链路失效）都不限凭据块执行
                // 全局兜底（运维要求）：URL scheme+host / 任意点分十进制 IP 不依赖凭据块
                out.append(maskBarePairs(maskSlashPairs(maskGlobalUrlIp(line))));
            }
        }
        return out.toString();
    }

    /** 非块行的 FTP 最小脱敏（ftp/sftp/smb/共享 行）：地址 authority 与斜杠对，不启用标签值段 */
    private static String redactFtpLine(String line) {
        String r = FTP_URL.matcher(line).replaceAll("$1[已脱敏]");
        return maskSlashPairs(r);
    }

    /** 凭据块内单行：①「账号密码」组合标签（行内任意位置，最先执行）②FTP 地址/斜杠对 ③URL/IP ④标签值段 ⑤无分隔符形态 ⑥裸凭据 token */
    private static String redactBlockLine(String line) {
        // 「账号密码」组合标签最先执行且行内任意位置匹配（生产实测缺口：组合标签后
        // 还跟着 堡垒机： 等其他标签时，若排在 URL/IP/标签值段之后会被前面步骤的
        // 已脱敏段影响而漏触发）：标签保留、其后到行尾/竖线整段替换（宁多脱不漏脱）。
        // 组合标签与值之间空白可有可无（普洛实测：账号密码PLKY-DEV abc123456），
        // 但值段为空白（纯提及无值）时不脱。
        String r = line;
        Matcher cm = ACCOUNT_PASSWORD_COMBO.matcher(line);
        StringBuilder cb = new StringBuilder(line.length());
        int clast = 0;
        boolean comboHit = false;
        while (cm.find()) {
            if (cm.group(1).trim().isEmpty()) {
                continue; // 组合提及无值（如「提供账号密码」）：不脱
            }
            cb.append(line, clast, cm.start()).append("账号密码 ").append(MASK);
            clast = cm.end();
            comboHit = true;
        }
        if (comboHit) {
            r = cb.append(line.substring(clast)).toString();
        }
        // 斜杠对在凭据块内一律执行（堡垒机 md/Md@123456 简写形态实测：不再限于 FTP 上下文）；
        // FTP 地址头（scheme://authority）仍需 ftp/sftp/smb 上下文才脱
        r = maskSlashPairs(r);
        if (FTP_GATE.matcher(r).find()) {
            r = FTP_URL.matcher(r).replaceAll("$1[已脱敏]");
        }
        r = URL_VALUE.matcher(r).replaceAll(MASK);
        r = IP_VALUE.matcher(r).replaceAll(MASK);
        // 按表格竖线切分（保留分隔符），段内不含竖线，值替换不破坏表格结构
        String[] parts = r.split("((?<=[|｜])|(?=[|｜]))", -1);
        StringBuilder out = new StringBuilder(r.length());
        for (String part : parts) {
            if (part.length() == 1 && TABLE_DELIMS.indexOf(part.charAt(0)) >= 0) {
                out.append(part);
            } else {
                out.append(maskBareTokens(applyNoSepCredential(redactBlockPart(part))));
            }
        }
        // 块内邮箱形态（凭据块内的账号常为邮箱，如 pwmy@mingdutech.com）保守整段替换；
        // 仅凭据块内生效，正常行的邮箱不受影响
        return EMAIL_VALUE.matcher(out.toString()).replaceAll(MASK);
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
     * ≥6 位 token（如 密码Aa123456，含 密码修改为/密码是 变体）②「账户/账号/用户名/角色词」
     * 紧跟 ≥3 位 token（如 账户md2、学员huangting，含邮箱粘连 账号lixil@mingdutech.com）
     * ——值须为字母+数字混合、含 @、或账号类纯字母 ≥6 位（用户名形态，huangting）；
     * 中文词组合（密码本/账号体系等）因中文字符不在值字符集内天然不匹配，不误伤。
     * 标签保留、值替换 [已脱敏]，幂等。
     */
    private static String applyNoSepCredential(String part) {
        String r = applyMixedToken(part, ACCOUNT_NOSEP, true);
        return applyMixedToken(r, PASSWORD_NOSEP, false);
    }

    /** 逐匹配应用：值 token 须通过校验才替换（标签 group(1) 保留），否则原样跳过 */
    private static String applyMixedToken(String line, Pattern pattern, boolean allowAt) {
        Matcher m = pattern.matcher(line);
        StringBuilder out = new StringBuilder(line.length());
        int last = 0;
        boolean replaced = false;
        while (m.find()) {
            String value = m.group(2);
            boolean ok = mixedAlnum(value)
                    || (allowAt && value.contains("@"))
                    || (allowAt && value.length() >= 6 && isPureAlpha(value));
            if (!ok) {
                continue; // 该 token 不满足校验：原样保留，继续找下一处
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

    /** 值 token 是否纯字母（账号类无分隔符的用户名形态，如 huangting） */
    private static boolean isPureAlpha(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isLetter(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 块内裸凭据 token（无标签跟随的密码值，如 Aa123456）：≥8 位且字母数字混合才替换 */
    private static String maskBareTokens(String part) {
        Matcher m = BARE_TOKEN.matcher(part);
        StringBuilder out = new StringBuilder(part.length());
        int last = 0;
        boolean replaced = false;
        while (m.find()) {
            if (!mixedAlnum(m.group())) {
                continue; // 纯字母/纯数字（sso.turst、ISO9001、日期编号类）：原样保留
            }
            out.append(part, last, m.start()).append(MASK);
            last = m.end();
            replaced = true;
        }
        if (!replaced) {
            return part;
        }
        out.append(part.substring(last));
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

    /**
     * 裸账密对（任意行，不限凭据块）：账号段须含字母、密码段 ≥8 位且字母数字混合，
     * 整对替换为一个 [已脱敏]。已脱敏行再跑：占位符含中文不进 token 字符集，天然幂等。
     */
    private static String maskBarePairs(String line) {
        Matcher m = BARE_PAIR.matcher(line);
        StringBuilder out = new StringBuilder(line.length());
        int last = 0;
        boolean replaced = false;
        while (m.find()) {
            String pwd = m.group(2);
            String acct = m.group(1);
            if (!mixedAlnum(pwd) || !hasLetter(acct)) {
                continue; // 密码段非字母数字混合，或账号段不含字母：原样保留
            }
            out.append(line, last, m.start()).append(MASK);
            last = m.end();
            replaced = true;
        }
        if (!replaced) {
            return line;
        }
        out.append(line.substring(last));
        return out.toString();
    }

    /** 全局兜底：任意行的 URL scheme+host 与点分十进制 IP（X.X.X.X 占位，幂等——
     *  [已脱敏]/X.X.X.X 再跑不产生新匹配） */
    private static String maskGlobalUrlIp(String line) {
        String r = GLOBAL_URL.matcher(line).replaceAll("$1[已脱敏]");
        return GLOBAL_IP.matcher(r).replaceAll("X.X.X.X");
    }

    /** 账号段是否含字母（纯数字/纯符号不算账号） */
    private static boolean hasLetter(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isLetter(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * FTP/共享上下文行内的斜杠分隔用户/密码对（jinmanli/abc123456）：密码段须
     * 字母+数字混合才替换（路径样式 a/b/c 不误伤——纯字母段不满足），整对替换 [已脱敏]。
     */
    private static String maskSlashPairs(String r) {
        Matcher m = SLASH_PAIR.matcher(r);
        StringBuilder out = new StringBuilder(r.length());
        int last = 0;
        boolean replaced = false;
        while (m.find()) {
            if (!mixedAlnum(m.group(2))) {
                continue; // 密码段非字母数字混合：原样保留（普通路径），继续找下一处
            }
            out.append(r, last, m.start()).append(MASK);
            last = m.end();
            replaced = true;
        }
        if (!replaced) {
            return r;
        }
        out.append(r.substring(last));
        return out.toString();
    }
}
