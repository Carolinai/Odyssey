# -*- coding: utf-8 -*-
"""汇总：把分类结果拼回提问记录，出「按类型的数量 + AI 耗时 + 研发基线对比」。

输入
  analysis/prod.tsv        提问明细（extract_audit.py 产出）
  analysis/categories.tsv  分类结果：idx <TAB> CODE
输出
  analysis/report.md       汇总表（人看）
  analysis/summary.tsv     汇总表（机器可再加工）
  analysis/ledger.tsv      带分类的提问台账（Excel 用）

两个计数口径（汇报时都要给，否则会被重复计数灌水）：
  提问次数   = 审计里的提问行数（含追问）
  研发交互次数 = 同一会话里"同一类型连续追问"算一次 —— 一次研发交互 = 以前打断研发一次
"""
import csv
import sys

from paths import p
from collections import defaultdict, OrderedDict

CATS = OrderedDict([
    ("EXT", ("扩展字段（表达式 / 自定义列）", 0.5, 1.0, 1.5)),
    ("RPT", ("自定义报表 / SQL 取数", 0.5, 1.0, 1.5)),
    ("ERR", ("系统报错排查", 0.5, 1.0, 1.5)),
    ("DATA", ("数据问题排查", 0.5, 1.0, 1.5)),
    ("CHK", ("自定义校验（自定义报错）", 0.5, 1.0, 1.5)),
    ("SYS", ("系统配置 / 参数开关 / 定时任务", 0.5, 1.0, 1.5)),
    ("FLOW", ("流程设计 / 审批流", 0.5, 1.0, 1.5)),
    ("IF", ("接口对接 / 回传 ERP", 0.5, 1.0, 1.5)),
    ("FN", ("功能说明 / 业务逻辑", 0.5, 1.0, 1.5)),
    ("AUTH", ("权限与账号", 0.5, 1.0, 1.5)),
    ("NOISE", ("非业务（寒暄 / 测试 / 无信息量）", 0, 0, 0)),
])

# 研发基线口径（用户给定）：一个问题到研发手里 = 沟通 + 提供数据 + 研发查看问题，
# **不含排队等待**，平均 1 小时。所以全部业务类型统一 1.0 小时/次，
# 低/高两档 0.5 / 1.5 只用来表达"这个 1 小时本身的不确定性"，不是按类型分别估的。
BASELINE_NOTE = ("研发基线口径由业务方给定：一次研发交互 = 沟通 + 提供数据 + 研发查看问题，"
                 "**不含排队等待**，约 1 小时；低/高两档 0.5 / 1.5 小时表示该基线自身的不确定性，"
                 "并非按问题类型分别估算。")


def load(src, catfile):
    rows = list(csv.DictReader(open(src, encoding="utf-8"), delimiter="\t"))
    cats = {}
    for line in open(catfile, encoding="utf-8"):
        line = line.rstrip("\n")
        if not line.strip():
            continue
        a, b = line.split("\t")[:2]
        cats[int(a)] = b.strip()
    missing = [i for i in range(1, len(rows) + 1) if i not in cats]
    if missing:
        raise SystemExit("有未分类的行: %s" % missing[:20])
    bad = sorted(set(c for c in cats.values() if c not in CATS))
    if bad:
        raise SystemExit("出现未知类型: %s" % bad)
    for i, r in enumerate(rows, 1):
        r["idx"] = i
        r["cat"] = cats[i]
    return rows


def interactions(rows):
    """同一会话里同一类型连续出现算一次研发交互；返回 idx -> 是否计为一次交互。"""
    first = {}
    last = {}
    for r in rows:
        sk = r["sessionKey"]
        key = (sk, r["cat"])
        if key not in first or last[sk] != r["cat"]:
            first[key] = r["idx"]
        last[sk] = r["cat"]
    return set(first.values())


