# -*- coding: utf-8 -*-
"""自检：把现有 prod.tsv 反向写成审计日志，再用 refresh.py 读回来，
验证「旧分类能不能一条不落地继承」。不改任何正式产物。

用法：python analysis/_selftest_refresh.py
"""
import csv
import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
FIELDS = ["time", "type", "user", "userId", "projectKey", "sessionKey", "question",
          "branches", "model", "toolCalls", "answerChars", "elapsedMs", "status",
          "toolTrace", "note", "attachmentIds"]


def main():
    rows = list(csv.DictReader(open(str(HERE / "prod.tsv"), encoding="utf-8"), delimiter="\t"))
    tmp = Path(tempfile.mkdtemp(prefix="audit-selftest-"))
    by_day = {}
    for r in rows:
        by_day.setdefault(r["time"][:10], []).append(
            "\t".join(str(r.get(f, "")) for f in FIELDS))
    for d, lines in by_day.items():
        (tmp / ("%s.log" % d)).write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("已把 %d 条提问写成 %d 个日志文件：%s" % (len(rows), len(by_day), tmp))

    res = subprocess.run([sys.executable, str(HERE / "refresh.py"), "--audit", str(tmp)],
                         cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8")
    out = (res.stdout or "") + (res.stderr or "")
    print(out)
    ok = (("命中 %d 条" % len(rows)) in out and "待分类 0 条" in out)
    print("自检结果：%s" % ("通过（旧分类全量继承，指纹口径可用）" if ok else "失败"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())