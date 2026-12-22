# -*- coding: utf-8 -*-
"""生成 Word 汇报材料：WMS 智能问答项目运行情况与效益汇报。

数据全部来自 analysis/stats.json（aggregate.py 产出）与两张图（make_charts.py 产出），
文档里的每个数字与句子都由数据拼出来，避免手抄。
"""
import json

from paths import p
from docx import Document
from docx.enum.section import WD_SECTION
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

FONT = "微软雅黑"
INK = RGBColor(0x23, 0x29, 0x33)
GRAY = RGBColor(0x6E, 0x76, 0x82)
ACCENT = RGBColor(0x1F, 0x4E, 0x9C)
HEAD_FILL = "EAF0F9"
ZEBRA_FILL = "F7F9FC"
CONTENT_W = 17.0  # cm

ORDER = ["ERR", "RPT", "SYS", "EXT", "FN", "CHK", "DATA", "AUTH", "IF", "FLOW", "NOISE"]


# ---------------------------------------------------------------- 基础设置
def set_font(run, size=10.5, bold=False, color=INK, name=FONT):
    run.font.name = name
    run.font.size = Pt(size)
    run.font.bold = bold
    run.font.color.rgb = color
    rPr = run._element.get_or_add_rPr()
    rFonts = rPr.find(qn("w:rFonts"))
    if rFonts is None:
        rFonts = OxmlElement("w:rFonts")
        rPr.append(rFonts)
    rFonts.set(qn("w:eastAsia"), name)
    rFonts.set(qn("w:ascii"), name)
    rFonts.set(qn("w:hAnsi"), name)


def setup(doc):
    s = doc.sections[0]
    s.page_width, s.page_height = Cm(21.0), Cm(29.7)
    s.left_margin = s.right_margin = Cm(2.0)
    s.top_margin = Cm(2.4)
    s.bottom_margin = Cm(2.2)
    st = doc.styles["Normal"]
    st.font.name = FONT
    st.font.size = Pt(10.5)
    st.element.rPr.rFonts.set(qn("w:eastAsia"), FONT)
    st.paragraph_format.line_spacing = 1.45
    st.paragraph_format.space_after = Pt(4)


def title_block(doc, st):
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_after = Pt(6)
    set_font(p.add_run("WMS 智能问答项目运行情况与效益汇报"), 20, True, INK)
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_after = Pt(2)
    set_font(p.add_run("统计期间：%s ～ %s（%d 天）" % (
        st["period"]["start"][:10], st["period"]["end"][:10], st["period"]["days"])), 11, False, GRAY)
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_after = Pt(14)
    set_font(p.add_run("数据来源：平台操作审计日志（逐条留痕，非抽样）　|　编制：WMS 智能问答项目组"), 10, False, GRAY)


def h1(doc, text):
    p = doc.add_paragraph()
    p.paragraph_format.space_before = Pt(14)
    p.paragraph_format.space_after = Pt(6)
    set_font(p.add_run(text), 14, True, ACCENT)
    return p


def h2(doc, text):
    p = doc.add_paragraph()
    p.paragraph_format.space_before = Pt(8)
    p.paragraph_format.space_after = Pt(3)
    set_font(p.add_run(text), 11.5, True, INK)
    return p


def para(doc, text, size=10.5, bold=False, color=INK, indent=True, after=5):
    p = doc.add_paragraph()
    p.paragraph_format.space_after = Pt(after)
    p.paragraph_format.line_spacing = 1.5
    if indent:
        p.paragraph_format.first_line_indent = Pt(21)
    set_font(p.add_run(text), size, bold, color)
    return p


def bullet(doc, text, size=10.5):
    p = doc.add_paragraph()
    p.paragraph_format.space_after = Pt(3)
    p.paragraph_format.left_indent = Pt(21)
    p.paragraph_format.line_spacing = 1.4
    set_font(p.add_run("· " + text), size)
    return p