def dump_json(rows, summary, firsts, path=p("stats.json")):
    """给 Word/Excel 生成器用的全部数字与样例（一处算好，别在别处再算一遍）。"""
    import json
    business = [r for r in rows if r["cat"] != "NOISE"]
    biz_ms = lambda rs: sum(int(r["elapsedMs"]) for r in rs)

    def top_questions(rs, k=3):
        from collections import Counter
        c = Counter(" ".join(r["question"].split()) for r in rs if len(" ".join(r["question"].split())) > 8)
        out = []
        for q, _ in c.most_common(k):
            s = q[:60]
            # 别把结尾截在半个英文单词上（表格里看着像乱码）
            if len(q) > 60 and s and s[-1].isascii() and s[-1].isalnum():
                while s and s[-1].isascii() and s[-1].isalnum():
                    s = s[:-1]
                s = s.rstrip()
            out.append(s)
        return out

    def reason(r):
        n = (r["note"] or "")
        if "超时" in n or "timeout" in n.lower():
            return "分析超时"
        if "连接" in n or "SSE" in n or "断开" in n:
            return "页面连接中断"
        if "内核" in n:
            return "内核异常"
        if "配额" in n or "额度" in n:
            return "代码额度"
        if "工作副本" in n:
            return "工作副本变动"
        return "其它（模型名/权限/仓库未绑定等）"

    from collections import Counter
    daily = []
    for d in sorted(set(r["time"][:10] for r in rows)):
        sub = [r for r in rows if r["time"][:10] == d]
        b = [r for r in sub if r["cat"] != "NOISE"]
        daily.append(dict(day=d, n=len(sub), biz=len(b),
                          ms=sum(int(r["elapsedMs"]) for r in sub),
                          users=len(set(r["user"] for r in sub)),
                          ok=sum(1 for r in sub if r["status"] == "ok")))

    split = [r for r in rows if r.get("modelSec")]
    per_user = Counter(r["user"] for r in rows)
    user_ms = Counter()
    for r in rows:
        user_ms[r["user"]] += int(r["elapsedMs"])
    per_proj = Counter(r["projectKey"] for r in rows)

    cats = OrderedDict()
    for c, (name, l, m, h) in CATS.items():
        s = summary[c]
        sub = [r for r in rows if r["cat"] == c]
        cats[c] = dict(name=name, n=s["n"], inter=s["inter"], ms=s["ms"], avg=s["avg"],
                       max=s["max"], tools=s["tools"], errs=s["errs"],
                       low_h=s["inter"] * l, mid_h=s["inter"] * m, high_h=s["inter"] * h,
                       baseline=(l, m, h), examples=top_questions(sub))

    stats = dict(
        period=dict(start=min(r["time"] for r in rows), end=max(r["time"] for r in rows),
                    days=len(set(r["time"][:10] for r in rows))),
        n=len(rows), total_ms=sum(int(r["elapsedMs"]) for r in rows),
        median_ms=sorted(int(r["elapsedMs"]) for r in rows)[len(rows) // 2],
        users=len(set(r["user"] for r in rows)), projects=len(set(r["projectKey"] for r in rows)),
        sessions=len(set(r["sessionKey"] for r in rows)),
        tools=sum(int(r["toolCalls"] or 0) for r in rows),
        answers=sum(int(r["answerChars"]) for r in rows),
        ok=sum(1 for r in rows if r["status"] == "ok"),
        err=sum(1 for r in rows if r["status"] == "error"),
        biz_n=len(business), biz_ms=biz_ms(business),
        biz_inter=sum(summary[c]["inter"] for c in CATS if c != "NOISE"),
        noise_n=summary["NOISE"]["n"], noise_ms=summary["NOISE"]["ms"],
        attachments=sum(1 for r in rows if r["attachmentIds"]),
        aborted=sum(1 for r in rows if "用户中止" in (r["note"] or "")),
        paused=sum(1 for r in rows if "上限暂停" in (r["note"] or "")),
        dropped=sum(1 for r in rows if "页面已断开" in (r["note"] or "")),
        split_n=len(split),
        split_model=sum(float(r["modelSec"]) for r in split),
        split_tool=sum(float(r["toolSec"] or 0) for r in split),
        split_sync=sum(float(r["syncSec"] or 0) for r in split),
        fail_reasons=Counter(reason(r) for r in rows if r["status"] == "error"),
        daily=daily, cats=cats,
        top_questions=top_questions(business, 8),
        top_users=[dict(user=u, n=n, ms=user_ms[u]) for u, n in per_user.most_common(10)],
        top_projects=[dict(project=p, n=n) for p, n in per_proj.most_common(12)],
        tool_dist=dict(zero=sum(1 for r in rows if int(r["toolCalls"] or 0) == 0),
                       low=sum(1 for r in rows if 1 <= int(r["toolCalls"] or 0) <= 8),
                       mid=sum(1 for r in rows if 9 <= int(r["toolCalls"] or 0) <= 20),
                       high=sum(1 for r in rows if 21 <= int(r["toolCalls"] or 0) <= 50),
                       xhigh=sum(1 for r in rows if int(r["toolCalls"] or 0) > 50)),
    )
    # 非提问事件与外挂指标（行级，不在提问表里）从 audit_meta.json 补齐
    try:
        meta = json.load(open(p("audit_meta.json"), encoding="utf-8"))
        stats.update(raw_lines=meta["raw_lines"], marks=meta["marks"],
                     alerts=meta["alerts"], files=meta["files"])
    except (IOError, OSError, ValueError, KeyError):
        stats.update(raw_lines=len(rows), marks=0, alerts=0, files=0)
    with open(path, "w", encoding="utf-8") as fh:
        json.dump(stats, fh, ensure_ascii=False, indent=1, default=str)
    print("已写出 %s" % path)
    return stats


def main(src, catfile, tag):
    rows = load(src, catfile)
    firsts = interactions(rows)
    n = len(rows)
    tot_ms = sum(int(r["elapsedMs"]) for r in rows)

    def agg(code):
        sub = [r for r in rows if r["cat"] == code]
        ms = sum(int(r["elapsedMs"]) for r in sub)
        inter = sum(1 for r in sub if r["idx"] in firsts)
        tools = sum(int(r["toolCalls"] or 0) for r in sub)
        errs = sum(1 for r in sub if r["status"] == "error")
        mx = max([int(r["elapsedMs"]) for r in sub] or [0])
        return dict(n=len(sub), inter=inter, ms=ms, avg=ms / 1000 / len(sub) if sub else 0,
                    max=mx, tools=tools, errs=errs)

    summary = OrderedDict((c, agg(c)) for c in CATS)
    biz = [c for c in CATS if c != "NOISE"]
    bn = sum(summary[c]["n"] for c in biz)
    binter = sum(summary[c]["inter"] for c in biz)
    bms = sum(summary[c]["ms"] for c in biz)
    lo = sum(summary[c]["inter"] * CATS[c][1] for c in biz)
    mid = sum(summary[c]["inter"] * CATS[c][2] for c in biz)
    hi = sum(summary[c]["inter"] * CATS[c][3] for c in biz)

    lines = []
    lines.append("# 提问类型与耗时汇总（%s）\n" % tag)
    lines.append("统计范围：%s ~ %s，共 **%d** 次提问，AI 总耗时 **%.1f 小时**，"
                 "活跃用户 %d 人、项目 %d 个、会话 %d 个。\n" % (
                     min(r["time"] for r in rows), max(r["time"] for r in rows), n, tot_ms / 3600000.0,
                     len(set(r["user"] for r in rows)), len(set(r["projectKey"] for r in rows)),
                     len(set(r["sessionKey"] for r in rows))))
    lines.append("业务提问（剔除寒暄测试）**%d** 次、**%.1f 小时**；其中按「同一会话同一类型连续追问算一次」"
                 "折算为 **%d** 次研发交互。\n" % (bn, bms / 3600000.0, binter))
    lines.append("")
    lines.append("| 类型 | 提问次数 | 研发交互次数 | AI 总耗时 | AI 平均 | AI 最长 | 工具调用 | 失败 | "
                 "研发基线(低/中/高, 小时/次) | 研发工时(低/中/高) | 节约(中) |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---|---:|---:|")
    for c, (name, l, m, h) in CATS.items():
        s = summary[c]
        if c == "NOISE":
            lines.append("| %s | %d | — | %.1f 分 | %.0f 秒 | %.0f 秒 | %d | %d | 不计 | — | — |" % (
                name, s["n"], s["ms"] / 60000.0, s["avg"], s["max"] / 1000.0, s["tools"], s["errs"]))
            continue
        rl, rm, rh = s["inter"] * l, s["inter"] * m, s["inter"] * h
        save = rm - s["ms"] / 3600000.0
        lines.append("| %s | %d | %d | %.1f 分 | %.0f 秒 | %.0f 秒 | %d | %d | %.2f / %.1f / %.1f | %.1f / %.1f / %.1f | %.1f 小时 |" % (
            name, s["n"], s["inter"], s["ms"] / 60000.0, s["avg"], s["max"] / 1000.0, s["tools"], s["errs"],
            l, m, h, rl, rm, rh, save))
    lines.append("| **业务合计** | **%d** | **%d** | **%.1f 分** | %.0f 秒 | — | **%d** | %d | — | **%.1f / %.1f / %.1f** | **%.1f 小时** |" % (
        bn, binter, bms / 60000.0, bms / 1000.0 / bn, sum(summary[c]["tools"] for c in biz),
        sum(summary[c]["errs"] for c in biz), lo, mid, hi, mid - bms / 3600000.0))
    lines.append("")
    lines.append("> " + BASELINE_NOTE.replace("**", ""))
    lines.append("")
    lines.append("## 按天")
    lines.append("")
    lines.append("| 日期 | 提问次数 | 业务提问 | AI 时长(分) | 参与人数 |")
    lines.append("|---|---:|---:|---:|---:|")
    days = sorted(set(r["time"][:10] for r in rows))
    for d in days:
        sub = [r for r in rows if r["time"][:10] == d]
        b = [r for r in sub if r["cat"] != "NOISE"]
        lines.append("| %s | %d | %d | %.1f | %d |" % (
            d, len(sub), len(b), sum(int(r["elapsedMs"]) for r in sub) / 60000.0,
            len(set(r["user"] for r in sub))))
    md = "\n".join(lines) + "\n"
    open(p("report.md"), "w", encoding="utf-8").write(md)

    with open(p("summary.tsv"), "w", encoding="utf-8", newline="") as fh:
        fh.write("code\ttype\tn\tinteractions\tms\tavg_ms\tmax_ms\ttools\terrs\t"
                 "dev_low_h\tdev_mid_h\tdev_high_h\n")
        for c, (name, l, m, h) in CATS.items():
            s = summary[c]
            fh.write("%s\t%s\t%d\t%d\t%d\t%.0f\t%d\t%d\t%d\t%.2f\t%.2f\t%.2f\n" % (
                c, name, s["n"], s["inter"], s["ms"], s["avg"], s["max"], s["tools"], s["errs"],
                s["inter"] * l, s["inter"] * m, s["inter"] * h))

    with open(p("ledger.tsv"), "w", encoding="utf-8", newline="") as fh:
        cols = ["idx", "time", "cat", "user", "projectKey", "status", "elapsedMs",
                "modelSec", "toolSec", "syncSec", "toolCalls", "answerChars", "question", "note"]
        fh.write("\t".join(cols) + "\n")
        for r in rows:
            fh.write("\t".join(str(r[c]).replace("\t", " ").replace("\n", " ") for c in cols) + "\n")

    print(md)
    print("已写出 analysis/report.md / summary.tsv / ledger.tsv")
    dump_json(rows, summary, firsts)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else "WMS 智能问答")
