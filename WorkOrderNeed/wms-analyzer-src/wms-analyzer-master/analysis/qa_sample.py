# -*- coding: utf-8 -*-
"""抽检：按类型分层各抽几条，打印出来给人核对分类对不对。

用法：python qa_sample.py [每类条数]
（读本目录的 ledger.tsv，跑完 refresh.py --commit 才有）
"""
import csv
import random
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from paths import p  # noqa: E402

n = int(sys.argv[1]) if len(sys.argv) > 1 else 3
random.seed(20261026)

rows = list(csv.DictReader(open(p("ledger.tsv"), encoding="utf-8"), delimiter="\t"))
by = defaultdict(list)
for r in rows:
    by[r["cat"]].append(r)

order = ["ERR", "RPT", "SYS", "EXT", "FN", "CHK", "DATA", "AUTH", "IF", "FLOW", "NOISE"]
for c in order:
    sub = by.get(c, [])
    if not sub:
        continue
    pick = random.sample(sub, min(n, len(sub)))
    print("=" * 100)
    print("【%s】共 %d 条，抽检 %d 条" % (c, len(sub), len(pick)))
    for r in pick:
        print("  #%s [%s] %s | %s" % (
            r["idx"], r["time"][5:16], r["user"], " ".join(r["question"].split())[:150]))
