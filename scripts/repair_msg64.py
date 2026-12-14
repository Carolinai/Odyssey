#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
一次性数据修复脚本：生产 msg#64（ZP001 会话）围栏错位。

背景：该消息含 ``````sql（六反引号——模型连敲 6 个，被 parity 计数当 2 个骗过守卫）
+ 多处连续开栏，整篇 markdown 围栏错位、尾部落入未闭合兜底渲染成一大块。

修复动作：
1. 归一化：所有行首 ≥4 连续反引号的围栏行折叠为恰好 3（``````sql → ```sql）；
2. 自动配对：walk 全部围栏行维护开/闭状态——已在围栏内又遇开栏（带语言标注）时，
   在其前插入一行 ``` 闭合悬空块；行内无语言标注的 ``` 按开/关切换；
3. 配平校验：修复后 ``` 计数必须为偶，奇数则放弃并报告（不写库）；
4. 打印修复动作清单（每处归一化/插入闭合的行号）。

用法（在服务器上执行）：
    python3 scripts/repair_msg64.py /home/mingdu/odyssey/data/odyssey.db           # dry-run
    python3 scripts/repair_msg64.py /home/mingdu/odyssey/data/odyssey.db --apply   # 备份并 UPDATE
原值恒先备份到 <库目录>/backup_msg64.md（可用 --backup 覆盖路径，缺省即
/home/mingdu/odyssey/data/backup_msg64.md）；dry-run 也写备份，便于人工比对。
"""

import argparse
import os
import re
import sqlite3
import sys

FENCE = "```"

# 归一化正则：行首（允许空格/Tab 缩进）≥4 连续反引号 → 恰好 3（不碰行内反引号）
LONG_FENCE_LINE = re.compile(r'^([ \t]*)`{4,}')
# 围栏行识别：strip 后以 ≥3 连续反引号开头
FENCE_LINE = re.compile(r'^`{3,}(.*)$')


def normalize(lines):
    """归一化：行首 ≥4 连续反引号折叠为恰好 3。返回 (新行列表, 动作清单)。"""
    out, actions = [], []
    for i, line in enumerate(lines, 1):
        new = LONG_FENCE_LINE.sub(lambda m: m.group(1) + FENCE, line)
        if new != line:
            actions.append((i, "归一化", "行首长围栏折叠为 3：%r → %r" % (line.strip()[:32], new.strip()[:32])))
        out.append(new)
    return out, actions


def pair(lines):
    """自动配对：维护开/闭状态；围栏内又遇带语言标注开栏时前置插入闭合。返回 (新行列表, 动作清单)。"""
    out, actions = [], []
    in_fence = False
    for i, line in enumerate(lines, 1):
        m = FENCE_LINE.match(line.strip())
        if m is None:
            out.append(line)
            continue
        has_lang = bool(m.group(1).strip())
        if in_fence and has_lang:
            # 悬空块收口：前置插入一行闭合，当前行作为新开栏（状态保持围栏内）
            out.append(FENCE)
            actions.append((i, "插入闭合", "已在围栏内又遇开栏（%s），其前插入一行 ```" % m.group(1).strip()[:16]))
            out.append(line)
        else:
            out.append(line)
            # 无语言标注的 ``` 按开/关切换；非围栏态遇带语言标注行 = 开栏
            in_fence = not in_fence
    if in_fence:
        out.append(FENCE)
        actions.append((len(lines) + 1, "插入闭合", "文末围栏未闭合，末尾追加一行 ```"))
    return out, actions


def fence_parity(text):
    """与后端 MdUtil 同口径：统计 ``` 子串出现次数。"""
    count, idx = 0, 0
    while True:
        idx = text.find(FENCE, idx)
        if idx < 0:
            return count
        count += 1
        idx += len(FENCE)


def main():
    ap = argparse.ArgumentParser(description="msg#64 围栏错位修复（ZP001 会话，chat_message.id=64）")
    ap.add_argument("db", help="SQLite 库路径（生产默认 /home/mingdu/odyssey/data/odyssey.db）")
    ap.add_argument("--apply", action="store_true", help="执行 UPDATE（缺省 dry-run，仅备份并打印动作清单）")
    ap.add_argument("--backup", default=None, help="原值备份路径（缺省 <库目录>/backup_msg64.md）")
    args = ap.parse_args()

    conn = sqlite3.connect(args.db)
    try:
        row = conn.execute(
            "SELECT session_id, content_md FROM chat_message WHERE id = 64").fetchone()
        if row is None or row[1] is None:
            print("未找到 msg#64 或 content_md 为空，查询结果：", row)
            sys.exit(1)
        session_id, original = row
        print("已定位 msg#64（session_id=%s，原文 %d 字符，围栏计数 %d）"
              % (session_id, len(original), fence_parity(original)))

        backup = args.backup or os.path.join(
            os.path.dirname(os.path.abspath(args.db)), "backup_msg64.md")
        with open(backup, "w", encoding="utf-8") as f:
            f.write(original)
        print("原值已备份：%s" % backup)

        lines = original.split("\n")
        lines, norm_actions = normalize(lines)
        lines, pair_actions = pair(lines)
        fixed = "\n".join(lines)
        actions = norm_actions + pair_actions

        print("\n修复动作清单（共 %d 处）：" % len(actions))
        if not actions:
            print("  （无需修复：未发现长围栏/悬空开栏）")
        for no, kind, desc in actions:
            print("  行 %d [%s] %s" % (no, kind, desc))

        parity = fence_parity(fixed)
        print("\n配平校验：修复后 ``` 计数 = %d（必须为偶）" % parity)
        if parity % 2 != 0:
            print("配平校验失败：围栏计数为奇，放弃修复（未写库，原值备份已保留，请人工核对）")
            sys.exit(2)
        print("配平校验通过。")

        if not args.apply:
            print("\ndry-run 完成：未写库。核对动作清单后加 --apply 执行 UPDATE。")
            return
        conn.execute("UPDATE chat_message SET content_md = ? WHERE id = 64", (fixed,))
        conn.commit()
        print("\n已更新 chat_message.id=64（session_id=%s，修复后 %d 字符）"
              % (session_id, len(fixed)))
    finally:
        conn.close()


if __name__ == "__main__":
    main()
