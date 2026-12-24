#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
存量明文凭据清洗脚本（IT 侧警告整改）：扫历史库里的明文 VPN/堡垒机账号口令，
按 SensitiveDataSanitizer 同规则脱敏后写回。

扫描范围：
- insight.content_md（经验提炼产物）
- knowledge.content_md（排查知识条目）
- chat_message.content_md（role=user/assistant 的会话消息）

规则与后端 SensitiveDataSanitizer 一致（块级上下文脱敏，v6 规则 VI——12-22 批量
重提炼实测 4 缺口补丁）：
- 逐行 walk：行含密码类词/VPN/堡垒机/账户·账号/用户名/租户任一 → 进入凭据块模式；
- 块内连续非空行延续上下文（直到空行）——块内脱：
  ①「账号密码」组合标签（行内任意位置、空白可有可无，值段为纯空白=纯提及不脱）
  ②斜杠分隔用户/密码对（不限 FTP 上下文；密码段须字母+数字混合——普通路径不误伤）
  ③ftp/sftp/smb 地址 authority（含 user:pass@host，须 FTP 上下文）
  ④URL/IP:端口/邮箱 ⑤标签值段（账户·账号/用户名/租户/角色词 学员·管理员·讲师·教师·
  操作员·经销商·联系人·负责人/密码类含「修改为·重置为·改为·设置为·是·为」变体，
  分隔符含 [:：=] 与纯空白——空格分隔键值对）⑥无分隔符粘连（账号YD2/密码Aa123456/
  账号lixil@mingdutech.com 邮箱粘连）⑦裸凭据 token（≥8 位字母数字混合，无标签跟随）
  ——值段保守整段替换、段首已 [已脱敏] 则原样；
- 空行 = 块结束；块外行一律不动（正常 BUG 描述/飞书链接不受影响，FTP 行仅做最小脱敏）；
- 幂等：已脱敏文本再跑不变。

判定口径（strong_hit，与 delete_tainted_insights 删除判定一致——单独「账号/用户名/
租户」提及不算；裸凭据 token 仅在行含门卫词时才算，防 ISO9001 类误删）。

用法（在服务器上执行）：
    python3 scripts/redact_legacy.py /home/mingdu/odyssey/data/odyssey.db           # dry-run：仅打印命中统计
    python3 scripts/redact_legacy.py /home/mingdu/odyssey/data/odyssey.db --apply   # 备份原值后 UPDATE
