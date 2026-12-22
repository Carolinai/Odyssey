# -*- coding: utf-8 -*-
"""数据更新器：拿新下载的审计日志，重算汇报要的全部数字。

为什么不用 idx 继承旧分类：审计日志按日期一天一个文件，新数据只会往后追加，
但"追加"这件事只要文件顺序或条数有一点变化，idx 就会整体错位。所以这里用
**内容指纹**（时间 + 账号 + 会话 + 问题正文）把旧分类搬过来 —— 一条提问的身份
只由这四个字段决定，跟它排第几行无关。

用法（在哪个目录跑都行，产物落在脚本所在目录）：
  # 第一步：只看差异，不动任何正式产物
  python refresh.py --audit D:\audit

  # 第二步：新版问题分类补齐后，落盘并重新出全部产物
  python refresh.py --audit D:\audit --commit

产物（与本脚本同目录）：
  prod.tsv            提问明细（全量，重新抽取）
  categories.tsv      分类（旧行继承、新行补齐后写入）
  pending.tsv         新提问里**还没有分类**的那些（交给人/AI 判，格式与 chunks 一致）
  report.md / summary.tsv / ledger.tsv / stats.json / chart-questions.png / docx
"""
import argparse
import csv
import filecmp
import hashlib
import os
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE))

import extract_audit  # noqa: E402
from paths import p  # noqa: E402

FIELDS = extract_audit.FIELDS + ["modelSec", "rounds", "toolSec", "syncSec"]


def norm_q(q):
    """问题正文归一：去掉双引号、把连续空白压成一个空格。

    早期那批明细是别处导出的，正文里的引号被吞掉了（`reallocMode 的枚举是什么`
    vs 日志里的 `"reallocMode" 的枚举是什么`）—— 不归一就有几条老提问认不回来、
    被当成新问题重新分类。
    """
    return " ".join(q.replace('"', "").split())


def key_of(r):
    """一条提问的身份：时间 + 账号 + 会话 + 问题正文的指纹。"""
    raw = "\x1f".join([r["time"], r["user"], r["sessionKey"], norm_q(r["question"])])
    return hashlib.sha1(raw.encode("utf-8")).hexdigest()


def rows_from_audit(audit_dir):
    rows = [extract_audit.clean(r) for r in extract_audit.read_dir(audit_dir) if r["type"] == "ask"]
    for r in rows:
        r["_key"] = key_of(r)
    rows.sort(key=lambda r: (r["time"], r["_key"]))
    return rows


def load_old(prod_path, cat_path):
    """旧明细 + 旧分类 → (key -> code, 旧明细行)。"""
    if not (os.path.exists(prod_path) and os.path.exists(cat_path)):
        return {}, []
    old = list(csv.DictReader(open(prod_path, encoding="utf-8"), delimiter="\t"))
    codes = {}
    for line in open(cat_path, encoding="utf-8"):
        line = line.rstrip("\n")
        if line.strip():
            a, b = line.split("\t")[:2]
            codes[int(a)] = b.strip()
    got = {}
    for i, r in enumerate(old, 1):
        if i in codes:
            got[key_of(r)] = codes[i]
    return got, old


def load_filled(cats_dir):
    """本轮新补的分类：`analysis/cats/new-*.cats.tsv`，一行 `idx <TAB> CODE`。

    只认 `new-` 前缀的文件：`analysis/cats/` 里原有的 `chunk-*.cats.tsv` 是按**旧编号**
    （旧明细 686 行）写的 idx，混进来会张冠李戴。旧行的分类一律按内容指纹继承。
    """
    got = {}
    d = Path(cats_dir)
    if not d.is_dir():
        return got
    for path in sorted(d.glob("new-*.cats.tsv")):
        # utf-8-sig：有的编辑器写文件会带 BOM，带 BOM 时第一个 idx 会变成 "\ufeff2257"
        for line in path.read_text(encoding="utf-8-sig").splitlines():
            f = line.rstrip("\n").split("\t")
            if len(f) < 2 or not f[0].strip().isdigit():
                continue
            got[int(f[0])] = f[1].strip()
    return got


def archive_filled(cats_dir):
    """这一轮用掉的 `new-*.cats.tsv` 收进 cats/used/。

    它们是按**这一轮的行号**写的；留在这儿、下一轮又往后追加了提问，行号一漂就可能套到
    别的提问上。落进 categories.tsv 之后它们就完成使命了，但别删 —— 那是分类的原始记录。
    """
    d = Path(cats_dir)
    used = d / "used"
    moved = 0
    for path in sorted(d.glob("new-*.cats.tsv")):
        used.mkdir(parents=True, exist_ok=True)
        shutil.move(str(path), str(used / path.name))
        moved += 1
    if moved:
        print("      本轮用过的 %d 个 new-*.cats.tsv 已归档到 cats/used/" % moved)


