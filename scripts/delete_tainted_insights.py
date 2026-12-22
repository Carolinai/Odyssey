#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
凭据污染经验条目清理脚本（用户已明确授权删除）：IT 侧发现历史提炼语料含客户明文
VPN/堡垒机凭据（img.png 同期请求），对应工单提炼出的经验条目属凭据污染——
定位 → 备份 → 删除（用户将重新提炼）。

判定口径（v2 收窄——单独「账号/用户名/租户」提及不算，普通工单描述提到账号太常见）：
- 显式授权：--ticket-number 指定的工单号，其全部经验条目无条件纳入删除；
- 缺省（未指定工单号）：仅删除「经验正文 或 源工单描述」命中**明确凭据值形态**的条目——
  ①密码/口令类 + 值（[:：=] 分隔、无分隔粘连 ≥6 位字母数字混合、修改为/重置为 变体）
  ②VPN/堡垒机/账户 + [:：=] 值（地址或账密，已脱敏占位除外）
  ③邮箱粘连（账户·账号 + @域）
  ④斜杠分隔用户/密码对（密码段须字母+数字混合，路径 a/b/c 不误伤）；
- 评论命中**不**作为缺省删除依据（保守）；行级块上下文与生产脱敏器口径一致。

用法（在服务器上执行）：
    python3 scripts/delete_tainted_insights.py /home/mingdu/odyssey/data/odyssey.db
    python3 scripts/delete_tainted_insights.py /home/mingdu/odyssey/data/odyssey.db \
        --ticket-number 387074,387075 --apply
