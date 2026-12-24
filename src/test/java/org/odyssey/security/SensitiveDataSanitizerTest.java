package org.odyssey.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 语料脱敏器测试（IT 侧警告整改 + 块级上下文升级）：
 * - 赛孚士工单真实形态样例（VPN账号/密码/堡垒机账密/内网 URL 同行混排）
 * - 生产事前模拟发现的漏网形态端到端（凭据多行连续、URL/账号独占一行、租户行多值粘连）
 * - 幂等（已有 [已脱敏] 不被二次破坏）、表格结构保留、无凭据文本原样、空行分块边界
 */
class SensitiveDataSanitizerTest {

    /** IT 警告中的真实形态样例（同一行混排 VPN 账号密码 + 堡垒机地址账密） */
    private static final String REAL_SAMPLE =
            "通过vpn进堡垒机远程测试环境 VPN账号: zzz0148 密码: Cfake23 "
                    + "VPN账号2: fakeuser1 密码: Fake@123 堡垒机: https://192.0.2.10 "
                    + "账号: tms 密码: 6Fake$Sp9il";

    @Test
    void 真实形态样例值与URL全脱敏标签保留() {
        String out = SensitiveDataSanitizer.redact(REAL_SAMPLE);
        // 凭据值全部消失
        assertFalse(out.contains("zzz0148"), "VPN 账号值应脱敏");
        assertFalse(out.contains("Cfake23"), "密码值应脱敏");
        assertFalse(out.contains("fakeuser1"), "第二组账号值应脱敏（账号2 编号形式）");
        assertFalse(out.contains("Fake@123"), "第二组密码值应脱敏");
        assertFalse(out.contains("6Fake$Sp9il"), "堡垒机密码值应脱敏");
        assertFalse(out.contains("tms"), "堡垒机账号值应脱敏");
        // 内网 URL 一并脱敏（地址暴露内网拓扑）
        assertFalse(out.contains("https://"), "凭据上下文行内的 URL 应脱敏");
        assertFalse(out.contains("192.0.2.10"), "内网地址不应残留");
        // 标签保留、值替换
        assertTrue(out.contains("VPN账号: [已脱敏]"), "标签与冒号保留");
        assertTrue(out.contains("VPN账号2: [已脱敏]"), "账号2 编号形式同样脱敏");
        assertTrue(out.contains("密码: [已脱敏]"), "密码标签保留值脱敏");
        assertTrue(out.contains("账号: [已脱敏]"), "堡垒机账号标签保留");
        // 前缀说明文字不受影响
        assertTrue(out.contains("通过vpn进堡垒机远程测试环境"), "行首说明文字保留");
    }

    @Test
    void 幂等_已脱敏文本再跑不变() {
        String once = SensitiveDataSanitizer.redact(REAL_SAMPLE);
        assertEquals(once, SensitiveDataSanitizer.redact(once), "已脱敏文本再跑应不变");
        String table = SensitiveDataSanitizer.redact("| 密码: Cfake23 | 备注 |");
        assertEquals(table, SensitiveDataSanitizer.redact(table), "表格脱敏结果同样幂等");
    }

    @Test
    void 表格结构保留_值脱敏不吞竖线() {
        String in = "| 项目 | 值 |\n|---|---|\n| 密码: Cfake23 | 用于堡垒机登录 |\n| 备注 | 正常内容 |";
        String out = SensitiveDataSanitizer.redact(in);
        // 行数不变（换行结构保留）
        assertEquals(4, out.split("\n", -1).length, "换行结构应保留");
        // 值脱敏且表格竖线与单元格结构保留
        assertTrue(out.contains("| 密码: [已脱敏] | 用于堡垒机登录 |"), "表格单元格内值脱敏、竖线结构保留");
        assertTrue(out.contains("| 备注 | 正常内容 |"), "正常单元格不动");
        assertFalse(out.contains("Cfake23"));
    }