def merge_with_old(rows, old_rows, audit_days):
    """只下载了新增日志时，把旧明细里那些天补回来 —— 少了这一步，重算会把历史抹掉。"""
    covered = set(audit_days)
    have = set(r["_key"] for r in rows)
    added = 0
    for r in old_rows:
        if r["time"][:10] in covered:
            continue                    # 这天日志在手，以重新抽取的为准
        r = dict(r)
        r["_key"] = key_of(r)
        if r["_key"] in have:
            continue
        r["_from_old"] = "1"
        rows.append(r)
        have.add(r["_key"])
        added += 1
    if added:
        rows.sort(key=lambda x: (x["time"], x["_key"]))
        print("      旧明细补回 %d 条（这些天的日志没在新目录里）" % added)
    return rows


def write_prod(rows, path):
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write("\t".join(FIELDS) + "\n")
        for r in rows:
            fh.write("\t".join(str(r.get(c, "")) for c in FIELDS) + "\n")


def write_pending(rows, path):
    """没有分类的那些，按 chunks 的形状输出（带同一会话的上一条，追问才看得懂）。"""
    prev = {}
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write("line\tidx\tsession\ttime\tprev_question\tquestion\n")
        for i, r in enumerate(rows, 1):
            sk = r["sessionKey"]
            p = prev.get(sk, "")
            prev[sk] = " ".join(r["question"].split())[:300]
            fh.write("%d\t%s\t%s\t%s\t%s\t%s\n" % (
                i, r["idx"], sk[:8], r["time"][:16],
                p.replace("\t", " "), " ".join(r["question"].split()).replace("\t", " ")))


def write_meta(audit_dir, path):
    """非提问记录与外挂数（配置变更、附件、标注、代码安全告警…）：汇报的"数据来源"那一段要用。

    这些是**行级**的事实，只在审计日志里，重算明细时不会带上 —— 不刷这一份，
    汇报里就会出现"解析 697 行、非提问 -1873 条"这种旧元数据算出来的负数。
    """
    import json
    rows = extract_audit.read_dir(audit_dir)
    asks = [r for r in rows if r["type"] == "ask"]
    other = {}
    for r in rows:
        if r["type"] != "ask":
            other[r["type"]] = other.get(r["type"], 0) + 1
    meta = {
        "raw_lines": len(rows),
        "asks": len(asks),
        "types": other,
        "marks": other.get("ask_mark", 0),
        "alerts": sum(1 for r in asks if "代码安全告警" in r["note"]),
        "attachments": sum(1 for r in asks if r["attachmentIds"]),
        "files": len(list(Path(audit_dir).glob("*.log"))),
    }
    with open(path, "w", encoding="utf-8") as fh:
        json.dump(meta, fh, ensure_ascii=False, indent=1)
    return meta


def pick_python():
    """出 Word 那两步要 python-docx；本机 3.14 没装、随 DSH 带的 3.12 有。
    谁装得全就用谁跑，避免"前面都算对了、最后一步 ImportError"。"""
    import subprocess
    cands = [sys.executable]
    env = os.environ.get("WMS_PYTHON")
    if env:
        cands.insert(0, env)
    cands += [
        r"C:\Users\suyd\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe",
        "python3", "python",
    ]
    seen = set()
    for c in cands:
        if not c or c in seen:
            continue
        seen.add(c)
        try:
            r = subprocess.run([c, "-c", "import docx, PIL"], capture_output=True)
            if r.returncode == 0:
                return c
        except OSError:
            continue
    return sys.executable


