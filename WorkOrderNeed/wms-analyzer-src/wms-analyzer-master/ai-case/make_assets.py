# -*- coding: utf-8 -*-
"""生成案例材料所需的两张图：架构流程示意 与 效果对比柱状图。"""
import os
from PIL import Image, ImageDraw, ImageFont

OUT = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(OUT, "assets")
os.makedirs(ASSETS, exist_ok=True)

FONT_R = r"C:\Windows\Fonts\msyh.ttc"
FONT_B = r"C:\Windows\Fonts\msyhbd.ttc"

# 取自征集海报的品牌色
BLUE_DEEP = (19, 37, 159)
BLUE_BRIGHT = (27, 101, 223)
BLUE_TINT = (238, 243, 255)
BLUE_LINE = (198, 212, 245)
AMBER = (223, 149, 27)
INK = (34, 38, 45)
GRAY = (110, 118, 130)
WHITE = (255, 255, 255)


def f(path, size):
    return ImageFont.truetype(path, size)


def wrap(draw, text, font, max_w):
    """按渲染宽度折行；中文逐字、英文/数字按词。"""
    lines, cur = [], ""
    for ch in text:
        if ch == "\n":
            lines.append(cur)
            cur = ""
            continue
        trial = cur + ch
        if draw.textlength(trial, font=font) <= max_w:
            cur = trial
        else:
            lines.append(cur)
            cur = ch
    if cur:
        lines.append(cur)
    return lines


def draw_para(draw, text, font, max_w, x, y, fill, line_gap=10, align="left"):
    lines = wrap(draw, text, font, max_w)
    lh = font.size + line_gap
    for i, ln in enumerate(lines):
        xx = x
        if align == "center":
            xx = x + (max_w - draw.textlength(ln, font=font)) / 2
        draw.text((xx, y + i * lh), ln, font=font, fill=fill)
    return y + len(lines) * lh


# ---------------------------------------------------------------- 图 1：流程
def build_flow():
    W, H = 2000, 560
    img = Image.new("RGB", (W, H), WHITE)
    d = ImageDraw.Draw(img)

    ft = f(FONT_B, 32)
    fs = f(FONT_R, 29)

    steps = [
        ("① 提问人", "产品 / 测试 / 交付顾问 / 售前 / 售后", BLUE_TINT),
        ("② 提交", "上传生产日志（压缩包可直接传）＋ 一句大白话提问", WHITE),
        ("③ 平台准入", "项目与分支隔离 · 只读过滤 · 全程审计留痕", BLUE_TINT),
        ("④ DSH 内核", "多轮自主推理、自选工具；8 个只读工具（代码 5 / 日志 3）", WHITE),
        ("⑤ 结论", "根因定位 + 修复建议 + 证据链（文件 / 行号 / 日志行）", BLUE_DEEP),
    ]

    x, bw, gap = 40, 340, 55
    y, bh = 40, 300
    for i, (title, body, bg) in enumerate(steps):
        d.rounded_rectangle([x, y, x + bw, y + bh], radius=12, fill=bg,
                            outline=BLUE_LINE if bg == WHITE else None, width=2)
        d.rounded_rectangle([x, y, x + bw, y + 10], radius=5,
                            fill=AMBER if i == 4 else BLUE_BRIGHT)
        fg = WHITE if bg == BLUE_DEEP else BLUE_DEEP
        if d.textlength(title, font=ft) > bw - 48:
            raise SystemExit(f"标题超出卡片宽度: {title}")
        d.text((x + 24, y + 34), title, font=ft, fill=fg)
        end = draw_para(d, body, fs, bw - 48, x + 24, y + 92,
                        (235, 240, 255) if bg == BLUE_DEEP else GRAY, line_gap=9)
        if end > y + bh - 12:
            raise SystemExit(f"正文超出卡片高度({end - y - bh}px): {body}")
        if i < len(steps) - 1:
            cx = x + bw
            d.line([cx + 8, y + bh / 2, cx + gap - 14, y + bh / 2], fill=BLUE_BRIGHT, width=5)
            d.polygon([(cx + gap - 18, y + bh / 2 - 12), (cx + gap - 18, y + bh / 2 + 12),
                       (cx + gap, y + bh / 2)], fill=BLUE_BRIGHT)
        x += bw + gap

    sy = y + bh + 34
    d.rounded_rectangle([40, sy, 1960, sy + 118], radius=12, fill=(255, 250, 236),
                        outline=(243, 216, 156), width=2)
    d.text((72, sy + 16), "只读是三层防护，不是一句承诺", font=f(FONT_B, 34), fill=(150, 96, 6))
    strip = ("接口层——写接口根本不存在　|　过滤器层——PUT / PATCH 一律 405　|　"
             "内核层——没有文件写入 / 执行命令 / 联网 / 打包下载工具")
    sw = d.textlength(strip, font=f(FONT_R, 27))
    print(f"  底部说明行宽 {sw:.0f}px / 可用 {1960 - 72 - 72}px")
    if sw > 1960 - 72 - 72:
        raise SystemExit("底部说明行超宽")
    d.text((72, sy + 62), strip, font=f(FONT_R, 27), fill=(150, 96, 6))

    p = os.path.join(ASSETS, "flow.png")
    img.save(p, "PNG", dpi=(300, 300))
    print("saved", p, img.size)


