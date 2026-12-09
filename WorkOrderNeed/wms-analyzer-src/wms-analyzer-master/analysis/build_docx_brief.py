# -*- coding: utf-8 -*-
"""生成精简版 Word（2 页）：只留领导要看的结论、使用群体、类型分布与耗时。

与 build_docx.py 共用同一套样式函数，数据同样全部来自 analysis/stats.json 与
analysis/prod.tsv（逐条提问流水），不手抄数字。
用法：python build_docx_brief.py
"""
import collections
import csv
import json
import os
import sys

# 在哪跑都行：产物路径按脚本自身位置定位（见 paths.py），不依赖仓库、不 chdir
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from docx import Document
from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.shared import Cm, Pt

from build_docx import (ACCENT, CONTENT_W, GRAY, INK, bullet, caption, h1, para, set_font,
                        setup, table)
from paths import p

OUT = os.environ.get("BRIEF_OUT") or p("WMS智能问答项目效益汇报（精简版）.docx")


def hours(ms):
    return ms / 3600000.0


def fmt_h(x):
    return "%.1f" % x


def pct(a, b):
    return "%.0f%%" % (100.0 * a / b)


def audience():
    """使用群体相关的三个数：从逐条流水算，不写死。

    审计日志只有账号、项目与提问内容，**没有岗位字段** —— 岗位构成由项目组提供，
    这里只统计能落到日志上的：人均、活跃面、跨项目使用的人数。
    """
    rows = list(csv.DictReader(open(p("prod.tsv"), encoding="utf-8"), delimiter="\t"))
    per_user = collections.Counter(r["user"] for r in rows)
    per_user_projects = collections.defaultdict(set)
    for r in rows:
        per_user_projects[r["user"]].add(r["projectKey"])
    return dict(
        n_users=len(per_user),
        ge10=sum(1 for v in per_user.values() if v >= 10),
        multi_proj=sum(1 for v in per_user_projects.values() if len(v) >= 2),
    )


def head(doc, st):
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_after = Pt(4)
    set_font(p.add_run("WMS 智能问答项目效益汇报"), 19, True, INK)
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_after = Pt(12)
    set_font(p.add_run("统计期间 %s ～ %s（%d 天）　|　数据来源：平台操作审计日志，逐条留痕、非抽样" % (
        st["period"]["start"][:10], st["period"]["end"][:10], st["period"]["days"])), 9.5, False, GRAY)