def run(script, *args, py=None):
    cmd = [py or sys.executable, str(HERE / script)] + [str(a) for a in args]
    print("  $ python %s %s" % (script, " ".join(str(a) for a in args)))
    res = subprocess.run(cmd, cwd=str(HERE))
    if res.returncode:
        raise SystemExit("!! %s 失败（退出码 %d）" % (script, res.returncode))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--audit", default=p("incoming/audit"),
                    help="新下载的审计日志目录（也可以直接指向一个日后新增的日志文件）")
    ap.add_argument("--commit", action="store_true", help="落盘并重新生成全部产物")
    args = ap.parse_args()

    audit = Path(args.audit)
    if not audit.is_absolute():
        audit = ROOT / audit
    if not audit.exists():
        raise SystemExit("找不到审计日志目录：%s" % audit)
    if audit.is_file():
        tmp = audit.parent
        audit = tmp

    prod = HERE / "prod.tsv"
    cats = HERE / "categories.tsv"

    print("[1/5] 读审计日志：%s" % audit)
    rows = rows_from_audit(audit)
    if not rows:
        raise SystemExit("这个目录里没有 ask 行，先确认下载的是 data/audit/*.log")
    print("      提问 %d 条，%s ～ %s，%d 天" % (
        len(rows), rows[0]["time"][:10], rows[-1]["time"][:10],
        len(set(r["time"][:10] for r in rows))))

    print("[2/5] 继承旧分类：%s" % cats.name)
    old, old_rows = load_old(str(prod), str(cats))
    audit_days = set(r["time"][:10] for r in rows)
    rows = merge_with_old(rows, old_rows, audit_days)
    fresh = load_filled(HERE / "cats")
    hit = miss = filled = 0
    for i, r in enumerate(rows, 1):
        r["idx"] = i
        code = old.get(r["_key"])
        if code:
            r["cat"] = code
            hit += 1
        elif i in fresh:
            r["cat"] = fresh[i]
            filled += 1
        else:
            r["cat"] = ""
            miss += 1
    print("      命中 %d 条、新补 %d 条、待分类 %d 条（旧库共 %d 条）"
          % (hit, filled, miss, len(old)))

    pending = [r for r in rows if not r["cat"]]
    pend_path = HERE / "pending.tsv"
    write_pending(pending, str(pend_path))
    print("[3/5] 待分类 %d 条 → pending.tsv" % len(pending))

    # 已分类的部分先写成正式文件（新行 = 旧的最高代码之外，先占位成待补）
    if not args.commit:
        print("[4/5] 未加 --commit：只报告，不动正式产物。")
        if pending:
            by_day = {}
            for r in pending:
                d = r["time"][:10]
                by_day[d] = by_day.get(d, 0) + 1
            print("      新提问按天：")
            for d in sorted(by_day):
                print("        %s  %d" % (d, by_day[d]))
        print("[5/5] 下一步：补齐 pending.tsv 的分类后加 --commit 重跑。")
        return

    if pending:
        raise SystemExit(
            "还有 %d 条没有分类（pending.tsv），补齐后再 --commit" % len(pending))

    print("[4/5] 落盘 prod.tsv / categories.tsv")
    bak = HERE / "prod.before-refresh.tsv"
    if prod.exists() and not bak.exists():
        shutil.copy2(str(prod), str(bak))
        print("      旧明细已备份 → prod.before-refresh.tsv")
    write_prod(rows, str(prod))
    if bak.exists() and filecmp.cmp(str(bak), str(prod), shallow=False):
        # 明细一个字都没变（只是重跑了一遍）：备份是纯重复，留着只会让人以为数据换过
        bak.unlink()
        print("      本次明细与旧备份一致，重复的备份已删掉")
    with open(cats, "w", encoding="utf-8", newline="") as fh:
        for r in rows:
            fh.write("%d\t%s\n" % (r["idx"], r["cat"]))
    meta = write_meta(audit, HERE / "audit_meta.json")
    carried = sum(1 for r in rows if r.get("_from_old"))
    if carried:
        # 只下载了新增日志时，旧明细是补回来的、它们的非提问行不在这个目录里；
        # 行数按"补回多少条提问就多算多少行"补齐，避免出现非提问数是负的。
        meta["raw_lines"] += carried
        import json
        with open(HERE / "audit_meta.json", "w", encoding="utf-8") as fh:
            json.dump(meta, fh, ensure_ascii=False, indent=1)
        print("      （其中 %d 条提问来自旧明细，已按条数补齐原始行数）" % carried)
    print("      audit_meta.json：原始 %d 行 / 提问 %d 条 / 非提问 %d 条 / %d 个文件"
          % (meta["raw_lines"], meta["asks"], meta["raw_lines"] - meta["asks"], meta["files"]))
    archive_filled(HERE / "cats")

    print("[5/5] 重算汇总 / 图 / 汇报")
    run("aggregate.py", p("prod.tsv"), p("categories.tsv"), "WMS 智能问答")
    py = pick_python()
    if py != sys.executable:
        print("  （Word 生成改用能 import docx 的解释器：%s）" % py)
    run("make_charts.py", py=py)
    run("build_docx_brief.py", py=py)
    run("build_docx.py", py=py)
    run("verify_docx.py", py=py)
    print("完成。")


if __name__ == "__main__":
    main()