缺省 dry-run（仅打印待删清单）；--apply 时先逐条备份原值（JSON Lines 追加到
<库目录>/backup_insights_deleted.log）再 DELETE。删除后可由用户重新提炼
（提炼队列按「已解决且尚无经验」自动补齐）。
"""

import argparse
import json
import os
import re
import sqlite3

MASK = "[已脱敏]"

# 明确凭据值形态（v2 收窄判定——与脱敏器强形态一致；已脱敏占位不算命中）
STRONG_PASSWORD = re.compile(
    r'(?i)(?:密码|口令|pwd|passwd|password)(?:修改为|重置为|改为|设置为)?'
    r'(?:\s*[:：=][ \t]*(\S+)|([A-Za-z0-9@#$%^&!~_\-.]{6,}))')
STRONG_ACCOUNT = re.compile(
    r'(?i)(?:vpn账号|vpn用户名|堡垒机账号|堡垒机用户名|堡垒机|账户|vpn)'
    r'\d*\s*[:：=][ \t]*(\S+)'
    r'|(?:账户|账号|用户名)[A-Za-z0-9._%+\-]*@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}')
# 与 Java/redact_legacy 逐字对齐：账密对前缀须空白/行首（ONES 链接路径段 team/3HHnQbuG 不误报）
SLASH_PAIR = re.compile(r'(?<![A-Za-z0-9_/])([A-Za-z0-9.\-]{2,})/([A-Za-z0-9.\-!@#$%^&]{3,})')


def mixed_alnum(value):
    """值 token 是否字母与数字混合。"""
    has_letter = any(ch.isalpha() for ch in value)
    has_digit = any(ch.isdigit() for ch in value)
    return has_letter and has_digit


def _valid_password_value(value):
    """密码值校验：已脱敏占位除外；粘连形态须字母+数字混合（纯数字/纯字母不误伤）。"""
    if not value or "已脱敏" in value:
        return False
    return True


def _valid_account_value(value):
    """账户/堡垒机值校验：已脱敏占位除外；产品名排除（生产实测
    「VPN:easy connect 账号：[已脱敏]」中 easy 为深信服 EasyConnect 产品名非凭据）。"""
    if not value or "已脱敏" in value:
        return False
    return value.lower().strip('.') not in (
        'easy', 'easyconnect', 'connect', 'client', 'vpn')


def strong_hit(text):
    """明确凭据值形态命中判定（收窄口径）：密码/口令类值、VPN/堡垒机/账户+值、
    邮箱粘连、斜杠对（密码段字母+数字混合）；单独「账号/用户名/租户」提及不算。"""
    if not text:
        return False
    for m in STRONG_PASSWORD.finditer(text):
        colon_value, glued = m.group(1), m.group(2)
        if colon_value is not None:
            if _valid_password_value(colon_value):
                return True
        elif glued and mixed_alnum(glued):
            return True
    for m in STRONG_ACCOUNT.finditer(text):
        if m.group(1) and _valid_account_value(m.group(1)):
            return True
        if "@" in m.group(0):
            return True
    for m in SLASH_PAIR.finditer(text):
        if mixed_alnum(m.group(2)):  # 与 Java/redact_legacy 对齐：密码段须字母数字混合
            return True
    return False


def main():
    ap = argparse.ArgumentParser(description="凭据污染经验条目清理（定位→备份→删除，判定口径收窄 v2）")
    ap.add_argument("db", help="SQLite 库路径（生产默认 /home/mingdu/odyssey/data/odyssey.db）")
    ap.add_argument("--ticket-number", default="",
                    help="显式授权工单号（逗号分隔）——指定后严格只删这些工单的经验条目")
    ap.add_argument("--apply", action="store_true",
                    help="执行 DELETE（缺省 dry-run，仅打印待删清单，不写库）")
    args = ap.parse_args()

    force_numbers = {n.strip() for n in args.ticket_number.split(",") if n.strip()}
    conn = sqlite3.connect(args.db)
    backup_path = os.path.join(os.path.dirname(os.path.abspath(args.db)),
                               "backup_insights_deleted.log")
    rows = conn.execute(
        "SELECT i.id, i.ticket_uuid, i.content_md, t.number, t.description_text"
        " FROM insight i LEFT JOIN ticket t ON t.uuid = i.ticket_uuid").fetchall()

    tainted_rows = []
    for iid, ticket_uuid, content_md, number, description in rows:
        number_str = str(number) if number is not None else ""
        if force_numbers:
            # 显式授权模式：严格按 --ticket-number——指定工单的经验无条件纳入
            if number_str in force_numbers:
                tainted_rows.append((iid, ticket_uuid, number, content_md,
                                     "显式授权工单号 #" + number_str))
            continue
        # 缺省模式：仅删除 经验正文/源工单描述 命中明确凭据值形态的条目
        reasons = []
        if content_md and strong_hit(content_md):
            reasons.append("经验正文含明确凭据值形态")
        if description and strong_hit(description):
            reasons.append("源工单描述含明确凭据值形态")
        if reasons:
            tainted_rows.append((iid, ticket_uuid, number, content_md,
                                 "；".join(reasons)))

    print("扫描经验条目 %d 条，判定凭据污染 %d 条：" % (len(rows), len(tainted_rows)))
    for iid, ticket_uuid, number, content_md, reason in tainted_rows:
        print("  insight#%s（工单 #%s，uuid=%s）—— %s；正文前 80 字：%s"
              % (iid, number, ticket_uuid, reason,
                 (content_md or "")[:80].replace("\n", " ")))
    if not tainted_rows:
        print("（无污染条目）")
        return

    if not args.apply:
        print("\ndry-run 完成：未写库。核对清单后加 --apply 执行（原值先备份到 %s）" % backup_path)
        return

    with open(backup_path, "a", encoding="utf-8") as f:
        for iid, ticket_uuid, number, content_md, reason in tainted_rows:
            f.write(json.dumps({"insight_id": iid, "ticket_uuid": ticket_uuid,
                                "ticket_number": number, "reason": reason,
                                "content_md": content_md}, ensure_ascii=False) + "\n")
    for iid, _, _, _, _ in tainted_rows:
        conn.execute("DELETE FROM insight WHERE id = ?", (iid,))
    conn.commit()
    print("\n已删除 %d 条污染经验（原值逐条备份到 %s）；可由用户重新提炼自动补齐"
          % (len(tainted_rows), backup_path))


if __name__ == "__main__":
    main()