命中行的原值逐行以 JSON Lines 追加备份到 <库目录>/backup_redact.log
（{"table","id","original"}），便于审计与回滚。规则升级后可对已清洗过的库重跑（幂等）。
"""

import argparse
import json
import os
import re
import sqlite3

MASK = "[已脱敏]"

# 与后端 SensitiveDataSanitizer 同规则（正则逐字对齐，规则 VI + 最终补丁：组合标签零空白/
# 斜杠对不限 FTP/角色词标签/密码是·为变体/裸凭据 token/远程工具词——迈博实测 向日葵）
BLOCK_GATE = re.compile(r'密码|口令|pwd|passwd|password|vpn|堡垒机|账户|账号|用户名|租户'
                        r'|向日葵|todesk|teamviewer|anydesk|rustdesk',
                        re.IGNORECASE)
URL_VALUE = re.compile(r'https?://[^\s|｜]+')
IP_VALUE = re.compile(r'\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?')
EMAIL_VALUE = re.compile(r'[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}')
# 裸账密对（任意行，不限凭据块；安士/甘李实测：az abc123456、ganlee-dtms abc12345678）：
# 账号段 2~20 位凭据字符集且须含字母；密码段 ≥8 位、字母数字混合、且不含 ._（SQL 标识符/
# 版本号/日期天然不进字符集，不误伤）；空白分隔含全角/不间断空格
BARE_PAIR = re.compile(
    r'(?<![A-Za-z0-9@#$%^&!~_\-.])([A-Za-z0-9@#$%^&!~_\-.]{2,20})'
    r'[ \t　 ]+([A-Za-z0-9@#$%^&!~*]{8,})(?![A-Za-z0-9@#$%^&!~_\-.])')
FTP_GATE = re.compile(r'(?i)ftp|sftp|smb|共享')
FTP_URL = re.compile(r'(?i)((?:ftp|sftp|smb)://)[^/\s|｜]*')
SLASH_PAIR = re.compile(r'(?<![A-Za-z0-9_/])([A-Za-z0-9.\-]{2,})/([A-Za-z0-9.\-!@#$%^&]{3,})')
BLOCK_LABEL = re.compile(
    r'(?i)(?:(?:VPN|堡垒机)?(?:账户|账号|用户名|租户)'
    r'|(?:学员|管理员|讲师|教师|操作员|经销商|联系人|负责人)'
    r'|(?:向日葵|todesk|teamviewer|anydesk|rustdesk)'
    r'|(?:密码(?:修改为|重置为|改为|设置为|是|为)?|口令|pwd|passwd|password))'
    r'\d*(?:\s*[:：=]|[ \t　 ]+)[ \t　 ]*')
TABLE_DELIMS = "|｜"
NOSEP_CHARS = r'[A-Za-z0-9@#$%^&!~_\-.]'
# 「账号密码」组合标签（密码本身含空格）：行内任意位置，空白可有可无，标签后到
# 行尾/竖线整段替换（值段为纯空白=纯提及无值时不脱）
ACCOUNT_PASSWORD_COMBO = re.compile(r'账号密码[\s　 ]*([^|｜]*)')
# 无分隔符密码（含 是/为/修改为/重置为 变体）与账户·账号/用户名/角色词（值校验见 apply_mixed_token）
PASSWORD_NOSEP = re.compile(r'((?:密码(?:修改为|重置为|改为|设置为|是|为)?|口令|pwd|passwd|password))('
                            + NOSEP_CHARS + r'{6,})', re.IGNORECASE)
ACCOUNT_NOSEP = re.compile(r'((?:学员|管理员|讲师|教师|操作员|经销商|联系人|负责人|账户|账号|用户名))('
                           + NOSEP_CHARS + r'{3,})')
# 块内裸凭据 token：≥8 位凭据字符集（前后边界防吞相邻 token）
BARE_TOKEN = re.compile(r'(?<![A-Za-z0-9@#$%^&!~_\-.])[A-Za-z0-9@#$%^&!~_\-.]{8,}'
                        r'(?![A-Za-z0-9@#$%^&!~_\-.])')

# 全局兜底（运维 2026-12-24 要求，任意行生效不依赖凭据块）：URL scheme+host 脱敏、
# 点分十进制统一 X.X.X.X（X.X.X.X 再跑无数字不匹配，幂等）
GLOBAL_URL = re.compile(r'(?i)((?:https?)://)([^/\s|｜]+)')
GLOBAL_IP = re.compile(r'\b\d{1,3}(?:\.\d{1,3}){3}\b')


def mask_global_url_ip(line):
    """全局兜底：URL scheme 保留、host 连同端口替换 [已脱敏]；IP 统一 X.X.X.X。"""
    r = GLOBAL_URL.sub(r'\1[已脱敏]', line)
    return GLOBAL_IP.sub('X.X.X.X', r)

# 明确凭据值形态判定（strong_hit，与 delete_tainted_insights 删除判定一致；
# 单独「账号/用户名/租户」提及不算；裸凭据 token 仅在行含门卫词时才算，防 ISO9001 类误删）
STRONG_PASSWORD = re.compile(
    r'(?i)(?:密码|口令|pwd|passwd|password)(?:修改为|重置为|改为|设置为|是|为)?'
    r'(?:\s*[:：=][ \t]*(\S+)|([A-Za-z0-9@#$%^&!~_\-.]{6,}))')
STRONG_ACCOUNT_COLON = re.compile(
    r'(?i)(?:vpn账号|vpn用户名|堡垒机账号|堡垒机用户名|堡垒机|账户|vpn'
    r'|向日葵|todesk|teamviewer|anydesk|rustdesk)'
    r'\d*\s*[:：=][ \t]*(\S+)')

# 扫描目标：(表, 主键列, 内容列, 附加 WHERE)
TARGETS = [
    ("insight", "id", "content_md", ""),
    ("knowledge", "id", "content_md", ""),
    ("chat_message", "id", "content_md", "WHERE role IN ('user', 'assistant')"),
]


def mixed_alnum(value):
    """值 token 是否字母与数字混合（误伤防线：纯数字/纯字母不脱）。"""
    has_letter = any(ch.isalpha() for ch in value)
    has_digit = any(ch.isdigit() for ch in value)
    return has_letter and has_digit


def is_pure_alpha(value):
    """值 token 是否纯字母（账号类无分隔符的用户名形态，如 huangting）。"""
    return all(ch.isalpha() for ch in value)


def account_value_valid(value):
    """无分隔符账户·账号/用户名/角色词值校验：字母+数字混合、或含 @、或纯字母 ≥6 位。"""
    return mixed_alnum(value) or "@" in value or (len(value) >= 6 and is_pure_alpha(value))


def redact_value_run(segment):
    """值段保守替换：保留前导/尾随空白，中间内容整段替换为 [已脱敏]；
    空段或段首已是 [已脱敏] 时原样返回（幂等）。"""
    trimmed = segment.strip()
    if not trimmed or trimmed.startswith(MASK):
        return segment
    lead = 0
    while lead < len(segment) and segment[lead].isspace():
        lead += 1
    trail = len(segment)
    while trail > lead and segment[trail - 1].isspace():
        trail -= 1
    return segment[:lead] + MASK + segment[trail:]


def redact_block_part(part):
    """块内无竖线段落：首标签前的普通文字保留；标签与分隔符保留；标签间值段与
    末值段保守替换（段首已 [已脱敏] 则原样）；无标签段落原样。"""
    out, last, any_label = [], 0, False
    for m in BLOCK_LABEL.finditer(part):
        if not any_label:
            out.append(part[:m.start()])
        else:
            out.append(redact_value_run(part[last:m.start()]))
        out.append(m.group())
        any_label = True
        last = m.end()
    if any_label:
        out.append(redact_value_run(part[last:]))
    else:
        out.append(part)
    return "".join(out)


def apply_mixed_token(line, pattern, account=False):
    """逐匹配应用：值 token 须通过校验（混合 / 含 @ / 账户类纯字母 ≥6 位）才替换
    （标签 group(1) 保留），否则原样跳过。"""
    out, last, replaced = [], 0, False
    for m in pattern.finditer(line):
        value = m.group(2)
        valid = (account_value_valid(value) if account else mixed_alnum(value))
        if not valid:
            continue
        out.append(line[last:m.start()])
        out.append(m.group(1))
        out.append(MASK)
        last = m.end()
        replaced = True
    if not replaced:
        return line
    out.append(line[last:])
    return "".join(out)


def apply_no_sep_credential(part):
    """无分隔符形态：账户·账号/用户名/角色词 紧跟 ≥3 位、密码类（含 是/为/修改为 变体）
    紧跟 ≥6 位 → 标签保留、值脱敏。"""
    r = apply_mixed_token(part, ACCOUNT_NOSEP, account=True)
    return apply_mixed_token(r, PASSWORD_NOSEP)


def mask_bare_tokens(part):
    """块内裸凭据 token（无标签跟随的密码值，如 Aa123456）：≥8 位且字母数字混合才替换；
    纯字母/纯数字（sso.turst、日期编号类）原样保留。"""
    out, last, replaced = [], 0, False
    for m in BARE_TOKEN.finditer(part):
        if not mixed_alnum(m.group()):
            continue
        out.append(part[last:m.start()])
        out.append(MASK)
        last = m.end()
        replaced = True
    if not replaced:
        return part
    out.append(part[last:])
    return "".join(out)


def mask_slash_pairs(r):
    """斜杠分隔用户/密码对（jinmanli/abc123456）：密码段须字母+数字混合才替换
    （普通路径 a/b/c 不误伤——纯字母段不满足），整对替换 [已脱敏]。"""
    out, last, replaced = [], 0, False
    for m in SLASH_PAIR.finditer(r):
        if not mixed_alnum(m.group(2)):
            continue
        out.append(r[last:m.start()])
        out.append(MASK)
        last = m.end()
        replaced = True
    if not replaced:
        return r
    out.append(r[last:])
    return "".join(out)


def apply_combo(line):
    """「账号密码」组合标签（行内任意位置，最先执行）：空白可有可无、标签保留、
    其后到行尾/竖线整段替换；值段为纯空白（纯提及无值，如「提供账号密码」）时不脱。"""
    out, last, hit = [], 0, False
    for m in ACCOUNT_PASSWORD_COMBO.finditer(line):
        if not m.group(1).strip():
            continue
        out.append(line[last:m.start()])
        out.append("账号密码 " + MASK)
        last = m.end()
        hit = True
    if hit:
        out.append(line[last:])
        return "".join(out)
    return line


def redact_block_line(line):
    """凭据块内单行：①「账号密码」组合标签（最先执行）②斜杠对（不限 FTP 上下文）
    ③ftp/sftp/smb 地址头（须 FTP 上下文）④URL/IP ⑤标签值段 ⑥无分隔符形态
    ⑦裸凭据 token ⑧邮箱。"""
    r = apply_combo(line)
    # 斜杠对在凭据块内一律执行（堡垒机 md/Md@123456 简写形态实测：不再限于 FTP 上下文）；
    # ftp/sftp/smb 地址头仍需 ftp/sftp/smb 上下文才脱
    r = mask_slash_pairs(r)
    if FTP_GATE.search(r):
        r = FTP_URL.sub(lambda m: m.group(1) + MASK, r)
    r = URL_VALUE.sub(MASK, r)
    r = IP_VALUE.sub(MASK, r)
    parts = re.split(r'((?<=[|｜])|(?=[|｜]))', r)
    out = []
    for p in parts:
        if p in (TABLE_DELIMS[0], TABLE_DELIMS[1]):
            out.append(p)
        else:
            out.append(mask_bare_tokens(apply_no_sep_credential(redact_block_part(p))))
    # 块内邮箱形态（凭据块内的账号常为邮箱）保守整段替换；仅凭据块内生效
    return EMAIL_VALUE.sub(MASK, "".join(out))


def redact_ftp_line(line):
    """非块行的 FTP 最小脱敏（ftp/sftp/smb/共享 行）：地址 authority 与斜杠对，
    不启用标签值段（避免误伤）。"""
    r = FTP_URL.sub(lambda m: m.group(1) + MASK, line)
    return mask_slash_pairs(r)


def has_letter(value):
    """账号段是否含字母（纯数字/纯符号不算账号）。"""
    return any(ch.isalpha() for ch in value)


def mask_bare_pairs(line):
    """裸账密对（任意行，不限凭据块）：账号段须含字母、密码段 ≥8 位且字母数字混合，
    整对替换为一个 [已脱敏]；已脱敏行再跑：占位符含中文不进 token 字符集，天然幂等。"""
    out, last, replaced = [], 0, False
    for m in BARE_PAIR.finditer(line):
        pwd, acct = m.group(2), m.group(1)
        if not mixed_alnum(pwd) or not has_letter(acct):
            continue
        out.append(line[last:m.start()])
        out.append(MASK)
        last = m.end()
        replaced = True
    if not replaced:
        return line
    out.append(line[last:])
    return "".join(out)


def redact(text):
    """块级上下文脱敏入口：逐行 walk + 凭据块状态机 + 裸账密对兜底（任意行）；
    null/空归一为空串；幂等。"""
    if not text:
        return ""
    in_block = False
    out = []
    for line in text.split("\n"):
        if not line.strip():
            in_block = False
            out.append(line)
            continue
        if not in_block and BLOCK_GATE.search(line):
            in_block = True
        if in_block:
            out.append(mask_bare_pairs(mask_global_url_ip(redact_block_line(line))))
        elif FTP_GATE.search(line):
            # 非块行（行内只有 ftp/sftp/smb/共享 语义、无账密标签）：仅做 FTP 最小脱敏
            out.append(mask_bare_pairs(mask_slash_pairs(mask_global_url_ip(redact_ftp_line(line)))))
        else:
            # 普通行：裸账密对（空格分隔）+ 斜杠账密对（sciwind/Sciwind@20260714 实测——
            # 无门卫词行此前全链路失效）都不限凭据块执行
            out.append(mask_bare_pairs(mask_slash_pairs(mask_global_url_ip(line))))
    return "\n".join(out)


def strong_hit(text):
    """明确凭据值形态命中判定（与 delete_tainted_insights 删除判定一致；v6 规则 VI
    同步——组合标签无空格、角色词无分隔/冒号值、密码是·为变体、斜杠对不限 FTP；
    单独「账号/用户名/租户」提及不算；已脱敏占位不算命中；裸凭据 token 仅在
    行含门卫词时才算，防 ISO9001 类误删）。"""
    if not text:
        return False
    # ①密码/口令类 + 值（含 是/为/修改为 变体）
    for m in STRONG_PASSWORD.finditer(text):
        colon_value, glued = m.group(1), m.group(2)
        if colon_value is not None:
            if colon_value and "已脱敏" not in colon_value:
                return True
        elif glued and mixed_alnum(glued):
            return True
    # ②VPN/堡垒机/账户 + [:：=] 值（已脱敏占位除外；产品名排除——生产实测
    # 「VPN:easy connect 账号：[已脱敏]」中 easy 为深信服 EasyConnect 产品名非凭据）
    for m in STRONG_ACCOUNT_COLON.finditer(text):
        v = m.group(1)
        if v and "已脱敏" not in v and v.lower().strip('.') not in (
                'easy', 'easyconnect', 'connect', 'client', 'vpn'):
            return True
    # ③角色词/账户·账号/用户名 无分隔粘连（值：混合/@/纯字母 ≥6）
    for m in ACCOUNT_NOSEP.finditer(text):
        if account_value_valid(m.group(2)):
            return True
    # ④斜杠对（密码段混合，不限 FTP 上下文）
    for m in SLASH_PAIR.finditer(text):
        if mixed_alnum(m.group(2)):
            return True
    # ⑤裸凭据 token（≥8 位混合）——仅行含门卫词（凭据上下文）时才算
    if BLOCK_GATE.search(text):
        for m in BARE_TOKEN.finditer(text):
            if mixed_alnum(m.group()):
                return True
    # ⑥裸账密对（空格分隔、无标签，任意行生效；安士 az abc123456、甘李 ganlee-dtms
    #   abc12345678 实测——账号段含字母、密码段 ≥8 位字母数字混合）
    for m in BARE_PAIR.finditer(text):
        if mixed_alnum(m.group(2)) and has_letter(m.group(1)):
            return True
    return False


def main():
    ap = argparse.ArgumentParser(description="存量明文凭据清洗（insight/knowledge/chat_message，块级上下文脱敏）")
    ap.add_argument("db", help="SQLite 库路径（生产默认 /home/mingdu/odyssey/data/odyssey.db）")
    ap.add_argument("--apply", action="store_true",
                    help="执行 UPDATE（缺省 dry-run，仅打印命中统计，不写库）")
    args = ap.parse_args()

    conn = sqlite3.connect(args.db)
    backup_path = os.path.join(os.path.dirname(os.path.abspath(args.db)), "backup_redact.log")
    total_scanned = total_hits = 0
    try:
        for table, pk, col, where in TARGETS:
            try:
                rows = conn.execute(
                    "SELECT %s, %s FROM %s %s" % (pk, col, table, where)).fetchall()
            except sqlite3.OperationalError as e:
                print("跳过 %s：%s" % (table, e))
                continue
            hits = 0
            backup_f = open(backup_path, "a", encoding="utf-8") if args.apply else None
            try:
                for rid, content in rows:
                    if content is None:
                        continue
                    total_scanned += 1
                    # 判定收窄：仅「明确凭据值形态」命中的行纳入清洗与统计——
                    # 单独「账号/用户名/租户」提及不算（普通描述提到账号太常见），
                    # 统计口径与 delete_tainted_insights 的删除判定一致
                    if not strong_hit(content):
                        continue
                    fixed = redact(content)
                    if fixed == content:
                        continue
                    hits += 1
                    if args.apply:
                        # 先备份原值（JSON Lines，含换行的原文整体进 JSON 字符串）再 UPDATE
                        backup_f.write(json.dumps(
                            {"table": table, "id": rid, "original": content},
                            ensure_ascii=False) + "\n")
                        conn.execute("UPDATE %s SET %s = ? WHERE %s = ?" % (table, col, pk),
                                     (fixed, rid))
            finally:
                if backup_f:
                    backup_f.close()
            total_hits += hits
            print("%-14s 扫描 %d 行，命中明确凭据形态 %d 行" % (table, len(rows), hits))

        print("合计：扫描 %d 行，命中 %d 行" % (total_scanned, total_hits))
        if args.apply:
            conn.commit()
            print("已写库，命中行原值已逐行追加备份：%s" % backup_path)
        else:
            print("dry-run 完成：未写库。核对统计后加 --apply 执行"
                  "（命中行原值会先逐行备份到 %s）" % backup_path)
    finally:
        conn.close()


if __name__ == "__main__":
    main()
