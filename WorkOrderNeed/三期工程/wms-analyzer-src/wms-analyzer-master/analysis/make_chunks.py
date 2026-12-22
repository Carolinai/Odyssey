# -*- coding: utf-8 -*-
"""把提问切成若干块交给分类器；每条带上"同一会话里上一条提问"作为上下文。

追问（继续 / 输出完整的SQL / 代码展示一下…）本身没有信息量，只有看上一句才知道在追什么，
所以上下文必须跟着走，不能让分类器孤立地看一行。

输出：analysis/chunks/chunk-01.tsv ~ chunk-NN.tsv
列：idx \t 会话 \t 上一条提问(截断) \t 本条提问(长文本按头600尾200保留)
"""
import csv
import sys
from collections import defaultdict
from pathlib import Path

HEAD, TAIL = 600, 200


def compact(q, head=HEAD, tail=TAIL):
    q = " ".join(q.split())
    if len(q) <= head + tail:
        return q
    return q[:head] + " …〔中略〕… " + q[-tail:]


def main(src, outdir, nchunks):
    rows = list(csv.DictReader(open(src, encoding="utf-8"), delimiter="\t"))
    prev = {}
    for i, r in enumerate(rows, 1):
        r["idx"] = i
        sk = r["sessionKey"]
        r["prev"] = prev.get(sk, "")
        prev[sk] = compact(r["question"], 300, 100)

    out = Path(outdir)
    out.mkdir(parents=True, exist_ok=True)
    per = (len(rows) + nchunks - 1) // nchunks
    for c in range(nchunks):
        part = rows[c * per:(c + 1) * per]
        if not part:
            continue
        p = out / ("chunk-%02d.tsv" % (c + 1))
        with open(p, "w", encoding="utf-8", newline="") as fh:
            fh.write("idx\tsession\tprev_question\tquestion\n")
            for r in part:
                fh.write("%d\t%s\t%s\t%s\n" % (
                    r["idx"], r["sessionKey"][:8],
                    r["prev"].replace("\t", " "), compact(r["question"]).replace("\t", " ")))
        print("%s  行 %d-%d  共 %d 条  %.0fKB" % (
            p.name, part[0]["idx"], part[-1]["idx"], len(part), p.stat().st_size / 1024))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], int(sys.argv[3]))
