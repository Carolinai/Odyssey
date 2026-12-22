# -*- coding: utf-8 -*-
"""沙盘端到端自检：在一个临时目录里跑完整链路（抽取→继承→聚合→图→docx），
不碰仓库里的正式产物。用于验证 refresh.py --commit 这一条路真的能走通。

用法：python analysis/_selftest_e2e.py
"""
import csv
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
FIELDS = ["time", "type", "user", "userId", "projectKey", "sessionKey", "question",
          "branches", "model", "toolCalls", "answerChars", "elapsedMs", "status",
          "toolTrace", "note", "attachmentIds"]


def main():
    tmp = Path(tempfile.mkdtemp(prefix="wms-e2e-"))
    dest = tmp / "analysis"
    dest.mkdir()
    for name in os.listdir(str(HERE)):
        if name.endswith(".py"):
            shutil.copy2(str(HERE / name), str(dest / name))
    for name in ("prod.tsv", "categories.tsv", "audit_meta.json"):
        shutil.copy2(str(HERE / name), str(dest / name))

    # 用旧明细反造一份"服务器下载回来的审计日志"
    rows = list(csv.DictReader(open(str(HERE / "prod.tsv"), encoding="utf-8"), delimiter="\t"))
    audit = tmp / "audit"
    audit.mkdir()
    by_day = {}
    for r in rows:
        by_day.setdefault(r["time"][:10], []).append(
            "\t".join(str(r.get(f, "")) for f in FIELDS))
    for d, lines in by_day.items():
        (audit / ("%s.log" % d)).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("沙盘：%s（%d 条提问 / %d 天）" % (tmp, len(rows), len(by_day)))

    res = subprocess.run([sys.executable, str(dest / "refresh.py"),
                          "--audit", str(audit), "--commit"],
                         cwd=str(tmp), capture_output=True, text=True, encoding="utf-8")
    out = (res.stdout or "") + (res.stderr or "")
    print(out[-4000:])

    got = ["report.md", "summary.tsv", "ledger.tsv", "stats.json",
           "chart-questions.png", "WMS智能问答项目效益汇报（精简版）.docx",
           "WMS智能问答项目运行情况与效益汇报.docx"]
    miss = [g for g in got if not (dest / g).exists()]
    print("产物齐备：%s" % ("是" if not miss else "缺 %s" % miss))
    if dest.exists():
        print("沙盘保留在 %s（看完可删）" % tmp)
    return 0 if (res.returncode == 0 and not miss) else 1


if __name__ == "__main__":
    sys.exit(main())