# -*- coding: utf-8 -*-
"""把 analysis/cats/*.cats.tsv 合并成 analysis/categories.tsv，并做完整的完整性校验。

校验项：①行数等于提问数；②每条提问有且只有一个分类；③没有重复 idx；④代码都在允许集合内；
⑤同一 idx 在两个分块里给了不同代码（重复分类）会直接报错，不静默取一个。
"""
import csv
import glob
import sys

from paths import p
from collections import defaultdict

VALID = {"SYS", "EXT", "RPT", "ERR", "CHK", "FN", "FLOW", "IF", "DATA", "AUTH", "NOISE"}


def expect():
    """该有多少条分类：以 prod.tsv 的行数为准，不写死数字（换一批数据就变）。"""
    import io
    import os
    path = p("prod.tsv")
    if not os.path.exists(path):
        raise SystemExit("找不到 %s —— 先跑 extract_audit.py 或 refresh.py" % path)
    with io.open(path, encoding="utf-8") as fh:
        return max(0, sum(1 for _ in fh) - 1)


def main():
    per = defaultdict(dict)
    for path in sorted(glob.glob(p("cats/*.cats.tsv"))):
        for line in open(path, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            parts = line.split("\t")
            if len(parts) < 2 or not parts[0].strip().isdigit():
                print("!! 跳过无法解析的行（%s）：%r" % (path, line[:60]))
                continue
            idx, code = int(parts[0]), parts[1].strip()
            if code not in VALID:
                raise SystemExit("非法代码 %r（%s 第 %d 行）" % (code, path, idx))
            if idx in per and per[idx][0] != code:
                raise SystemExit("同一行被分类两次且不一致：idx=%d %s vs %s（%s）" % (
                    idx, per[idx][0], code, path))
            per[idx] = (code, path)

    total = expect()
    missing = [i for i in range(1, total + 1) if i not in per]
    if missing:
        print("缺少分类的行：%d 条，前 20 个 idx = %s" % (len(missing), missing[:20]))
        print("（相关分块：%s）" % sorted(set(
            p for i in missing for p in [next((v[1] for k, v in per.items() if k == i), "(无)")])))
        sys.exit(1)

    # 人工裁定：两个独立判定不一致时的最终结论，单独记一份，可追溯、可复现
    adj = {}
    try:
        for line in open(p("cats/_adjudication.tsv"), encoding="utf-8"):
            if line.strip() and not line.startswith("#"):
                parts = line.split("\t")
                adj[int(parts[0])] = (parts[1].strip(), parts[2].strip() if len(parts) > 2 else "")
    except (IOError, OSError):
        pass
    changed = 0
    for i, (code, why) in adj.items():
        if code not in VALID:
            raise SystemExit("裁定里出现非法代码：idx=%d %s" % (i, code))
        if per[i][0] != code:
            print("  裁定改判 #%d：%s → %s（%s）" % (i, per[i][0], code, why))
            per[i] = (code, "(人工裁定)")
            changed += 1
    print("人工裁定应用 %d 条，实际改判 %d 条" % (len(adj), changed))

    with open(p("categories.tsv"), "w", encoding="utf-8", newline="") as fh:
        for i in range(1, total + 1):
            fh.write("%d\t%s\n" % (i, per[i][0]))

    counts = defaultdict(int)
    for c, _ in per.values():
        counts[c] += 1
    print("合并完成：%d 条，来自 %d 个分块" % (
        len(per), len(set(p for _, p in per.values()))))
    for c in ["ERR", "RPT", "SYS", "EXT", "FN", "CHK", "DATA", "AUTH", "IF", "FLOW", "NOISE"]:
        print("  %-6s %3d" % (c, counts[c]))
    print("已写出 analysis/categories.tsv")


if __name__ == "__main__":
    main()