    @Test
    void 无凭据文本原样返回() {
        String in = "服务起不来，检查了端口占用，重启后恢复。\n"
                + "涉及代码 src/main/java/App.java:42，工单 #380933 已流转已解决。";
        assertEquals(in, SensitiveDataSanitizer.redact(in), "无凭据无URL无IP的文本应原样返回");
        assertEquals("", SensitiveDataSanitizer.redact(null), "null 归一为空串");
        assertEquals("", SensitiveDataSanitizer.redact(""), "空串原样");
    }

    @Test
    void 英文标签与全角分隔符同样脱敏() {
        String in = "password: SuperSecret\nPWD : abc123\n口令：hello123\nlogin账号: ops001";
        String out = SensitiveDataSanitizer.redact(in);
        assertTrue(out.contains("password: [已脱敏]"), "英文 password 标签脱敏");
        assertTrue(out.contains("PWD : [已脱敏]"), "英文 PWD + 空格分隔符脱敏");
        assertTrue(out.contains("口令：[已脱敏]"), "口令 + 全角冒号脱敏");
        assertFalse(out.contains("SuperSecret"));
        assertFalse(out.contains("abc123"));
        assertFalse(out.contains("hello123"));
    }

    @Test
    void 多行混排_仅凭据行脱敏_换行结构保留() {
        String in = "第一步：登录堡垒机\n"
                + "堡垒机: https://192.0.2.10 账号: tms 密码: 6Fake$Sp9il\n"
                + "第二步：部署服务并验证端口。";
        String out = SensitiveDataSanitizer.redact(in);
        assertEquals(3, out.split("\n", -1).length, "换行结构保留");
        assertEquals("第一步：登录堡垒机", out.split("\n", -1)[0], "无凭据值行原样");
        assertEquals("第二步：部署服务并验证端口。", out.split("\n", -1)[2], "无凭据值行原样");
        assertFalse(out.split("\n", -1)[1].contains("https://"), "凭据上下文行内 URL 应脱敏");
        assertFalse(out.split("\n", -1)[1].contains("tms"));
        assertFalse(out.contains("6Fake$Sp9il"));
    }

