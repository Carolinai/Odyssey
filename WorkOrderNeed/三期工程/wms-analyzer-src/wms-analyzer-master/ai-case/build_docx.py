# -*- coding: utf-8 -*-
"""生成《WMS 智能分析平台》AI 应用优秀案例参评材料 DOCX（5 页以内）。"""
import os

from docx import Document
from docx.enum.section import WD_SECTION
from docx.enum.table import WD_TABLE_ALIGNMENT
from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "assets")
DOCX = os.path.join(HERE, "WMS智能分析平台+WMS研发部+苏勇登.docx")

FONT = "微软雅黑"
DEEP = RGBColor(0x13, 0x25, 0x9F)
BRIGHT = RGBColor(0x1B, 0x65, 0xDF)
AMBER_D = RGBColor(0x96, 0x60, 0x06)
AMBER = RGBColor(0xDF, 0x95, 0x1B)
INK = RGBColor(0x22, 0x26, 0x2D)
GRAY = RGBColor(0x6E, 0x76, 0x82)
WHITE = RGBColor(0xFF, 0xFF, 0xFF)

BG_TINT = "EEF3FF"
BG_DEEP = "13259F"
BG_AMBER = "FFF7E6"
BG_GRAY = "F4F6FA"


# --------------------------------------------------------------------- 基础
def set_font(run, size=10.5, bold=False, color=INK, name=FONT, italic=False):
    run.font.size = Pt(size)
    run.font.bold = bold
    run.font.italic = italic
    run.font.color.rgb = color
    run.font.name = name
    rpr = run._element.get_or_add_rPr()
    rf = rpr.find(qn("w:rFonts"))
    if rf is None:
        rf = OxmlElement("w:rFonts")
        rpr.insert(0, rf)
    for a in ("w:ascii", "w:hAnsi", "w:eastAsia", "w:cs"):
        rf.set(qn(a), name)


def para(container, text="", size=10.5, bold=False, color=INK, align=None,
         before=0, after=6, line=1.28, indent=None, first_line=None):
    p = container.add_paragraph()
    pf = p.paragraph_format
    pf.space_before = Pt(before)
    pf.space_after = Pt(after)
    pf.line_spacing = line
    if indent is not None:
        pf.left_indent = Cm(indent)
    if first_line is not None:
        pf.first_line_indent = Cm(first_line)
    if align is not None:
        p.alignment = align
    if text:
        set_font(p.add_run(text), size, bold, color)
    return p


def rich(container, parts, size=10.5, align=None, before=0, after=6, line=1.28,
         indent=None, hanging=None):
    """parts: [(text, bold, color)] —— 同一段里混排。"""
    p = container.add_paragraph()
    pf = p.paragraph_format
    pf.space_before = Pt(before)
    pf.space_after = Pt(after)
    pf.line_spacing = line
    if indent is not None:
        pf.left_indent = Cm(indent)
    if hanging is not None:
        pf.first_line_indent = Cm(-hanging)
    if align is not None:
        p.alignment = align
    for item in parts:
        text, bold, color = (list(item) + [False, INK])[:3]
        set_font(p.add_run(text), size, bold, color)
    return p


def shade(el, fill):
    """el 可以是 _Cell 或 paragraph 的 pPr 宿主。"""
    pr = el._tc.get_or_add_tcPr() if hasattr(el, "_tc") else el._p.get_or_add_pPr()
    shd = OxmlElement("w:shd")
    shd.set(qn("w:val"), "clear")
    shd.set(qn("w:color"), "auto")
    shd.set(qn("w:fill"), fill)
    pr.append(shd)


def cell_borders(cell, spec):
    tcpr = cell._tc.get_or_add_tcPr()
    borders = OxmlElement("w:tcBorders")
    for edge in ("top", "left", "bottom", "right"):
        e = OxmlElement("w:" + edge)
        v = spec.get(edge)
        if v is None:
            e.set(qn("w:val"), "nil")
        else:
            sz, color = v
            e.set(qn("w:val"), "single")
            e.set(qn("w:sz"), str(sz))
            e.set(qn("w:space"), "0")
            e.set(qn("w:color"), color)
        borders.append(e)
    tcpr.append(borders)