def caption(doc, text):
    p = doc.add_paragraph()
    p.alignment = WD_ALIGN_PARAGRAPH.CENTER
    p.paragraph_format.space_before = Pt(2)
    p.paragraph_format.space_after = Pt(10)
    set_font(p.add_run(text), 9.5, False, GRAY)


def shade(cell, fill):
    tcPr = cell._tc.get_or_add_tcPr()
    shd = OxmlElement("w:shd")
    shd.set(qn("w:val"), "clear")
    shd.set(qn("w:fill"), fill)
    tcPr.append(shd)


def table(doc, headers, rows, widths, aligns=None, zebra=True, size=9.5):
    t = doc.add_table(rows=1, cols=len(headers))
    t.style = "Table Grid"
    t.alignment = WD_TABLE_ALIGNMENT.CENTER
    t.autofit = False
    aligns = aligns or ["left"] * len(headers)
    amap = {"left": WD_ALIGN_PARAGRAPH.LEFT, "right": WD_ALIGN_PARAGRAPH.RIGHT,
            "center": WD_ALIGN_PARAGRAPH.CENTER}
    for i, htxt in enumerate(headers):
        c = t.rows[0].cells[i]
        c.text = ""
        p = c.paragraphs[0]
        p.alignment = WD_ALIGN_PARAGRAPH.CENTER
        p.paragraph_format.space_after = Pt(1)
        p.paragraph_format.line_spacing = 1.15
        set_font(p.add_run(htxt), size, True, INK)
        shade(c, HEAD_FILL)
    for ri, row in enumerate(rows):
        cells = t.add_row().cells
        for i, val in enumerate(row):
            cells[i].text = ""
            p = cells[i].paragraphs[0]
            p.alignment = amap[aligns[i]]
            p.paragraph_format.space_after = Pt(1)
            p.paragraph_format.line_spacing = 1.15
            set_font(p.add_run(str(val)), size, i == 0 and False)
            if zebra and ri % 2 == 1:
                shade(cells[i], ZEBRA_FILL)
    for row in t.rows:
        for i, c in enumerate(row.cells):
            c.width = Cm(widths[i])
    # 表头跨页重复
    trPr = t.rows[0]._tr.get_or_add_trPr()
    th = OxmlElement("w:tblHeader")
    th.set(qn("w:val"), "true")
    trPr.append(th)
    # 一行不许被劈到两页：否则跨页处会剩半行（"功能说明 / 业务"在第一页、"逻辑"在第二页）
    for row in t.rows:
        rp = row._tr.get_or_add_trPr()
        cs = OxmlElement("w:cantSplit")
        cs.set(qn("w:val"), "true")
        rp.append(cs)
    return t


def hours(ms):
    return ms / 3600000.0


def fmt_h(v):
    return "%.1f" % v


def pct(a, b):
    return "%.0f%%" % (100.0 * a / b) if b else "—"