# ------------------------------------------------------- 图 2：效果对比柱状图
def build_chart():
    rows = [
        ("系统配置 / 参数 / 定时任务", 6.6, 57.0),
        ("系统报错排查", 13.0, 65.0),
        ("功能说明 / 业务逻辑", 4.5, 60.0),
        ("自定义报表 / SQL 取数", 3.7, 40.0),
        ("扩展字段（表达式 / 自定义列）", 3.5, 30.0),
        ("自定义校验", 3.7, 15.0),
        ("数据问题排查", 2.8, 25.0),
        ("接口对接 / 回传 ERP", 1.7, 19.0),
        ("流程设计 / 审批流", 0.5, 6.0),
        ("权限与账号", 0.4, 3.0),
    ]

    W, H = 2000, 1180
    img = Image.new("RGB", (W, H), WHITE)
    d = ImageDraw.Draw(img)

    fl = f(FONT_R, 30)
    flb = f(FONT_B, 36)
    fnum = f(FONT_B, 30)
    ftick = f(FONT_R, 30)

    left, right, top, bottom = 560, 150, 130, 120
    plot_w = W - left - right
    plot_h = H - top - bottom
    vmax = 70.0
    sx = plot_w / vmax

    # 图例
    d.rounded_rectangle([left, 46, left + 34, 76], radius=4, fill=AMBER)
    d.text((left + 46, 40), "AI 实际耗时", font=flb, fill=INK)
    lx = left + 380
    d.rounded_rectangle([lx, 46, lx + 34, 76], radius=4, fill=BLUE_DEEP)
    legend2 = "折算人工耗时（1 小时 / 次）"
    lw = d.textlength(legend2, font=flb)
    if lx + 46 + lw > W - 40:
        raise SystemExit("图例超出画布宽度")
    d.text((lx + 46, 40), legend2, font=flb, fill=INK)

    # 网格与刻度
    v = 0
    while v <= vmax:
        x = left + v * sx
        d.line([x, top, x, top + plot_h], fill=(233, 236, 242) if v else BLUE_LINE, width=2)
        if v:
            lbl = f"{v:.0f}"
            d.text((x - d.textlength(lbl, font=ftick) / 2, top + plot_h + 16), lbl, font=ftick, fill=GRAY)
        v += 10

    rh = plot_h / len(rows)
    bh = 32
    for i, (name, ai, human) in enumerate(rows):
        cy = top + i * rh
        mid = cy + rh / 2
        nw = d.textlength(name, font=fl)
        if nw > left - 36:
            raise SystemExit(f"分类名超出左侧留白({nw:.0f}px): {name}")
        d.text((left - 26 - nw, mid - fl.size / 2 - 2), name, font=fl, fill=INK)
        # AI
        y1 = mid - bh - 5
        w1 = max(ai * sx, 3)
        d.rounded_rectangle([left, y1, left + w1, y1 + bh], radius=5, fill=AMBER)
        d.text((left + w1 + 12, y1 + 1), f"{ai:g} h", font=fnum, fill=(150, 96, 6))
        # 人工
        y2 = mid + 5
        w2 = human * sx
        d.rounded_rectangle([left, y2, left + w2, y2 + bh], radius=5, fill=BLUE_DEEP)
        txt = f"{human:g} h"
        if left + w2 + 12 + d.textlength(txt, font=fnum) > W - 30:
            raise SystemExit(f"数值标签超出画布: {name} {txt}")
        d.text((left + w2 + 12, y2 + 1), txt, font=fnum, fill=BLUE_DEEP)

    d.line([left, top + plot_h, left + plot_w, top + plot_h], fill=BLUE_LINE, width=3)
    d.text((left, top + plot_h + 52), "单位：小时（h）　·　统计期间 2026-10-12 ～ 2026-10-26，共 15 天",
           font=f(FONT_R, 28), fill=GRAY)

    p = os.path.join(ASSETS, "chart_effect.png")
    img.save(p, "PNG", dpi=(300, 300))
    print("saved", p, img.size)


if __name__ == "__main__":
    build_flow()
    build_chart()
