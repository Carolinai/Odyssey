# -*- coding: utf-8 -*-
"""把待分类清单切成若干块，供分类器逐块判。

pending.tsv 已经带好了"同一会话上一条提问"，这里只做切块与长文本压缩。
每块输出 pending-chunks/pchunk-NN.tsv，列：
  idx \t session \t prev_question \t question

用法：
  python make_pending_chunks.py                          # 用本目录的 pending.tsv，块数按条数自动定
  python make_pending_chunks.py <pending.tsv> <输出目录> <块数>
每块约 160 条 —— 再多单个判定单元就看不住上下文了，再少只是徒增块数。
"""
import csv
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from paths import p  # noqa: E402

HEAD, TAIL = 700, 250
PER_CHUNK = 160


def compact(q, head=HEAD, tail=TAIL):
    q = " ".join(q.split())
    if len(q) <= head + tail:
        return q
    return q[:head] + " …〔中略〕… " + q[-tail:]


def main(src, outdir, nchunks):
    rows = list(csv.DictReader(open(src, encoding="utf-8"), delimiter="\t"))
    out = Path(outdir)
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("pchunk-*.tsv"):
        old.unlink()
    if not rows:
        print("没有待分类的提问（pending.tsv 只有表头），不用切块。")
        return
    per = (len(rows) + nchunks - 1) // nchunks
    for c in range(nchunks):
        part = rows[c * per:(c + 1) * per]
        if not part:
            continue
        p = out / ("pchunk-%02d.tsv" % (c + 1))
        with open(p, "w", encoding="utf-8", newline="") as fh:
            fh.write("idx\tsession\tprev_question\tquestion\n")
            for r in part:
                fh.write("%s\t%s\t%s\t%s\n" % (
                    r["idx"], r["session"],
                    compact(r["prev_question"], 300, 120),
                    compact(r["question"])))
        print("%s  %s-%s  共 %d 条  %.0fKB" % (
            p.name, part[0]["idx"], part[-1]["idx"], len(part), p.stat().st_size / 1024))
    print("total %d" % len(rows))


if __name__ == "__main__":
    src = sys.argv[1] if len(sys.argv) > 1 else p("pending.tsv")
    outdir = sys.argv[2] if len(sys.argv) > 2 else p("pending-chunks")
    n = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    if n <= 0:
        total = max(1, sum(1 for _ in open(src, encoding="utf-8")) - 1)
        n = max(1, -(-total // PER_CHUNK))
    main(src, outdir, n)
