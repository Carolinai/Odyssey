# -*- coding: utf-8 -*-
"""画汇报用图：各问题类型的「AI 实际耗时」与「折算人工耗时」分组柱状图（单位统一为小时）。

两条系列、两种颜色、**一条刻度**：
    橙 = AI 实际耗时（小时）
    蓝 = 折算人工耗时（小时）= 该类型提问按 1 小时/次折算，不含排队等待
同单位同刻度，橙柱比蓝柱矮多少就是省下来的比例，不需要换算。

横轴用**简称**（全称见表 2，顺序与表一致），这样文字不用旋转也能排得开、看着干净。
交付方不看图，版式靠**程序化校验**兜底：每个标签/数值/标题的像素宽度都算出来，
放不下就直接报错退出（宁可不给图，也不给一张压字或越界的图）。
"""
import csv
import math

from paths import p
from PIL import Image, ImageDraw, ImageFont

FONT = "C:/Windows/Fonts/msyh.ttc"
FONT_B = "C:/Windows/Fonts/msyhbd.ttc"
BG = (255, 255, 255)
INK = (35, 41, 51)
MUTED = (120, 128, 140)
GRID = (233, 237, 243)
AXIS = (198, 205, 214)

C_AI = (232, 149, 62)      # 橙：AI 实际耗时
C_DEV = (56, 116, 203)     # 蓝：折算人工耗时

SHORT = {"SYS": "系统配置", "ERR": "报错排查", "FN": "功能说明", "RPT": "报表/SQL",
         "EXT": "扩展字段", "CHK": "自定义校验", "DATA": "数据问题", "IF": "接口对接",
         "FLOW": "流程设计", "AUTH": "权限账号"}

W, H = 1600, 720
PLOT_X0, PLOT_X1 = 140, 1560
PLOT_TOP, PLOT_BOTTOM = 196, 620
PLOT_H = PLOT_BOTTOM - PLOT_TOP
BAR_W, BAR_GAP = 44, 14
RADIUS = 6

TITLE = "各问题类型：AI 实际耗时 与 折算人工耗时"
SUB = "横轴为类型简称（全称见表 2）；单位：小时，统计期内合计；人工耗时按 1 小时/次折算，不含排队等待"

CHECKS = []


def f(size, bold=False):
    return ImageFont.truetype(FONT_B if bold else FONT, size)


def tw(d, text, font):
    return d.textlength(text, font=font)


def check(name, got, limit):
    CHECKS.append((name, got, limit, got <= limit))
    if got > limit:
        raise SystemExit("版式越界：%s = %.0fpx > 上限 %.0fpx" % (name, got, limit))


def load(path=p("summary.tsv")):
    out = []
    for r in csv.DictReader(open(path, encoding="utf-8"), delimiter="\t"):
        if r["code"] == "NOISE":
            continue
        out.append(dict(code=r["code"], name=SHORT.get(r["code"], r["type"]), n=int(r["n"]),
                        ai=float(r["ms"]) / 3600000.0, dev=float(r["dev_mid_h"])))
    out.sort(key=lambda r: -r["n"])   # 问得多的排左边（顺序仍看得出"什么问得多"）
    return out


def nice_step(x):
    e = math.floor(math.log10(x))
    base = 10 ** e
    m = x / base
    for c in (1, 2, 2.5, 5, 10):
        if m <= c + 1e-9:
            return c * base
    return 10 * base


def axis(mx, ks=(4, 5, 6)):
    """先按 4 等分找整齐的步长（柱状图刻度少一点更清爽），再挑浪费最少的那种等分。"""
    need = mx * 1.18          # 柱顶要给数值标签留一截白
    best = None
    for k in ks:
        step = nice_step(need / k)
        vmax = step * k
        if vmax < mx:
            continue
        waste = vmax / need
        if best is None or waste < best[0]:
            best = (waste, vmax, step, k)
    return best[1], best[2], best[3]


def lab(v):
    return "%d" % v if abs(v - round(v)) < 1e-9 else "%.1f" % v