def build():
    st = json.load(open(p("stats.json"), encoding="utf-8"))
    doc = Document()
    setup(doc)
    head(doc, st)

    cats = st["cats"]
    codes = sorted([c for c in cats if c != "NOISE"], key=lambda c: -cats[c]["n"])
    biz = st["biz_n"]
    ai_h, biz_ai_h = hours(st["total_ms"]), hours(st["biz_ms"])
    mid = sum(cats[c]["mid_h"] for c in codes)   # 人工时长：mid_h 就是"折算交互次数 × 1 小时"
    top3 = [cats[c] for c in codes[:3]]
    aud = audience()
    peak = max(st["daily"], key=lambda x: x["users"])
    day_users_max, day_users_peak = peak["users"], peak["day"][5:]

    # ── 一、结论
    h1(doc, "一、结论")
    para(doc, "%d 天里共有 %d 人提问 %d 次，覆盖 %d 个项目；其中有效业务提问 %d 次"
              "（已剔除 %d 次寒暄试用），AI 累计处理 %s 小时。" % (
                  st["period"]["days"], st["users"], st["n"], st["projects"],
                  biz, st["noise_n"], fmt_h(ai_h)))
    para(doc, "使用群体覆盖产品经理、测试、交付顾问、售前、售后等岗位：%s，"
              "单日最多 %d 人同时使用，人均提问 %.0f 次；%d 人提问 10 次以上、%d 人跨 2 个以上项目使用，"
              "说明平台已在多岗位、多项目上形成日常使用，而非个别岗位的试点工具。" % (
                  ("%d 天里每天都有提问" % st["period"]["days"])
                  if len(st["daily"]) >= st["period"]["days"] else
                  ("%d 天里有 %d 天有提问" % (st["period"]["days"], len(st["daily"]))),
                  day_users_max, st["n"] / float(st["users"]),
                  aud["ge10"], aud["multi_proj"]))
    para(doc, "若这些提问全部由研发处理，按“沟通＋提供数据＋研发查看＝1 小时/次”的口径需要 %s 人时；"
              "AI 只占用 %s 小时，为研发释放约 %s 人时（约 %.0f 人日）。" % (
                  fmt_h(mid), fmt_h(biz_ai_h), fmt_h(mid - biz_ai_h),
                  (mid - biz_ai_h) / 8.0))
    para(doc, "首日 %d 次、单日最高 %d 次，日均 %.1f 次，已进入日常使用；"
              "单次平均耗时 %.0f 秒（中位 %.0f 秒）。" % (
                  st["daily"][0]["n"], max(d["n"] for d in st["daily"]),
                  st["n"] / float(st["period"]["days"]),
                  st["total_ms"] / 1000.0 / st["n"], st["median_ms"] / 1000.0))

    caption(doc, "表 1　核心指标")
    table(doc, ["核心指标", "本期数值", "核心指标", "本期数值"], [
        ["提问总次数", "%d 次" % st["n"], "人工时长（1 小时/次）", "%s 人时" % fmt_h(mid)],
        ["有效业务提问", "%d 次（%s）" % (biz, pct(biz, st["n"])),
         "AI 累计处理时长", "%s 小时（平均 %.0f 秒/次）" % (fmt_h(ai_h), st["total_ms"] / 1000.0 / st["n"])],
        ["参与人数 / 项目数", "%d 人 / %d 个项目" % (st["users"], st["projects"]),
         "估算释放研发工时", "%s 人时（约 %.0f 人日）" % (fmt_h(mid - biz_ai_h), (mid - biz_ai_h) / 8.0)],
    ], [3.4, 5.1, 3.9, 4.6], ["left", "left", "left", "left"])
    bullet(doc, "注：审计日志只记录账号、项目与提问内容，不记录岗位；表中数字均为日志逐条统计。")

    # ── 二、问的是什么
    h1(doc, "二、大家在问什么、AI 花了多少时间")
    para(doc, "提问量最大的三类是 %s，合计占有效业务提问的 %s；"
              "这三类正是过去最占研发时间的场景。" % (
                  "、".join(t["name"] for t in top3), pct(sum(t["n"] for t in top3), biz)))

    # 顺序：表 2 在前、图 1 在后。表可以跨页拆行、图不能整体拆，
    # 表在前才能吃掉上一页底部剩下的那点高度，图就不会被整块顶到下一页去。
    rows = []
    for c in codes:
        x = cats[c]
        rows.append([x["name"], "%d" % x["n"], pct(x["n"], st["n"]),
                     fmt_h(hours(x["ms"])), "%.0f 秒" % x["avg"], fmt_h(x["mid_h"])])
    rows.append(["合计（有效业务提问）", "%d" % biz, pct(biz, st["n"]), fmt_h(biz_ai_h),
                 "%.0f 秒" % (st["biz_ms"] / 1000.0 / biz), fmt_h(mid)])
    table(doc, ["问题类型", "提问次数", "占全部", "AI 时长(h)", "平均耗时", "人工时长(h)"],
          rows, [5.9, 2.2, 1.9, 2.2, 2.2, 2.6],
          ["left", "right", "right", "right", "right", "right"])
    caption(doc, "表 2　各类型提问量与耗时（按提问次数排序；另有 %d 次寒暄测试未计入）" % st["noise_n"])
    bullet(doc, "人工时长＝该类型提问按 1 小时/次折算（同一会话内同类型连续追问合并计一次），不含排队等待。")

    doc.add_picture(p("chart-questions.png"), width=Cm(CONTENT_W))
    doc.paragraphs[-1].alignment = WD_ALIGN_PARAGRAPH.CENTER
    caption(doc, "图 1　各类型 AI 实际耗时 与 折算人工耗时（橙＝AI 耗时，蓝＝人工耗时）")

    doc.save(OUT)
    print("已生成 %s" % OUT)


if __name__ == "__main__":
    sys.exit(build())