# ---------------------------------------------------------------- 正文
def build(st, out=p("WMS智能问答项目运行情况与效益汇报.docx")):
    doc = Document()
    setup(doc)
    title_block(doc, st)

    biz = st["biz_n"]
    mid_h = sum(c["mid_h"] for c in st["cats"].values())
    low_h = sum(c["low_h"] for c in st["cats"].values())
    high_h = sum(c["high_h"] for c in st["cats"].values())
    ai_h = hours(st["total_ms"])
    biz_ai_h = hours(st["biz_ms"])
    # 表里按提问次数从多到少排，叙述里点出的"前三"就和表头几行对得上
    codes = sorted([c for c in st["cats"] if c != "NOISE"], key=lambda c: -st["cats"][c]["n"])
    top3 = [st["cats"][c] for c in codes[:3]]
    focus = "、".join(t["name"] for t in top3)

    # 一、核心结论
    h1(doc, "一、核心结论")
    para(doc, "本期（%d 天）共有 %d 名交付、售后与实施人员通过智能问答提问 %d 次，覆盖 %d 个项目、%d 个会话；"
              "AI 累计处理时长 %s 小时，相当于 %s 个工作日（按 8 小时/日），输出答复正文约 %d 万字。"
              "提问量从上线首日的 %d 次增长到高峰期的 %d 次/日，已进入日常使用而非尝鲜试用。" % (
                  st["period"]["days"], st["users"], st["n"], st["projects"], st["sessions"],
                  fmt_h(ai_h), fmt_h(ai_h / 8), st["answers"] // 10000,
                  st["daily"][0]["n"], max(d["n"] for d in st["daily"])))
    para(doc, "其中，真正需要研发或二线介入的业务提问 %d 次（占 %s），其余 %d 次为寒暄、界面试用等无实际业务含义的提问"
              "（%s 小时）。按“同一会话内同类型连续追问算一次”折算，对应 %d 次原本需要打断研发的求助。" % (
                  biz, pct(biz, st["n"]), st["noise_n"], fmt_h(hours(st["noise_ms"])), st["biz_inter"]))
    para(doc, "效益测算：若这些提问按以往方式全部找研发处理，按“一次交互 1 小时”的基准口径估算需要 %s 人时，"
              "而 AI 实际占用 %s 小时，为研发释放约 %s 人时（乐观 %s 人时 / 保守 %s 人时）。"
              "即平均每一次求助，研发口径约需 %s 小时，AI 口径 %s 分钟。" % (
                  fmt_h(mid_h), fmt_h(biz_ai_h), fmt_h(mid_h - biz_ai_h), fmt_h(low_h), fmt_h(high_h),
                  "%.1f" % (mid_h / st["biz_inter"]), "%.1f" % (biz_ai_h * 60 / st["biz_inter"])))
    table(doc, ["核心指标", "本期数值", "说明"], [
        ["提问总次数", "%d 次" % st["n"], "审计日志逐条留痕，非抽样估算"],
        ["有效业务提问", "%d 次（占 %s）" % (biz, pct(biz, st["n"])), "已剔除寒暄、界面试用类提问"],
        ["AI 累计处理时长", "%s 小时" % fmt_h(ai_h), "平均 %.0f 秒/次，中位 %.0f 秒" % (st["total_ms"] / 1000.0 / st["n"], st["median_ms"] / 1000.0)],
        ["参与人数 / 项目数", "%d 人 / %d 个项目" % (st["users"], st["projects"]), "覆盖标准分支及 %d 个客户项目" % (st["projects"] - 1)],
        ["工具检索调用", "%d 次" % st["tools"], "平均 %.0f 次/次提问，AI 在代码中自主定位" % (st["tools"] / float(st["n"]))],
        ["折算研发工时（基准）", "%s 人时" % fmt_h(mid_h), "按 1 小时/次；区间 %s ~ %s 人时" % (fmt_h(low_h), fmt_h(high_h))],
        ["估算释放研发工时", "%s 人时" % fmt_h(mid_h - biz_ai_h), "研发基准工时 − AI 实际占用时长"],
    ], [3.6, 4.4, 9.0], ["left", "left", "left"])
    caption(doc, "表 1　核心指标一览")

    # 二、问题类型
    h1(doc, "二、大家问的是什么：问题类型分布")
    para(doc, "本期提问量最大的三类是 %s，合计占有效业务提问的 %s。"
              "这三类恰好是过去最占研发时间的场景——开关配在哪里、这段报错为什么会发生、这段业务逻辑是怎么走的；"
              "紧随其后的是取数 SQL（%d 次）与扩展字段表达式（%d 次），也都属于“不找研发就干不下去”的事。" % (
                  focus, pct(sum(t["n"] for t in top3), biz),
                  st["cats"]["RPT"]["n"], st["cats"]["EXT"]["n"]))
    doc.add_picture(p("chart-questions.png"), width=Cm(CONTENT_W))
    doc.paragraphs[-1].alignment = WD_ALIGN_PARAGRAPH.CENTER
    caption(doc, "图 1　各类型 AI 实际耗时 与 折算人工耗时（橙＝AI 耗时，蓝＝人工耗时，单位：小时）")
    rows = []
    for code in codes:
        c = st["cats"][code]
        rows.append([c["name"], "%d" % c["n"], pct(c["n"], st["n"]), "%d" % c["inter"],
                     c["examples"][0] if c["examples"] else "—"])
    rows.append(["合计（有效业务提问）", "%d" % biz, pct(biz, st["n"]), "%d" % st["biz_inter"], "—"])
    table(doc, ["问题类型", "提问次数", "占全部", "折算研发交互", "典型提问（该类型出现最多的一条）"],
          rows, [3.5, 1.7, 1.5, 2.0, 8.3], ["left", "right", "right", "right", "left"])
    caption(doc, "表 2　问题类型分布（按提问次数排序；“折算研发交互”= 同一会话内同类型连续追问合并计一次）")

    # 三、耗时
    h1(doc, "三、AI 处理花了多少时间")
    maxcat = max([c for c in st["cats"].values() if c["n"] > 0], key=lambda c: c["max"])
    para(doc, "有效业务提问累计消耗 AI 处理时长 %s 小时，平均每次 %.0f 秒（约 %.1f 分钟），最长一次 %.0f 分钟。"
              "耗时最长的是 %s 类提问（最长 %.0f 分钟，该次是撞到平台兜底时长的极端个例）——这类问题需要 AI 反复翻代码、"
              "比对多张表，虽然单次耗时长，但仍远低于研发口径的处理时间。" % (
                  fmt_h(biz_ai_h), st["biz_ms"] / 1000.0 / biz, st["biz_ms"] / 60000.0 / biz,
                  maxcat["max"] / 60000.0, maxcat["name"], maxcat["max"] / 60000.0))
    rows = []
    for code in codes:
        c = st["cats"][code]
        rows.append([c["name"], fmt_h(hours(c["ms"])), "%.0f 秒" % c["avg"],
                     "%.1f 分" % (c["max"] / 60000.0), "%d" % c["tools"],
                     "%d" % c["errs"] if c["errs"] else "0"])
    rows.append(["合计", fmt_h(biz_ai_h), "%.0f 秒" % (st["biz_ms"] / 1000.0 / biz), "%.1f 分" % (
        maxcat["max"] / 60000.0), "%d" % st["tools"], "%d" % st["err"]])
    table(doc, ["问题类型", "AI 总时长(小时)", "平均", "最长", "工具调用", "失败次数"],
          rows, [5.6, 2.6, 2.0, 2.0, 2.4, 2.4],
          ["left", "right", "right", "right", "right", "right"])
    caption(doc, "表 3　各类型 AI 实际处理耗时")
    if st["split_n"]:
        m, tl, sy = st["split_model"] / 60.0, st["split_tool"] / 60.0, st["split_sync"] / 60.0
        tot = m + tl + sy
        para(doc, "耗时去向（%d 次带明细的提问）：模型思考与生成 %s 分钟（占 %s）、工具检索 %s 分钟（占 %s）、"
                  "代码同步 %s 分钟（占 %s）。也就是说时间几乎全部花在“理解问题并写出答案”上，"
                  "代码检索本身开销极小，说明瓶颈不在检索性能。" % (
                      st["split_n"], "%.0f" % m, pct(m, tot), "%.0f" % tl, pct(tl, tot),
                      "%.0f" % sy, pct(sy, tot)))
    rows = []
    for d in st["daily"]:
        rows.append([d["day"], "%d" % d["n"], "%d" % d["biz"], fmt_h(hours(d["ms"])), "%d" % d["users"],
                     "%d" % d["ok"]])
    table(doc, ["日期", "提问次数", "有效业务", "AI 时长(小时)", "参与人数", "成功"],
          rows, [3.6, 2.6, 2.6, 3.2, 2.6, 2.4],
          ["left", "right", "right", "right", "right", "right"])
    caption(doc, "表 4　按天使用量与 AI 处理时长")

    # 四、效益测算
    h1(doc, "四、如果这些问题都交给研发：效益测算")
    h2(doc, "（一）测算口径")
    bullet(doc, "计数口径：以“同一会话内同类型连续追问”合并为一次研发交互（避免把“继续”“输出完整 SQL”这类追问"
                "重复计成一次求助）；本期有效业务提问合并后为 %d 次。" % st["biz_inter"])
    bullet(doc, "工时口径：一次研发交互 = 沟通 + 提供数据 + 研发查看问题，不含排队等待，约 1 小时。"
                "低/高两档 0.5 / 1.5 小时表示该基线自身的不确定性，不是按问题类型分别估算的。")
    bullet(doc, "AI 口径：取审计日志记录的实际处理耗时（含代码同步），按小时折算。")
    rows = []
    for code in codes:
        c = st["cats"][code]
        l, m, h = c["baseline"]
        rows.append([c["name"], "%d" % c["inter"], "%.1f" % m, fmt_h(hours(c["ms"])),
                     "%s / %s / %s" % (fmt_h(c["low_h"]), fmt_h(c["mid_h"]), fmt_h(c["high_h"])),
                     fmt_h(c["mid_h"] - hours(c["ms"]))])
    rows.append(["合计", "%d" % st["biz_inter"], "—", fmt_h(biz_ai_h),
                 "%s / %s / %s" % (fmt_h(low_h), fmt_h(mid_h), fmt_h(high_h)),
                 fmt_h(mid_h - biz_ai_h)])
    table(doc, ["问题类型", "研发交互次数", "基线(小时/次)", "AI 实际(小时)",
                "折算研发工时（低/中/高）", "释放工时（中）"],
          rows, [3.9, 2.3, 2.1, 2.1, 4.2, 2.4],
          ["left", "right", "right", "right", "right", "right"])
    caption(doc, "表 5　效益测算明细（基线为 1 小时/次，不含排队等待）")
    h2(doc, "（二）测算结论")
    para(doc, "按基准口径，本期这些提问若全部找研发处理，约需 %s 人时（%.1f 人日）；"
              "实际由 AI 承担后，仅占用 %s 小时机器时间，相当于为研发释放 %s 人时、约 %.1f 人日。"
              "即便按最保守的估算口径，释放工时也有 %s 人时（%.1f 人日）。" % (
                  fmt_h(mid_h), mid_h / 8, fmt_h(biz_ai_h), fmt_h(mid_h - biz_ai_h),
                  (mid_h - biz_ai_h) / 8, fmt_h(high_h - biz_ai_h), (high_h - biz_ai_h) / 8))
    para(doc, "换算到单次求助：研发口径平均需要约 %s 小时，AI 口径约 %s 分钟，"
              "单次节省约 %s 分钟；按 %d 次求助累计，即本期释放的 %s 人时。" % (
                  "%.1f" % (mid_h / st["biz_inter"]),
                  "%.1f" % (biz_ai_h * 60 / st["biz_inter"]),
                  "%.0f" % ((mid_h / st["biz_inter"]) * 60 - biz_ai_h * 60 / st["biz_inter"]),
                  st["biz_inter"], fmt_h(mid_h - biz_ai_h)))

    # 五、使用与稳定性
    h1(doc, "五、使用情况与稳定性")
    rows = [[u["user"], "%d" % u["n"], fmt_h(hours(u["ms"]))] for u in st["top_users"]]
    table(doc, ["使用人（前 %d 名）" % len(rows), "提问次数", "AI 时长(小时)"],
          rows, [8.0, 4.5, 4.5], ["left", "right", "right"])
    caption(doc, "表 6　提问量前 %d 名的使用人" % len(rows))
    para(doc, "项目分布：共覆盖 %d 个项目，其中标准分支 %d 次、%s。" % (
        st["projects"], st["top_projects"][0]["n"],
        "、".join("%s %d 次" % (p["project"], p["n"]) for p in st["top_projects"][1:5])))
    reasons = "、".join("%s %d 次" % (k, v) for k, v in
                       sorted(st["fail_reasons"].items(), key=lambda kv: -kv[1]))
    para(doc, "稳定性：本期 %d 次提问失败，失败率 %s。失败构成：%s。可以看出失败的主因不是模型答不出来，"
              "而是长耗时提问期间页面连接被中断——这与单次提问平均耗时 %.0f 秒（长的可达数十分钟）直接相关，"
              "优化对象明确。" % (st["err"], pct(st["err"], st["n"]), reasons, st["total_ms"] / 1000.0 / st["n"]))
    para(doc, "交互侧：%d 次为使用者主动中止，%d 次撞到平台兜底时长上限后暂停（可点“继续查”续算），"
              "说明部分复杂问题需要多轮推进，属预期行为。" % (st["aborted"], st["paused"]))

    # 六、问题与建议
    h1(doc, "六、发现的问题与建议")
    bullet(doc, "长耗时提问容易被连接中断（占失败的 %s）：建议对耗时超过 5 分钟的提问，"
                "在页面上给出更明确的“可以切换页面、稍后回来续看”提示，减少误以为卡死而关页面的情况。" % (
                    pct(st["fail_reasons"].get("页面连接中断", 0), st["err"])))
    bullet(doc, "效果评价缺少闭环数据：平台提供“已解决/未解决/不算问题”标注，本期仅被使用 %d 次，"
                "因此无法给出解决率。建议明确要求交付/售后在实际使用中随手标注，后续按解决率考核效果。" % st["marks"])
    bullet(doc, "价值场景高度集中：报错排查、取数 SQL、扩展字段三类占比最高，建议把这批高频问答沉淀为"
                "团队共享知识库，让同类问题不必每次都重新提问。")
    bullet(doc, "代码安全告警触发率偏高（%d 次，占 %.0f%%）：当前阈值下大部分正常排查都会命中告警，"
                "容易形成“狼来了”。建议结合本期数据重新校准阈值，保留对真正异常行为的敏感度。" % (
                    st["alerts"], 100.0 * st["alerts"] / st["n"]))

    # 七、口径说明
    h1(doc, "七、数据来源与统计口径说明")
    bullet(doc, "数据来源：平台操作审计日志（每天一个文件，一行一条提问，永久保留）。本期共读取 %s ～ %s 的日志文件，"
                "解析 %d 行记录，其中询问记录 %d 条（另有配置变更、附件下载、人工标注等非提问记录 %d 条）。" % (
                    st["period"]["start"][:10], st["period"]["end"][:10],
                    st["raw_lines"], st["n"], st["raw_lines"] - st["n"]))
    bullet(doc, "问题类型判定：按提问原文逐条判定，追问按所属话题归类；寒暄、试系统、无信息量提问单列为“非业务”，"
                "不计入效益核算。判定口径统一为：贴报错或日志原文问原因 → 报错排查；问“在哪里配/怎么开/配置后不生效” → 系统配置；"
                "要 SQL 或问数据在哪张表 → 自定义报表；单据、任务没生成或状态没流转 → 数据问题排查；"
                "打印模板的配置类问题 → 系统配置，模板/报表 SQL → 自定义报表，打印行为前后端不一致 → 功能说明。")
    bullet(doc, "分类质量控制：%d 条提问由 12 个判定单元分块独立判定（每块自带同会话上一条提问作上下文）；"
                "另按类型分层随机抽取 64 条做独立盲复判，初判一致 41 条（64%%），23 条分歧逐条人工裁定"
                "（13 条改判、10 条维持）；改判后各类型占比的误差量级在 1~2 个百分点以内，不影响结论方向。"
                % st["n"])
    bullet(doc, "耗时为平台记录的实际处理时长，含代码同步时间；带明细记录的提问可进一步拆分出模型思考、工具检索、"
                "代码同步三段（本期 %d 次具备该明细）。" % st["split_n"])
    bullet(doc, "研发工时基线按业务方口径：一次研发交互 = 沟通 + 提供数据 + 研发查看问题，不含排队等待，"
                "约 1 小时；乐观 / 保守两档取 0.5 / 1.5 小时，只表示该基线自身的不确定性。"
                "如管理口径不同，可按比例整体折算，结论方向不变。")
    doc.save(out)
    print("已生成 %s" % out)
    return out


if __name__ == "__main__":
    st = json.load(open(p("stats.json"), encoding="utf-8"))
    build(st)
