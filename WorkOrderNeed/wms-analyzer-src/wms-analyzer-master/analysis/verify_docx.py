# -*- coding: utf-8 -*-
"""交付前核对 Word：版式硬指标 + 把全文打出来对数字。

版式检查（不能靠看图，就靠算）：①每张表总宽 ≤ 正文宽度；②图片宽度 ≤ 正文宽度；
③每段都有 eastAsia 字体设置（否则中文在部分环境会回退成宋体）；④没有空表格/空行残留。
"""
import sys
from docx import Document
from docx.shared import Cm

from paths import p

PATH = next((a for a in sys.argv[1:] if not a.startswith("-")),
            p("WMS智能问答项目运行情况与效益汇报.docx"))
CONTENT_W = 17.0

doc = Document(PATH)
sec = doc.sections[0]
usable = (sec.page_width - sec.left_margin - sec.right_margin) / 360000.0
print("页面：%.1f × %.1f cm，正文可用宽度 %.2f cm" % (
    sec.page_width / 360000.0, sec.page_height / 360000.0, usable))

bad = []
for i, t in enumerate(doc.tables, 1):
    w = sum((c.width or 0) for c in t.rows[0].cells) / 360000.0
    status = "OK" if w <= usable + 0.01 else "超宽!"
    if w > usable + 0.01:
        bad.append("表%d 宽 %.2fcm" % (i, w))
    print("  表%d：%d 行 × %d 列，总宽 %.2f cm  %s" % (i, len(t.rows), len(t.columns), w, status))

from docx.oxml.ns import qn
imgs = doc.inline_shapes
for i, s in enumerate(imgs, 1):
    w = s.width / 360000.0
    print("  图%d：宽 %.2f cm  %s" % (i, w, "OK" if w <= usable + 0.01 else "超宽!"))
    if w > usable + 0.01:
        bad.append("图%d 宽 %.2fcm" % (i, w))

nofont = 0
for p in doc.paragraphs:
    for r in p.runs:
        rPr = r._element.find(qn("w:rPr"))
        rf = rPr.find(qn("w:rFonts")) if rPr is not None else None
        if rf is None or rf.get(qn("w:eastAsia")) is None:
            # 只含图片的 run 不需要字体设置，不算问题
            if r._element.findall(qn("w:drawing")) or r._element.findall(qn("w:pict")):
                continue
            nofont += 1
            print("   ! 缺字体：%r" % p.text[:60])
print("缺少 eastAsia 字体的 run：%d %s" % (nofont, "OK" if nofont == 0 else "需修"))
if nofont:
    bad.append("%d 个 run 缺中文字体" % nofont)

empty = sum(1 for p in doc.paragraphs if not p.text.strip() and not p.runs)
print("空段落：%d" % empty)
print("段落总数：%d，表格总数：%d，图片：%d" % (len(doc.paragraphs), len(doc.tables), len(imgs)))
print("版式检查：%s" % ("全部通过" if not bad else "有问题 → " + "；".join(bad)))

if "-q" not in sys.argv:
    print("\n" + "=" * 100)
    body = doc.element.body
    ti = 0
    for child in body.iterchildren():
        if child.tag.endswith("}p"):
            text = "".join(n.text or "" for n in child.iter(qn("w:t")))
            if text.strip():
                print(text)
        elif child.tag.endswith("}tbl"):
            ti += 1
            t = doc.tables[ti - 1]
            print("[表 %d] %d 行" % (ti, len(t.rows)))
            for row in t.rows:
                print("   | " + " | ".join(c.text.strip() for c in row.cells))