def no_borders(table):
    tbl = table._tbl
    tblPr = tbl.tblPr
    borders = OxmlElement("w:tblBorders")
    for edge in ("top", "left", "bottom", "right", "insideH", "insideV"):
        e = OxmlElement("w:" + edge)
        e.set(qn("w:val"), "nil")
        borders.append(e)
    tblPr.append(borders)


def cell_margins(cell, top=0.10, left=0.20, bottom=0.10, right=0.20):
    tcpr = cell._tc.get_or_add_tcPr()
    mar = OxmlElement("w:tcMar")
    for name, cm in (("top", top), ("left", left), ("bottom", bottom), ("right", right)):
        e = OxmlElement("w:" + name)
        e.set(qn("w:w"), str(int(cm * 567)))
        e.set(qn("w:type"), "dxa")
        mar.append(e)
    tcpr.append(mar)


def cell_text(cell, text, size=10.5, bold=False, color=INK, align=WD_ALIGN_PARAGRAPH.LEFT,
              after=0, line=1.2):
    cell.text = ""
    p = cell.paragraphs[0]
    p.alignment = align
    p.paragraph_format.space_after = Pt(after)
    p.paragraph_format.space_before = Pt(0)
    p.paragraph_format.line_spacing = line
    if text:
        set_font(p.add_run(text), size, bold, color)
    return p


def add_runs(cell, parts, size=9.5, align=WD_ALIGN_PARAGRAPH.LEFT, after=0, line=1.15):
    p = cell.add_paragraph()
    p.alignment = align
    p.paragraph_format.space_after = Pt(after)
    p.paragraph_format.space_before = Pt(0)
    p.paragraph_format.line_spacing = line
    for item in parts:
        text, bold, color = (list(item) + [False, INK])[:3]
        set_font(p.add_run(text), size, bold, color)
    return p


def fixed_table(doc, rows, cols, widths_cm, align=WD_TABLE_ALIGNMENT.CENTER):
    t = doc.add_table(rows=rows, cols=cols)
    t.alignment = align
    t.autofit = False
    no_borders(t)
    for r in t.rows:
        for i, c in enumerate(r.cells):
            c.width = Cm(widths_cm[i])
    return t


# ----------------------------------------------------------- 章节标题（浅蓝条）
def section_heading(doc, text):
    t = fixed_table(doc, 1, 1, [16.6])
    c = t.cell(0, 0)
    shade(c, BG_TINT)
    cell_borders(c, {"left": (36, "DF951B")})
    cell_margins(c, top=0.16, left=0.30, bottom=0.16, right=0.20)
    cell_text(c, text, size=15, bold=True, color=DEEP)
    para(doc, "", size=2, after=0)


def sub_heading(doc, text):
    p = para(doc, text, size=11.5, bold=True, color=DEEP, before=4, after=2)
    return p


def bullet(doc, head, body, size=10, indent=0.62):
    parts = []
    if head:
        parts.append((head, True, INK))
    if body:
        parts.append((body, False, INK))
    return rich(doc, parts, size=size, after=2, line=1.26, indent=indent, hanging=0.42)


def caption(doc, text, after=5):
    return para(doc, text, size=8.5, color=GRAY, align=WD_ALIGN_PARAGRAPH.CENTER,
                before=2, after=after)


def add_field(p, instr, size=8, color=GRAY):
    run = p.add_run()
    set_font(run, size, False, color)
    r = run._element
    a = OxmlElement("w:fldChar"); a.set(qn("w:fldCharType"), "begin")
    b = OxmlElement("w:instrText"); b.set(qn("xml:space"), "preserve"); b.text = instr
    c = OxmlElement("w:fldChar"); c.set(qn("w:fldCharType"), "end")
    r.append(a); r.append(b); r.append(c)