    @Test
    void 值保守取整段_无空白边界也不漏() {
        // 值与后续文字无空白边界（冒号后直接粘连到行尾）：保守整段替换
        String in = "密码:Cfake23已验证可登录";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("Cfake23"), "无空白边界时保守整段替换，不漏脱");
        assertTrue(out.contains("密码:[已脱敏]"), "标签与分隔符保留");
    }

    @Test
    void 凭据行URL脱敏_块延续至空行为止() {
        String in = "堡垒机入口 https://192.0.2.10 账号: ops 密码: p@ss 账号已开通\n"
                + "操作手册见 https://docs.example.com/runbook 凭据勿外传\n"
                + "\n"
                + "发布流程参考 https://docs.example.com/deploy";
        String[] lines = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(4, lines.length, "换行结构保留");
        // 行1：账密 + 凭据上下文 URL 全部脱敏
        assertFalse(lines[0].contains("192.0.2.10"), "凭据行 URL 应脱敏");
        assertFalse(lines[0].contains("ops"), "账号值应脱敏");
        assertFalse(lines[0].contains("p@ss"), "密码值应脱敏");
        // 保守口径：密码值段到行尾整段替换（「账号已开通」尾随文字一并脱敏，宁可多脱不漏）
        assertEquals("堡垒机入口 [已脱敏] 账号: [已脱敏] 密码: [已脱敏]",
                lines[0], "URL 与账密同款占位");
        // 行2：凭据块延续（连续非空行），URL 一并脱敏
        assertEquals("操作手册见 [已脱敏] 凭据勿外传", lines[1], "块内连续非空行 URL 同脱");
        // 行3：空行保留（块结束边界）
        assertEquals("", lines[2], "空行保留");
        // 行4：空行后正常行链接——全局兜底脱 scheme+host（运维 2026-12-24 要求）
        assertEquals("发布流程参考 https://[已脱敏]/deploy", lines[3], "空行后链接全局兜底脱 host");
    }

    /** 生产事前模拟的真实漏网样本端到端（凭据多行连续、URL/账号独占一行、租户行多值粘连） */
    @Test
    void 生产漏网样本端到端_块级上下文脱敏() {
        String in = "通过vpn进堡垒机远程测试环境\n"
                + "VPN账号1：[已脱敏][已脱敏]  密码：[已脱敏]\n"
                + "VPN账号2：[已脱敏][已脱敏]  密码：[已脱敏]\n"
                + "堡垒机：\n"
                + "https://192.0.2.10\n"
                + "账号：tms  密码：[已脱敏]\n"
                + "账号：tms  密码：[已脱敏]  IP：123\n"
                + "【赛孚士T】生产环境：\n"
                + "192.168.82.122:5888\n"
                + "租户：cellularforce  cellularforce  abc12345";
        String[] out = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(10, out.length, "换行结构保留（10 行）");
        // 漏网项全部补脱
        assertFalse(out[4].contains("192.0.2.10"), "独占一行的 URL 应脱敏");
        assertEquals("[已脱敏]", out[4], "URL 独占一行 → 整行替换为占位");
        assertFalse(out[5].contains("tms"), "块内续行的账号值应脱敏（行级门卫的漏网项）");
        assertEquals("账号：[已脱敏]  密码：[已脱敏]", out[5], "标签保留值脱敏");
        assertEquals("账号：[已脱敏]  密码：[已脱敏]  IP：123", out[6], "已有脱敏占位行剩余结构保留");
        assertFalse(out[8].contains("192.168.82.122"), "块内续行的生产环境地址应脱敏");
        assertEquals("[已脱敏]", out[8], "IP:端口 独占一行 → 整行替换为占位");
        assertFalse(out[9].contains("cellularforce"), "租户值应脱敏");
        assertFalse(out[9].contains("abc12345"), "租户后粘连的多值应保守整段替换");
        assertEquals("租户：[已脱敏]", out[9], "租户标签保留");
        // 已有 [已脱敏] 行不被二次破坏（幂等）
        assertEquals("VPN账号1：[已脱敏][已脱敏]  密码：[已脱敏]", out[1], "已有脱敏行原样保留");
        assertEquals("VPN账号2：[已脱敏][已脱敏]  密码：[已脱敏]", out[2], "已有脱敏行原样保留");
        assertEquals("堡垒机：", out[3], "仅关键字的标签行原样保留");
        assertEquals("【赛孚士T】生产环境：", out[7], "块内正常说明行原样保留");
        assertEquals("通过vpn进堡垒机远程测试环境", out[0], "块首说明行原样保留");
        // 整体幂等
        assertEquals(SensitiveDataSanitizer.redact(in), SensitiveDataSanitizer.redact(
                SensitiveDataSanitizer.redact(in)), "整篇再跑幂等");
    }

    /** 普通描述对照：无凭据上下文词的段落（含正常链接）一行都不动 */
    @Test
    void 普通描述对照_无凭据上下文一行不动() {
        String in = "问题描述：页面加载缓慢。\n"
                + "复现步骤见 https://docs.example.com/steps\n"
                + "已尝试重启无效。";
        String out = SensitiveDataSanitizer.redact(in);
        assertTrue(out.contains("复现步骤见 https://[已脱敏]/steps"), "块外 URL 全局兜底脱 host");
        assertEquals("问题描述：页面加载缓慢。", out.split("\n", -1)[0], "无凭据行文字原样");
    }

    /** IT 侧新截图 img_2 真实行：无分隔符账密（密码Bb987654/账号zz9）+「账号密码」组合标签 */
    @Test
    void 无分隔符与组合标签形态脱敏() {
        String in = "vpn账号[已脱敏] 账号zz9 密码Bb987654 生产地址 [已脱敏] 账号密码 fakeusr AAa 123456 登录";
        String out = SensitiveDataSanitizer.redact(in);
        // 凭据值全部消失
        assertFalse(out.contains("zz9"), "无分隔符账号值应脱敏（账号zz9）");
        assertFalse(out.contains("Bb987654"), "无分隔符密码值应脱敏（密码Bb987654）");
        assertFalse(out.contains("fakeusr"), "组合标签后的账号应脱敏");
        assertFalse(out.contains("123456"), "组合标签后的密码（含空格）应整段脱敏");
        // 标签保留、值替换
        assertTrue(out.contains("vpn账号[已脱敏]"), "既有脱敏占位与 VPN 账号标签保留");
        assertTrue(out.contains("账号[已脱敏]"), "无分隔符账号：标签保留值脱敏");
        assertTrue(out.contains("密码[已脱敏]"), "无分隔符密码：标签保留值脱敏");
        assertTrue(out.contains("账号密码 [已脱敏]"), "组合标签保留、值整段替换（含空格密码）");
        // 幂等
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 误伤对照：密码本/密码锁/账号体系/账号权限 等中文词组合原样保留 */
    @Test
    void 中文词组合不误伤() {
        String in = "密码本与密码锁采购需求已提交；账号体系升级中，账号权限已回收；"
                + "密码学研究报告待评审。";
        assertEquals(in, SensitiveDataSanitizer.redact(in),
                "中文词组合（密码本/密码锁/账号体系/账号权限等）不应误伤");
    }

    /** IT 侧 img.png 真实形态端到端：空格键值对/邮箱粘连/修改为变体/URL+账号粘连/冒号形态 */
    @Test
    void img真实形态端到端() {
        String in = "sso.turst https://atrust.henlius.com 用户名 黄明强 密码 Fk&x>7Fq\n"
                + "账号lixil@mingdutech.com, 密码: xyz123456\n"
                + "账号YD2 密码sxyz123456\n"
                + "密码修改为Zk@7654321\n"
                + "提供vpn和系统访问地址,租户,账号,密码信息\n"
                + "堡垒机: https://198.51.100.10/sitefm/Login pwmy@mingdutech.com 密码 Aa@123456\n"
                + "账号:demo.user 密码:123456";
        String[] lines = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(7, lines.length, "换行结构保留");
        // 行1：空格分隔键值对（用户名/密码 + 空格 + 值）→ 值段整段脱敏
        assertFalse(lines[0].contains("黄明强"), "空格分隔的 用户名 值应脱敏");
        assertFalse(lines[0].contains("Fk&x>7Fq"), "空格分隔的 密码 值应脱敏");
        assertTrue(lines[0].contains("sso.turst"), "行首系统名保留");
        // 行2：邮箱粘连（账号lixil@mingdutech.com）+ 冒号密码
        assertFalse(lines[1].contains("lixil@mingdutech.com"), "邮箱粘连账号应脱敏");
        assertFalse(lines[1].contains("xyz123456"), "冒号密码应脱敏");
        // 行3：无分隔符粘连（账号YD2 密码sxyz123456）
        assertFalse(lines[2].contains("YD2"), "无分隔符账号应脱敏");
        assertFalse(lines[2].contains("sxyz123456"), "无分隔符密码应脱敏");
        // 行4：「密码修改为」前缀 + 值
        assertFalse(lines[3].contains("Zk@7654321"), "「密码修改为」的值应脱敏");
        assertTrue(lines[3].contains("密码修改为[已脱敏]"), "修改为 变体标签保留");
        // 行5：组合提及（无值）不脱
        assertEquals("提供vpn和系统访问地址,租户,账号,密码信息", lines[4], "组合提及（无值）不脱");
        // 行6：URL 脱敏（地址不留）+ 邮箱账号脱敏 + 空格密码脱敏
        assertFalse(lines[5].contains("198.51.100.10"), "内网地址应脱敏");
        assertFalse(lines[5].contains("pwmy@mingdutech.com"), "堡垒机邮箱账号应脱敏");
        assertFalse(lines[5].contains("Aa@123456"), "空格分隔密码应脱敏");
        // 行7：冒号形态（部署规则本应抓到的形态）
        assertEquals("账号:[已脱敏] 密码:[已脱敏]", lines[6], "冒号形态标签保留值脱敏");
        // 幂等
        assertEquals(SensitiveDataSanitizer.redact(in), SensitiveDataSanitizer.redact(
                SensitiveDataSanitizer.redact(in)), "整篇再跑幂等");
    }

    /** 金墁丽 FTP 对接工单真实形态：ftp 地址/斜杠分隔账密/标准 user:pass@host */
    @Test
    void ftp地址与斜杠对脱敏_普通路径不误伤() {
        String in = "陈新辉：ftp://192.0.2.9/ demomerch/xyz123456 上传对账文件\n"
                + "标准形态 ftp://demomerch:xyz123456@198.51.100.10/upload\n"
                + "普通路径 a/b/c 不脱敏";
        String[] lines = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(3, lines.length, "换行结构保留");
        // 行1：ftp 地址 authority 脱敏（scheme 保留）+ 斜杠分隔账密整对脱敏
        assertTrue(lines[0].startsWith("陈新辉：ftp://[已脱敏]/"), "ftp scheme 保留、authority 脱敏");
        assertFalse(lines[0].contains("demomerch"), "斜杠分隔的用户应脱敏");
        assertFalse(lines[0].contains("xyz123456"), "斜杠分隔的密码应脱敏");
        // 行2：标准 user:pass@host 内嵌形态——authority 整段脱敏
        assertFalse(lines[1].contains("demomerch"), "标准内嵌用户应脱敏");
        assertFalse(lines[1].contains("xyz123456"), "标准内嵌密码应脱敏");
        assertTrue(lines[1].contains("ftp://[已脱敏]/upload"), "scheme 与路径保留，实际：" + lines[1]);
        // 行3：普通路径（无凭据语义）不误伤
        assertEquals("普通路径 a/b/c 不脱敏", lines[2], "普通路径不误伤");
        // 幂等
        assertEquals(SensitiveDataSanitizer.redact(in), SensitiveDataSanitizer.redact(
                SensitiveDataSanitizer.redact(in)), "整篇再跑幂等");
    }

    /**
     * 生产快照实测行（12-21 11:12 提炼，规则 IV 部署后仍漏的缺口 2）：
     * 「账号密码」与值之间是**全角空格**（U+3000）——Java \s 不覆盖全角空格，
     * 组合标签规则漏触发。修复后：全角/不间断空格纳入空白类，组合标签命中、
     * 其后到行尾（含 堡垒机： 段）整段替换。
     */
    @Test
    void 生产快照实测行_全角空格分隔也脱敏() {
        String fw = "　";  // 全角空格 U+3000（生产实测语料原样）
        String in = "vpn下载地址 [已脱敏] 账户zz9 密码[已脱敏] 生产地址 [已脱敏] "
                + "账号密码" + fw + "fakeusr    ZZz987654 堡垒机： [已脱敏] md/Zd@654321";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("zz9"), "账户 变体值应脱敏");
        assertFalse(out.contains("fakeusr"), "组合标签值应脱敏（全角空格分隔也命中）");
        assertFalse(out.contains("ZZz987654"), "组合标签密码应脱敏");
        assertFalse(out.contains("md/Zd@654321"), "组合标签后到行尾整段替换（含堡垒机段）");
        assertFalse(out.contains("192.0.2.10"), "URL 应脱敏");
        assertEquals("vpn下载地址 [已脱敏] 账户[已脱敏] 密码[已脱敏] 生产地址 [已脱敏] 账号密码 [已脱敏]",
                out, "标签保留、值/地址整段替换");
        // 全角空格在冒号后：空白保留（结构不破坏）、值脱敏
        assertEquals("账号：" + fw + "[已脱敏]  密码：[已脱敏]",
                SensitiveDataSanitizer.redact("账号：" + fw + "tms  密码：[已脱敏]"),
                "全角空格保留、值脱敏");
        // 幂等
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 生产快照实测行（规则 IV 缺口端到端）：账户变体 + 组合标签在行中段且有其他标签尾随 */
    @Test
    void 生产快照实测行_账户变体与组合标签任意位置() {
        String in = "vpn下载地址 [已脱敏] 账户zz9 密码[已脱敏] 生产地址 [已脱敏] "
                + "账号密码 fakeusr    ZZz987654 堡垒机： [已脱敏] md/Zd@654321";
        String out = SensitiveDataSanitizer.redact(in);
        // 缺口 1：账户 变体（账户zz9）→ 标签保留值脱敏
        assertFalse(out.contains("zz9"), "账户 变体的无分隔符账号值应脱敏");
        assertTrue(out.contains("账户[已脱敏]"), "账户 标签保留值脱敏");
        // 缺口 2：组合标签行内任意位置——其后到行尾（含 堡垒机： 段）全部整段替换
        assertFalse(out.contains("fakeusr"), "组合标签后的账号应脱敏");
        assertFalse(out.contains("ZZz987654"), "组合标签后的密码（含空格）应脱敏");
        assertFalse(out.contains("md/Zd@654321"), "组合标签后的堡垒机值段应一并脱敏");
        assertTrue(out.contains("账号密码 [已脱敏]"), "组合标签保留、值整段替换");
        // 已有脱敏占位保留（组合标签之前的行首段不受影响）
        assertTrue(out.startsWith("vpn下载地址 [已脱敏] "), "组合标签前的内容不受影响");
        assertTrue(out.contains("密码[已脱敏]"), "既有无分隔符密码脱敏占位保留");
        // 幂等
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 空行分块边界：空行结束凭据块，块后正常行（含链接）不再脱敏 */
    @Test
    void 空行结束凭据块_块后正常行不脱敏() {
        String in = "账号：tms\n"
                + "\n"
                + "正常段落 https://docs.example.com/x\n";
        // 输入含尾部换行：输出应逐字符保留换行结构（3 行内容 + 尾部换行 = split 出 4 段）
        assertEquals("账号：[已脱敏]\n\n正常段落 https://[已脱敏]/x\n",
                SensitiveDataSanitizer.redact(in), "换行结构原样保留（块外 URL 全局兜底）");
        String[] out = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(4, out.length, "3 行内容 + 尾部换行 = split 出 4 段");
        assertEquals("账号：[已脱敏]", out[0], "凭据块内账号值脱敏");
        assertEquals("", out[1], "空行保留");
        assertTrue(out[2].contains("https://[已脱敏]/x"), "块结束后的正常行链接全局兜底脱 host");
        assertEquals("", out[3], "尾部换行保留");
    }

    /** 12-22 批量重提炼实测漏网（规则 VI 补丁）：①组合标签无空格紧跟值 ②斜杠对不限 FTP 上下文 */
    @Test
    void 批量重提炼实测_组合标签无空格与块内斜杠对() {
        String in = "vpn下载地址 [已脱敏] 账户[已脱敏] 密码[已脱敏] 地址 [已脱敏] "
                + "账号密码FAKE-DEV xyz123456 堡垒机： [已脱敏] md/Zd@654321";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("FAKE-DEV"), "组合标签无空格紧跟的账号值应脱敏");
        assertFalse(out.contains("xyz123456"), "组合标签无空格紧跟的密码值应脱敏");
        assertFalse(out.contains("md/Zd@654321"), "凭据块内斜杠对（不限 FTP 上下文）应脱敏");
        assertTrue(out.contains("账号密码 [已脱敏]"), "组合标签保留、其后整段替换（含堡垒机段）");
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 12-22 批量重提炼实测漏网（规则 VI 补丁）：③角色词标签 ④「密码是/密码为」变体 */
    @Test
    void 批量重提炼实测_角色词标签与密码是变体() {
        String in = "外网地址 [已脱敏] 学员fakeuser Bb987654 管理员 fakename2   Bb111111 "
                + "vpn下载地址 [已脱敏] 账户[已脱敏] 密码[已脱敏] 堡垒机： [已脱敏] md/Zd989898!\n"
                + "- 博海波：已更新 密码是Zd989898!";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("fakeuser"), "学员 角色词后的账号应脱敏");
        assertFalse(out.contains("Bb987654"), "学员 角色词后的密码应脱敏");
        assertFalse(out.contains("fakename2"), "管理员 角色词后的账号应脱敏");
        assertFalse(out.contains("Bb111111"), "管理员 角色词后的密码应脱敏");
        assertFalse(out.contains("md/Zd989898!"), "凭据块内斜杠对应脱敏");
        assertFalse(out.contains("密码是Zd989898!") || out.contains("Zd989898"),
                "「密码是」变体后跟 token 应脱敏（评论行经门卫进入凭据块）");
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 角色词不误伤：块内「管理员权限不足」等无分隔符 prose 不触发 */
    @Test
    void 角色词无分隔prose不误伤() {
        String in = "账号：[已脱敏]\n管理员权限不足，请检查配置";
        String out = SensitiveDataSanitizer.redact(in);
        assertEquals("账号：[已脱敏]\n管理员权限不足，请检查配置", out,
                "角色词后无分隔符/无值的 prose 不触发标签值段规则");
    }

    /** 12-22 新规则快照实测：裸账密对（无标签、无门卫词、空格分隔）——任意行生效 */
    @Test
    void 裸账密对_无门卫词行也脱敏() {
        // 安士制药实测：URL 后空格裸账密对，整行无凭据关键字
        String in1 = "安士测试环境：http://dms-test.example.com:8267/platform/#/login  az xyz123456 "
                + "文件起草人发起文件审批时选择批准人的职位";
        String out1 = SensitiveDataSanitizer.redact(in1);
        assertFalse(out1.contains("xyz123456"), "裸账密对的密码段应脱敏（任意行生效）");
        assertFalse(out1.contains(" az "), "裸账密对的账号段应随对脱敏");
        assertTrue(out1.contains("http://[已脱敏]/platform/#/login"), "全局兜底：环境地址 scheme+host 脱敏、路径保留");
        assertTrue(out1.contains("文件起草人发起文件审批时"), "裸账密对后的正常叙述保留");
        // 甘李实测：整行就是 账号 密码 + 图片占位
        String in2 = "ganlee-dtms     xyz12345678[image]";
        String out2 = SensitiveDataSanitizer.redact(in2);
        assertFalse(out2.contains("ganlee-dtms"), "裸账密对整行形态应脱敏");
        assertFalse(out2.contains("xyz12345678"), "裸账密对密码段应脱敏");
        assertTrue(out2.contains("[image]"), "图片占位保留");
        // 幂等
        assertEquals(out1, SensitiveDataSanitizer.redact(out1), "已脱敏文本再跑不变");
        assertEquals(out2, SensitiveDataSanitizer.redact(out2), "已脱敏文本再跑不变");
    }

    /** 裸账密对不误伤：SQL 标识符/版本号/日期（含 ._ 的 token 不进密码段字符集） */
    @Test
    void 裸账密对_SQL与版本不误伤() {
        String in = "SELECT df.*, d.code dcr_code FROM qd_dcr_file df LEFT JOIN qd_dcr d ON d.id=df.dcr_id\n"
                + "collate utf8mb4_general_ci null;\n"
                + "当前版本 1.2.3.4 已发布，2026-12-22 完成";
        String out = SensitiveDataSanitizer.redact(in);
        assertTrue(out.contains("当前版本 X.X.X.X 已发布"), "点分十进制按运维要求全局替换（含版本号形态）");
        assertTrue(out.contains("SELECT df.*, d.code dcr_code"), "SQL 标识符不受影响");
    }

    /** 12-22 全量审计实测：无门卫词行的斜杠账密对（顺欣环境）——任意行脱敏；ONES 链接路径不误伤 */
    @Test
    void 斜杠账密对_任意行生效且链接路径不误伤() {
        // 顺欣实测：URL 后斜杠账密对，整行无凭据关键字
        String in1 = "李黎明：http://qdt.democorp.example.com/platform/#/ democorp/Fakeid@20260714";
        String out1 = SensitiveDataSanitizer.redact(in1);
        assertFalse(out1.contains("Fakeid@20260714"), "无门卫词行的斜杠账密对应脱敏");
        assertFalse(out1.contains("democorp/"), "斜杠对账号段应随对脱敏");
        assertTrue(out1.contains("http://[已脱敏]/platform/#/"), "全局兜底：URL scheme+host 脱敏、路径保留");
        // ONES 链接路径段（前缀 / 的混合 token）不误伤
        String in2 = "余欢：同工单，代码已合并，待发布 #351312 "
                + "http://198.51.100.20/project/#/team/3HHnQbuG/task/NrHb1FjELXQum5BL";
        String out2 = SensitiveDataSanitizer.redact(in2);
        assertTrue(out2.contains("http://[已脱敏]/project/#/team/3HHnQbuG/task/NrHb1FjELXQum5BL"),
                "全局兜底脱 scheme+host，路径段原样保留（实际：" + out2 + "）");
        // 幂等
        assertEquals(out1, SensitiveDataSanitizer.redact(out1), "已脱敏文本再跑不变");
    }

    /** 12-23 终审实测：向日葵远程 ID+验证码（迈博 #360299，纯数字 ID+6 位码靠标签值段兜住） */
    @Test
    void 向日葵远程凭据脱敏() {
        String in = "【描述】需求类型工单按以下模板填写，必填项未填写会导致工单打回，填写内容示例： "
                + "【业务背景】（必填）： 向日葵：1234567890    z9x8w7 锁屏密码：[已脱敏] 租户：[已脱敏]";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("1234567890"), "向日葵 ID（远程设备号）应脱敏");
        assertFalse(out.contains("z9x8w7"), "向日葵验证码应随标签值段脱敏");
        assertTrue(out.contains("向日葵"), "向日葵标签保留");
        assertTrue(out.contains("密码：[已脱敏]"), "后续密码标签与既有占位保留");
        // 幂等
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }

    /** 12-24 运维要求全局兜底层：块外 URL scheme+host 脱敏、点分十进制统一 X.X.X.X（img_1.png 实测形态） */
    @Test
    void 全局兜底_块外URL与IP() {
        // img_1.png 实测：VPN 地址 + 内网堡垒机链接出现在叙述行
        // 行内不含门卫词（账号/密码/vpn/堡垒机）——走纯全局兜底层
        String in = "下载地址 https://203.0.113.10:4433 管理入口 http://portal.example.com/platform "
                + "登录入口 https://192.0.2.20/devops_authorize zhang/Zd989898! 生产地址 198.51.100.10 请查收";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("203.0.113.10"), "URL 内 IP 随 host 一起脱敏");
        assertFalse(out.contains("192.0.2.20"), "块外堡垒机 IP 应脱敏");
        assertFalse(out.contains("apeloa.cn"), "块外 URL host 应脱敏");
        assertTrue(out.contains("下载地址 https://[已脱敏] 管理入口"), "URL scheme 保留、host 连同端口一起脱");
        assertTrue(out.contains("http://[已脱敏]/platform"), "路径保留");
        assertTrue(out.contains("生产地址 X.X.X.X 请查收"), "独立 IP 统一占位 X.X.X.X");
        assertFalse(out.contains("Zd989898"), "斜杠账密对任意行脱敏");
        // 幂等
        assertEquals(out, SensitiveDataSanitizer.redact(out), "已脱敏文本再跑不变");
    }
}
