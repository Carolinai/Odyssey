#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
存量明文凭据清洗脚本（IT 侧警告整改）：扫历史库里的明文 VPN/堡垒机账号口令，
按 SensitiveDataSanitizer 同规则脱敏后写回。

扫描范围：
- insight.content_md（经验提炼产物）
- knowledge.content_md（排查知识条目）
- chat_message.content_md（role=user/assistant 的会话消息）

规则与后端 SensitiveDataSanitizer 一致（块级上下文脱敏，v2 升级）：
- 逐行 walk：行含密码类词/VPN/堡垒机/账号/用户名/租户任一 → 进入凭据块模式；
- 块内连续非空行延续上下文（直到空行）——块内脱：URL（堡垒机地址暴露内网拓扑）、
  IP:端口（生产环境地址）、标签值段（账号/用户名/租户/密码类 [:：=] 值，值段保守
  整段替换、段首已 [已脱敏] 则原样）；
- 空行 = 块结束；块外行一律不动（正常 BUG 描述/飞书链接不受影响）；
- 幂等：已脱敏文本再跑不变。

用法（在服务器上执行）：
    python3 scripts/redact_legacy.py /home/mingdu/odyssey/data/odyssey.db           # dry-run：仅打印命中统计
    python3 scripts/redact_legacy.py /home/mingdu/odyssey/data/odyssey.db --apply   # 备份原值后 UPDATE
命中行的原值逐行以 JSON Lines 追加备份到 <库目录>/backup_redact.log
（{"table","id","original"}），便于审计与回滚。规则升级后可对已清洗过的库重跑
（幂等，本次升级新增的 URL/块级形态会被补上）。
"""

import argparse
import json
import os
import re
import sqlite3

MASK = "[已脱敏]"

# 与后端 SensitiveDataSanitizer 同规则（正则逐字对齐，块级上下文脱敏 v4：账户变体+组合标签任意位置）
BLOCK_GATE = re.compile(r'密码|口令|pwd|passwd|password|vpn|堡垒机|账户|账号|用户名|租户',
                        re.IGNORECASE)
URL_VALUE = re.compile(r'https?://[^\s|｜]+')
IP_VALUE = re.compile(r'\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?')
BLOCK_LABEL = re.compile(
    r'(?i)(?:(?:vpn|堡垒机)?(?:账户|账号|用户名|租户)|(?:密码|口令|pwd|passwd|password))'
    r'\d*\s*[:：=][ \t　 ]*')
TABLE_DELIMS = "|｜"
# 无分隔符凭据值字符集（不含中文——「密码本/账号体系」等中文词组合天然不匹配）
NOSEP_CHARS = r'[A-Za-z0-9@#$%^&!~_\-]'
# 「账号密码」组合标签（密码本身含空格）：行内任意位置，标签后到行尾/竖线整段替换
# 空白类含全角空格/不间断空格（python \s 虽已覆盖，显式写出与 Java 对齐）
ACCOUNT_PASSWORD_COMBO = re.compile(r'账号密码[\s　 ]+([^|｜]*)')
# 无分隔符密码/账户·账号（值须字母+数字混合，后置过滤）
# （值段切分/标签锚定的空白类均含全角空格——与后端一致，生产快照实测教训）
PASSWORD_NOSEP = re.compile(r'((?:密码|口令|pwd|passwd|password))(' + NOSEP_CHARS + r'{6,})',
                            re.IGNORECASE)
ACCOUNT_NOSEP = re.compile(r'((?:账户|账号|用户名))(' + NOSEP_CHARS + r'{3,})')

# 扫描目标：(表, 主键列, 内容列, 附加 WHERE)
TARGETS = [
    ("insight", "id", "content_md", ""),
    ("knowledge", "id", "content_md", ""),
    ("chat_message", "id", "content_md", "WHERE role IN ('user', 'assistant')"),
]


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


def mixed_alnum(value):
    """值 token 是否字母与数字混合（无分隔符凭据的误伤防线：纯数字/纯字母不脱）。"""
    has_letter = any(ch.isalpha() for ch in value)
    has_digit = any(ch.isdigit() for ch in value)
    return has_letter and has_digit


def apply_mixed_token(line, pattern):
    """逐匹配应用：值 token 须字母+数字混合才替换（标签 group(1) 保留），否则原样跳过。"""
    out, last, replaced = [], 0, False
    for m in pattern.finditer(line):
        if not mixed_alnum(m.group(2)):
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
    """无分隔符形态（img_2 漏网）：账号/用户名紧跟 ≥3 位、密码类紧跟 ≥6 位
    字母数字混合 token（如 账号md2 / 密码Aa123456）→ 标签保留、值脱敏。"""
    r = apply_mixed_token(part, ACCOUNT_NOSEP)
    return apply_mixed_token(r, PASSWORD_NOSEP)


def redact_block_line(line):
    """凭据块内单行：「账号密码」组合标签（行内任意位置，最先执行）→ URL/IP →
    竖线切分逐段标签值脱敏 → 无分隔符形态。"""
    # 「账号密码」组合标签最先执行且行内任意位置匹配（生产实测缺口：组合标签后还
    # 跟着 堡垒机： 等其他标签时会漏触发）：标签保留、其后到行尾/竖线整段替换
    r = ACCOUNT_PASSWORD_COMBO.sub("账号密码 " + MASK, line)
    r = URL_VALUE.sub(MASK, r)
    r = IP_VALUE.sub(MASK, r)
    parts = re.split(r'((?<=[|｜])|(?=[|｜]))', r)
    out = []
    for p in parts:
        if p in (TABLE_DELIMS[0], TABLE_DELIMS[1]):
            out.append(p)
        else:
            out.append(apply_no_sep_credential(redact_block_part(p)))
    return "".join(out)


def redact(text):
    """块级上下文脱敏入口：逐行 walk + 凭据块状态机；null/空归一为空串；幂等。"""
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
        out.append(redact_block_line(line) if in_block else line)
    return "\n".join(out)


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
            print("%-14s 扫描 %d 行，命中含凭据 %d 行" % (table, len(rows), hits))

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
