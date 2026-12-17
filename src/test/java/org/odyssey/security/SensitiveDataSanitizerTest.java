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
            "通过vpn进堡垒机远程测试环境 VPN账号: xunyi148 密码: Cfbiol23 "
                    + "VPN账号2: mindukaifa 密码: Mingdu@123 堡垒机: https://192.168.10.242 "
                    + "账号: tms 密码: 6Yi1Vr9$Sp9il";

    @Test
    void 真实形态样例值与URL全脱敏标签保留() {
        String out = SensitiveDataSanitizer.redact(REAL_SAMPLE);
        // 凭据值全部消失
        assertFalse(out.contains("xunyi148"), "VPN 账号值应脱敏");
        assertFalse(out.contains("Cfbiol23"), "密码值应脱敏");
        assertFalse(out.contains("mindukaifa"), "第二组账号值应脱敏（账号2 编号形式）");
        assertFalse(out.contains("Mingdu@123"), "第二组密码值应脱敏");
        assertFalse(out.contains("6Yi1Vr9$Sp9il"), "堡垒机密码值应脱敏");
        assertFalse(out.contains("tms"), "堡垒机账号值应脱敏");
        // 内网 URL 一并脱敏（地址暴露内网拓扑）
        assertFalse(out.contains("https://"), "凭据上下文行内的 URL 应脱敏");
        assertFalse(out.contains("192.168.10.242"), "内网地址不应残留");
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
        String table = SensitiveDataSanitizer.redact("| 密码: Cfbiol23 | 备注 |");
        assertEquals(table, SensitiveDataSanitizer.redact(table), "表格脱敏结果同样幂等");
    }

    @Test
    void 表格结构保留_值脱敏不吞竖线() {
        String in = "| 项目 | 值 |\n|---|---|\n| 密码: Cfbiol23 | 用于堡垒机登录 |\n| 备注 | 正常内容 |";
        String out = SensitiveDataSanitizer.redact(in);
        // 行数不变（换行结构保留）
        assertEquals(4, out.split("\n", -1).length, "换行结构应保留");
        // 值脱敏且表格竖线与单元格结构保留
        assertTrue(out.contains("| 密码: [已脱敏] | 用于堡垒机登录 |"), "表格单元格内值脱敏、竖线结构保留");
        assertTrue(out.contains("| 备注 | 正常内容 |"), "正常单元格不动");
        assertFalse(out.contains("Cfbiol23"));
    }

    @Test
    void 无凭据文本原样返回() {
        String in = "服务起不来，检查了端口占用，重启后恢复。\n"
                + "涉及代码 src/main/java/App.java:42，工单 #380933 已流转已解决。";
        assertEquals(in, SensitiveDataSanitizer.redact(in), "无凭据文本应原样返回");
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
                + "堡垒机: https://192.168.10.242 账号: tms 密码: 6Yi1Vr9$Sp9il\n"
                + "第二步：部署服务并验证端口。";
        String out = SensitiveDataSanitizer.redact(in);
        assertEquals(3, out.split("\n", -1).length, "换行结构保留");
        assertEquals("第一步：登录堡垒机", out.split("\n", -1)[0], "无凭据值行原样");
        assertEquals("第二步：部署服务并验证端口。", out.split("\n", -1)[2], "无凭据值行原样");
        assertFalse(out.split("\n", -1)[1].contains("https://"), "凭据上下文行内 URL 应脱敏");
        assertFalse(out.split("\n", -1)[1].contains("tms"));
        assertFalse(out.contains("6Yi1Vr9$Sp9il"));
    }

    @Test
    void 值保守取整段_无空白边界也不漏() {
        // 值与后续文字无空白边界（冒号后直接粘连到行尾）：保守整段替换
        String in = "密码:Cfbiol23已验证可登录";
        String out = SensitiveDataSanitizer.redact(in);
        assertFalse(out.contains("Cfbiol23"), "无空白边界时保守整段替换，不漏脱");
        assertTrue(out.contains("密码:[已脱敏]"), "标签与分隔符保留");
    }

    @Test
    void 凭据行URL脱敏_块延续至空行为止() {
        String in = "堡垒机入口 https://192.168.10.242 账号: ops 密码: p@ss 账号已开通\n"
                + "操作手册见 https://docs.example.com/runbook 凭据勿外传\n"
                + "\n"
                + "发布流程参考 https://docs.example.com/deploy";
        String[] lines = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(4, lines.length, "换行结构保留");
        // 行1：账密 + 凭据上下文 URL 全部脱敏
        assertFalse(lines[0].contains("192.168.10.242"), "凭据行 URL 应脱敏");
        assertFalse(lines[0].contains("ops"), "账号值应脱敏");
        assertFalse(lines[0].contains("p@ss"), "密码值应脱敏");
        // 保守口径：密码值段到行尾整段替换（「账号已开通」尾随文字一并脱敏，宁可多脱不漏）
        assertEquals("堡垒机入口 [已脱敏] 账号: [已脱敏] 密码: [已脱敏]",
                lines[0], "URL 与账密同款占位");
        // 行2：凭据块延续（连续非空行），URL 一并脱敏
        assertEquals("操作手册见 [已脱敏] 凭据勿外传", lines[1], "块内连续非空行 URL 同脱");
        // 行3：空行保留（块结束边界）
        assertEquals("", lines[2], "空行保留");
        // 行4：空行后正常行链接不受影响
        assertEquals("发布流程参考 https://docs.example.com/deploy", lines[3], "空行后正常行链接保留");
    }

    /** 生产事前模拟的真实漏网样本端到端（凭据多行连续、URL/账号独占一行、租户行多值粘连） */
    @Test
    void 生产漏网样本端到端_块级上下文脱敏() {
        String in = "通过vpn进堡垒机远程测试环境\n"
                + "VPN账号1：[已脱敏][已脱敏]  密码：[已脱敏]\n"
                + "VPN账号2：[已脱敏][已脱敏]  密码：[已脱敏]\n"
                + "堡垒机：\n"
                + "https://192.168.10.242\n"
                + "账号：tms  密码：[已脱敏]\n"
                + "账号：tms  密码：[已脱敏]  IP：123\n"
                + "【赛孚士T】生产环境：\n"
                + "192.168.82.122:5888\n"
                + "租户：cellularforce  cellularforce  abc12345";
        String[] out = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(10, out.length, "换行结构保留（10 行）");
        // 漏网项全部补脱
        assertFalse(out[4].contains("192.168.10.242"), "独占一行的 URL 应脱敏");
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
        assertEquals(in, SensitiveDataSanitizer.redact(in), "无凭据上下文的段落应原样返回");
    }

    /** 空行分块边界：空行结束凭据块，块后正常行（含链接）不再脱敏 */
    @Test
    void 空行结束凭据块_块后正常行不脱敏() {
        String in = "账号：tms\n"
                + "\n"
                + "正常段落 https://docs.example.com/x\n";
        // 输入含尾部换行：输出应逐字符保留换行结构（3 行内容 + 尾部换行 = split 出 4 段）
        assertEquals("账号：[已脱敏]\n\n正常段落 https://docs.example.com/x\n",
                SensitiveDataSanitizer.redact(in), "换行结构原样保留（含尾部换行）");
        String[] out = SensitiveDataSanitizer.redact(in).split("\n", -1);
        assertEquals(4, out.length, "3 行内容 + 尾部换行 = split 出 4 段");
        assertEquals("账号：[已脱敏]", out[0], "凭据块内账号值脱敏");
        assertEquals("", out[1], "空行保留");
        assertTrue(out[2].contains("https://docs.example.com/x"), "块结束后的正常行链接不受影响");
        assertEquals("", out[3], "尾部换行保留");
    }
}