# ------------------------------------------------------------------ 文档骨架
def build():
    doc = Document()
    st = doc.styles["Normal"]
    st.font.name = FONT
    st.font.size = Pt(10.5)
    rf = st.element.rPr.rFonts
    for a in ("w:ascii", "w:hAnsi", "w:eastAsia", "w:cs"):
        rf.set(qn(a), FONT)

    sec = doc.sections[0]
    sec.page_width = Cm(21.0)
    sec.page_height = Cm(29.7)
    sec.top_margin = Cm(1.9)
    sec.bottom_margin = Cm(1.6)
    sec.left_margin = Cm(2.2)
    sec.right_margin = Cm(2.2)
    sec.header_distance = Cm(1.0)
    sec.footer_distance = Cm(0.9)
    sec.different_first_page_header_footer = True

    # 页脚：左说明 + 右页码
    fp = sec.footer.paragraphs[0]
    fp.paragraph_format.space_before = Pt(0)
    fp.paragraph_format.space_after = Pt(0)
    set_font(fp.add_run("WMS 智能分析平台　·　AI 应用优秀案例参评材料（WMS 研发部　苏勇登）"), 8, False, GRAY)
    set_font(fp.add_run("　　　第 "), 8, False, GRAY)
    add_field(fp, " PAGE ", 8, GRAY)
    set_font(fp.add_run(" 页 / 共 "), 8, False, GRAY)
    add_field(fp, " NUMPAGES ", 8, GRAY)
    set_font(fp.add_run(" 页"), 8, False, GRAY)

    # ================================================== 第 1 页：封面
    ban = fixed_table(doc, 1, 1, [16.6])
    c = ban.cell(0, 0)
    shade(c, BG_DEEP)
    cell_margins(c, top=0.16, left=0.30, bottom=0.16, right=0.20)
    cell_text(c, "明度数智 · AI 应用优秀案例征集　　参评材料", size=10.5, bold=True, color=WHITE)

    para(doc, "", size=6, after=14)
    para(doc, "WMS 智能分析平台", size=30, bold=True, color=DEEP,
         align=WD_ALIGN_PARAGRAPH.CENTER, after=4, line=1.1)
    para(doc, "把「三端代码 + 生产日志」交给 AI，让业务问题不再排队等研发",
         size=13, bold=False, color=BRIGHT, align=WD_ALIGN_PARAGRAPH.CENTER, after=10)

    line = fixed_table(doc, 1, 1, [16.6])
    lc = line.cell(0, 0)
    cell_borders(lc, {"bottom": (10, "DF951B")})
    cell_text(lc, "", size=2)
    para(doc, "", size=6, after=10)

    para(doc,
         "WMS 智能分析平台面向 WMS 的交付与售后场景：用户上传生产日志、用大白话描述现象，"
         "平台驱动 DeepSeek Harness 内核自主跨「后端 / PC / PDA」三个代码库检索、与日志逐行比对，"
         "多轮推理后给出根因与修复建议。全程只读——AI 手里只有 8 个只读工具，改不了代码，也带不走代码。",
         size=10.5, color=INK, align=WD_ALIGN_PARAGRAPH.JUSTIFY, after=16, line=1.5)

    cards = [("686", "次", "15 天提问总量"), ("34", "人", "覆盖 12 个项目"),
             ("215", "秒", "单次平均耗时"), ("320", "人时", "研发侧释放工时"),
             ("960", "人时", "交付侧释放等待")]
    ct = fixed_table(doc, 1, 5, [3.32, 3.32, 3.32, 3.32, 3.32])
    for i, (num, unit, label) in enumerate(cards):
        c = ct.cell(0, i)
        shade(c, BG_GRAY)
        cell_borders(c, {"top": (18, "1B65DF")})
        cell_margins(c, top=0.22, left=0.08, bottom=0.18, right=0.08)
        p = cell_text(c, "", align=WD_ALIGN_PARAGRAPH.CENTER)
        set_font(p.add_run(num), 22, True, DEEP)
        set_font(p.add_run(" " + unit), 9, False, GRAY)
        add_runs(c, [(label, False, INK)], size=9, align=WD_ALIGN_PARAGRAPH.CENTER)

    para(doc, "", size=6, after=18)
    info = fixed_table(doc, 5, 2, [3.0, 13.6])
    rows = [("案例名称", "WMS 智能分析平台（内部代号 wms-analyzer）"),
            ("提交部门", "WMS 研发部"),
            ("提交人", "苏勇登"),
            ("提交日期", "2026 年 10 月 28 日"),
            ("数据口径", "平台操作审计日志逐条统计，非抽样、可回溯（统计期间 2026-10-12 ～ 2026-10-26）")]
    for i, (k, v) in enumerate(rows):
        c0, c1 = info.cell(i, 0), info.cell(i, 1)
        cell_borders(c1, {"bottom": (4, "D8DEE9")})
        cell_borders(c0, {"bottom": (4, "D8DEE9")})
        cell_margins(c0, top=0.10, left=0.0, bottom=0.10, right=0.15)
        cell_margins(c1, top=0.10, left=0.0, bottom=0.10, right=0.0)
        cell_text(c0, k, size=10, bold=True, color=DEEP)
        cell_text(c1, v, size=10, color=INK)

    doc.add_page_break()

    # ================================================== 第 2 页
    section_heading(doc, "一、案例名称")
    para(doc, "WMS 智能分析平台（内部代号：wms-analyzer）", size=13, bold=True, color=INK, after=4)
    para(doc,
         "一句话说明：它不是把大模型接进一个聊天框，而是让 AI 在一次提问里自己完成"
         "「找代码 → 读上下文 → 对照日志 → 给结论」的完整排查动作。",
         size=10.5, color=INK, after=8, line=1.45)

    section_heading(doc, "二、解决了什么问题")
    para(doc,
         "WMS 的问题排查有一个结构性矛盾：提出问题的人和使用答案的人，不在同一个世界里。",
         size=10.5, color=INK, after=6, line=1.45)

    pains = [
        ("痛点一　提问的人说不清，答的人找不到。",
         "产品、测试、交付顾问、售前、售后看到的是业务现象（拣货单提交报错、库存对不上、报表取数不对），"
         "答案却分散在后端 / PC / PDA 三个 GitLab 仓库的代码里，跨端、跨模块、跨版本。"
         "过去只能「在群里喊一句」，把问题交给研发翻译一遍。"),
        ("痛点二　每一次「帮我看一下」，都在切碎研发的时间。",
         "按正常流程，这些问题多数要先提供数据库与业务场景，再由研发开发、配置、测试，"
         "最后给出回复和处理结果，单次预计 0.5～2 小时（不含等待时间）；交付侧从提出问题到拿到答复，"
         "平均还要再等约 3 小时。统计期内 15 天共 686 次提问，按研发口径折算需要 320.0 人时、"
         "按交付口径折算等待 960.0 人时——这些时间本可以花在版本交付上。"),
        ("痛点三　日志体积大、格式杂、不便流转。",
         "现场发来的往往是几十 MB 甚至更大的日志，且常被打包成 zip / 7z / tar.gz。"
         "人工解包、再按关键字逐段翻找，本身就是一件高重复、低价值的工作。"),
        ("痛点四　想让 AI 帮忙，又怕它越界。",
         "把生产代码与日志交给大模型，团队最担心两件事：改代码、把代码带走。"
         "顾虑没有解决之前，AI 就一直被挡在核心业务场景之外。"),
    ]
    for head, body in pains:
        rich(doc, [(head, True, DEEP), (body, False, INK)],
             size=10.5, after=4, line=1.3, indent=0.62, hanging=0.62)

    chal = fixed_table(doc, 1, 1, [16.6])
    cc = chal.cell(0, 0)
    shade(cc, BG_AMBER)
    cell_borders(cc, {"left": (30, "DF951B")})
    cell_margins(cc, top=0.16, left=0.28, bottom=0.16, right=0.24)
    p = cell_text(cc, "", align=WD_ALIGN_PARAGRAPH.LEFT)
    set_font(p.add_run("本案例要解决的挑战："), 10.5, True, AMBER_D)
    set_font(p.add_run("既要让 AI 看得见三端代码与生产日志，又要让它一个字都改不了、一行代码也带不走；"
                       "同时答案必须可信、可追溯，能直接支撑交付与售后对外答复。"), 10.5, False, AMBER_D)

    doc.add_page_break()

    # ================================================== 第 3 页
    section_heading(doc, "三、使用了哪些 AI 工具")
    sub_heading(doc, "1. 分析引擎与大模型")
    bullet(doc, "DeepSeek Harness（DSH）Agent 内核",
           "——平台唯一的分析引擎：模型自己决定下一步查什么、读哪一段，一次提问通常要跑多轮工具调用。")
    bullet(doc, "大模型可插拔",
           "——「模型配置」页维护模型地址、API 格式、APIKey、模型名与 5 档思考级别，换模型不改一行代码。")
    bullet(doc, "反问工具 ask_user_question",
           "——模型拿不准时把问题挂到页面上等你拍板，它只能「问人」，读不了任何文件。")

    sub_heading(doc, "2. 交给 AI 的工具只有 8 个，且全部只读（经 MCP 回授）")
    tools = [
        ("list_projects", "列出可分析的项目 / 分支 / 最新提交"),
        ("list_dir", "列出项目下指定目录的内容"),
        ("find_files", "按文件名或路径关键字定位文件"),
        ("search_code", "代码全文检索，返回路径 / 行号 / 上下文"),
        ("read_file", "读取文件的指定行区间"),
        ("list_logs", "列出本次提问上传的日志文件"),
        ("search_log", "在上传日志里检索关键字"),
        ("read_log", "读取日志的指定行区间"),
    ]
    tt = fixed_table(doc, 4, 2, [8.3, 8.3])
    for i in range(4):
        for j in range(2):
            name, desc = tools[i * 2 + j]
            c = tt.cell(i, j)
            cell_borders(c, {"bottom": (4, "E3E8F2")})
            cell_margins(c, top=0.08, left=0.10, bottom=0.08, right=0.10)
            cell_text(c, "", size=9.5)
            p = c.paragraphs[0]
            set_font(p.add_run(name), 9.5, True, BRIGHT, name="Consolas")
            set_font(p.add_run("　" + desc), 9.5, False, INK)

    para(doc, "", size=4, after=2)
    sub_heading(doc, "3. 只读不是一句承诺，而是三层防护")
    bullet(doc, "接口层", "：写接口根本不存在——平台没有改代码、提交、打包下载的能力。")
    bullet(doc, "过滤器层", "：只读过滤器把所有 PUT / PATCH 请求一律拒绝（405）。")
    bullet(doc, "内核层", "：内核里根本没有文件写入、执行命令、联网与打包下载这些工具。")
    bullet(doc, "配套约束", "：空间按项目绑定、多人并发只读提问；每次提问全量进审计、逐条留痕、永久保留。")

    para(doc, "", size=4, after=4)
    doc.add_picture(os.path.join(ASSETS, "flow.png"), width=Cm(14.6))
    doc.paragraphs[-1].alignment = WD_ALIGN_PARAGRAPH.CENTER
    caption(doc, "图 1　一次提问的完整链路：从「上传日志 + 一句提问」到「根因 + 修复建议 + 证据链」", after=3)

    doc.add_page_break()

    # ================================================== 第 4 页
    section_heading(doc, "四、应用效果说明")
    sub_heading(doc, "1. 核心指标")
    m = [["核心指标", "本期数值", "核心指标", "本期数值"],
         ["提问总次数", "686 次", "人工时长（研发口径，1 小时 / 次）", "320.0 人时"],
         ["有效业务提问", "658 次（96%）", "交付等待时间（交付口径，3 小时 / 条）", "960.0 人时"],
         ["参与人数 / 项目数", "34 人 / 12 个项目", "AI 累计处理时长", "40.5 小时"],
         ["为研发释放工时", "约 320 人时（约 40 人日）", "为交付释放等待", "约 960 人时（约 120 人日）"]]
    mt = fixed_table(doc, 5, 4, [4.5, 3.8, 4.3, 4.0])
    for i, row in enumerate(m):
        for j, val in enumerate(row):
            c = mt.cell(i, j)
            if i == 0:
                shade(c, BG_DEEP)
                cell_text(c, val, size=9, bold=True, color=WHITE,
                          align=WD_ALIGN_PARAGRAPH.CENTER)
            else:
                if j % 2 == 0:
                    shade(c, BG_GRAY)
                if i == 4:
                    shade(c, "FFF7E6")
                cell_borders(c, {"bottom": (4, "E3E8F2")})
                cell_text(c, val, size=9, bold=(j % 2 == 1),
                          color=DEEP if j % 2 == 1 else INK,
                          align=WD_ALIGN_PARAGRAPH.LEFT if j % 2 == 0 else WD_ALIGN_PARAGRAPH.RIGHT)
            cell_margins(c, top=0.07, left=0.12, bottom=0.07, right=0.12)

    sub_heading(doc, "2. 大家到底在问什么")
    rows = [("系统配置 / 参数开关 / 定时任务", "123", "18%", "6.6", "194 秒", "57.0"),
            ("系统报错排查", "120", "17%", "13.0", "391 秒", "65.0"),
            ("功能说明 / 业务逻辑", "114", "17%", "4.5", "143 秒", "60.0"),
            ("自定义报表 / SQL 取数", "87", "13%", "3.7", "155 秒", "40.0"),
            ("扩展字段（表达式 / 自定义列）", "66", "10%", "3.5", "191 秒", "30.0"),
            ("其他 5 类合计", "148", "22%", "9.1", "221 秒", "68.0"),
            ("合计（有效业务提问）", "658", "96%", "40.5", "222 秒", "320.0")]
    head = ["问题类型", "提问次数", "占全部", "AI 耗时 (h)", "平均耗时", "人工时长 (h)"]
    widths = [5.4, 2.1, 1.7, 2.3, 2.2, 2.9]
    t2 = fixed_table(doc, len(rows) + 1, 6, widths)
    for j, val in enumerate(head):
        c = t2.cell(0, j)
        shade(c, BG_DEEP)
        cell_margins(c, top=0.07, left=0.10, bottom=0.07, right=0.10)
        cell_text(c, val, size=8, bold=True, color=WHITE,
                  align=WD_ALIGN_PARAGRAPH.LEFT if j == 0 else WD_ALIGN_PARAGRAPH.RIGHT)
    for i, row in enumerate(rows, start=1):
        last = (i == len(rows))
        for j, val in enumerate(row):
            c = t2.cell(i, j)
            if last:
                shade(c, "E8EEFF")
            elif i % 2 == 0:
                shade(c, BG_GRAY)
            cell_borders(c, {"bottom": (4, "E9EDF5")})
            cell_margins(c, top=0.03, left=0.10, bottom=0.03, right=0.10)
            cell_text(c, val, size=8, bold=last or j == 0,
                      color=DEEP if last else INK,
                      align=WD_ALIGN_PARAGRAPH.LEFT if j == 0 else WD_ALIGN_PARAGRAPH.RIGHT)
    caption(doc, "表 2　各类型提问量与耗时（按提问次数排序）。「其他 5 类」＝自定义校验、数据问题排查、接口对接 / "
                 "回传 ERP、流程设计 / 审批流、权限与账号；分项为四舍五入后相加，合计以审计日志原始统计为准。")

    sub_heading(doc, "3. 效果小结")
    bullet(doc, "已经进入日常使用，不是试点。", "15 天里每天都有提问，单日最多 18 人同时使用，人均 20 次；"
           "提问量从上线首日 20 次增长到高峰 87 次 / 日。")
    bullet(doc, "最占研发时间的场景被接走了。", "系统配置 / 参数开关 / 定时任务、系统报错排查、功能说明 / 业务逻辑"
           "三类合计占有效业务提问的 54%——正是过去最消耗研发精力的地方。")
    bullet(doc, "时间账算得清。", "若这些提问全部由研发处理，按正常流程需先提供数据库与业务场景，再开发、配置、测试并给出"
           "回复和处理结果，单次预计 0.5～2 小时（不含等待）；按平均 1 小时左右计算需 320.0 人时，"
           "AI 处理仅花 40.5 小时，为研发释放约 320 人时（约 40 人日）。")

    doc.add_page_break()

    # ================================================== 第 5 页
    section_heading(doc, "五、展示材料")
    doc.add_picture(os.path.join(ASSETS, "chart_effect.png"), width=Cm(16.6))
    doc.paragraphs[-1].alignment = WD_ALIGN_PARAGRAPH.CENTER
    caption(doc, "图 2　各类型提问「AI 实际耗时」与「折算人工耗时（研发口径，1 小时 / 次）」对比"
                 "（橙＝AI 实际，蓝＝折算人工）", after=8)

    para(doc, "按交付口径（3 小时 / 条）折算，图中蓝色的折算人工耗时整体为 3 倍，合计 960.0 人时。",
         size=10, color=INK, after=10, line=1.3)

    mat = fixed_table(doc, 1, 1, [16.6])
    mc = mat.cell(0, 0)
    shade(mc, BG_TINT)
    cell_borders(mc, {"left": (36, "DF951B")})
    cell_margins(mc, top=0.18, left=0.30, bottom=0.18, right=0.24)
    p = cell_text(mc, "", align=WD_ALIGN_PARAGRAPH.LEFT)
    set_font(p.add_run("展示材料："), 10.5, True, DEEP)
    set_font(p.add_run("操作演示视频（另附）。完整记录从上传生产日志、输入一句大白话提问，"
                       "到 AI 跨三端代码库多轮检索、给出根因与修复建议的全过程。"), 10.5, False, INK)

    doc.save(DOCX)
    print("saved", DOCX)


if __name__ == "__main__":
    build()