def column(rows, out=p("chart-questions.png")):
    n = len(rows)
    slot = (PLOT_X1 - PLOT_X0) / float(n)
    group = BAR_W * 2 + BAR_GAP
    side = (slot - group) / 2.0
    vmax, step, k = axis(max(r["dev"] for r in rows))

    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    ft, fs = f(44, True), f(25)
    fl, fv, fw = f(24), f(19, True), f(21)

    check("标题宽度", tw(d, TITLE, ft), PLOT_X1)
    d.text((PLOT_X0, 34), TITLE, font=ft, fill=INK)
    check("副标题宽度", tw(d, SUB, fs), PLOT_X1)
    d.text((PLOT_X0, 100), SUB, font=fs, fill=MUTED)

    # 刻度 + 横向网格
    check("纵轴刻度标签", max(tw(d, lab(step * i), fw) for i in range(k + 1)), PLOT_X0 - 30)
    for i in range(k + 1):
        y = PLOT_BOTTOM - PLOT_H * i / float(k)
        if i:
            d.line([(PLOT_X0, y), (PLOT_X1, y)], fill=GRID, width=1)
        t = lab(step * i)
        d.text((PLOT_X0 - 14 - tw(d, t, fw), y - 15), t, font=fw, fill=MUTED)
    d.line([(PLOT_X0, PLOT_BOTTOM), (PLOT_X1, PLOT_BOTTOM)], fill=AXIS, width=2)

    check("横轴简称宽度", max(tw(d, r["name"], fl) for r in rows), slot - 8)
    check("柱顶留白（放数值标签）", 34, (vmax - max(r["dev"] for r in rows)) / vmax * PLOT_H)

    # 数值标签不能压到相邻柱：标签半宽 + 4px 余量 < 柱半宽 + 柱间距
    longest = "%.1f" % max(max(r["dev"] for r in rows), max(r["ai"] for r in rows))
    check("数值标签不压相邻柱", tw(d, longest, fv) / 2.0 + 4, BAR_W / 2.0 + BAR_GAP)

    for i, r in enumerate(rows):
        gx = PLOT_X0 + slot * i + side
        cx = PLOT_X0 + slot * i + slot / 2.0
        for j, (v, col) in enumerate([(r["ai"], C_AI), (r["dev"], C_DEV)]):
            bx = gx + j * (BAR_W + BAR_GAP)
            bh = PLOT_H * v / vmax
            top = PLOT_BOTTOM - bh
            if bh >= 2 * RADIUS:
                d.rounded_rectangle([bx, top, bx + BAR_W, PLOT_BOTTOM], radius=RADIUS, fill=col)
                # 把底部圆角补成直角，柱脚才稳稳落在轴上
                d.rectangle([bx, PLOT_BOTTOM - RADIUS, bx + BAR_W, PLOT_BOTTOM], fill=col)
            else:
                d.rectangle([bx, top, bx + BAR_W, PLOT_BOTTOM], fill=col)
            t = "%.1f" % v
            d.text((bx + BAR_W / 2.0 - tw(d, t, fv) / 2.0, top - 26), t, font=fv, fill=col)
        d.text((cx - tw(d, r["name"], fl) / 2.0, PLOT_BOTTOM + 14), r["name"], font=fl, fill=INK)

    d.text((PLOT_X0, PLOT_BOTTOM + 56), "纵轴单位：小时（统计期内合计）", font=f(21), fill=MUTED)

    lx, ly = PLOT_X0, 146
    for label, col in [("AI 实际耗时（小时）", C_AI), ("折算人工耗时（小时）", C_DEV)]:
        d.rounded_rectangle([lx, ly, lx + 26, ly + 16], radius=4, fill=col)
        d.text((lx + 36, ly - 6), label, font=fs, fill=INK)
        lx += 36 + tw(d, label, fs) + 56
    check("图例宽度", lx - PLOT_X0, W - PLOT_X0 - 20)

    img.save(out)
    return img


def main():
    rows = load()
    column(rows)
    print("--- 版式校验 ---")
    for name, got, limit, ok in CHECKS:
        print("  %-24s %7.0f / %7.0f  %s" % (name, got, limit, "OK" if ok else "越界"))
    print("已生成 analysis/chart-questions.png（%dx%d，%d 个类型 × 2 系列）" % (W, H, len(rows)))


if __name__ == "__main__":
    main()
