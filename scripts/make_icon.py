#!/usr/bin/env python3
"""生成 EasyTier 特别版的应用图标（纯 P2P 组网风格，无汽车元素）。

依赖：Pillow。运行：python3 scripts/make_icon.py
产出：app/src/main/res/mipmap-*/ic_launcher*.png、drawable/ic_stat_notify.png
改配色/节点位置后重跑即可覆盖。
"""
from PIL import Image, ImageDraw, ImageFilter
from pathlib import Path

S = 1024  # 源画布尺寸，缩小到各密度时自带抗锯齿
RES = Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "res"

# ---- 配色 ----
BG_TOP = (28, 58, 74)      # 深青蓝
BG_BOTTOM = (11, 24, 34)   # 近黑蓝
NODE_CORE = (79, 227, 176)  # 中心节点：亮青绿
NODE_OUT = (127, 216, 255)  # 外围节点：亮青
LINK = (94, 200, 190)      # 连线：青绿

# 节点（相对 S 的比例）
CENTER = (0.50, 0.485, 0.052)  # x, y, radius
OUTER = [
    (0.50, 0.235, 0.034),
    (0.275, 0.640, 0.034),
    (0.725, 0.640, 0.034),
]
EDGES = [(0, 1), (1, 2), (2, 0)]  # 外围互连成三角


def px(v):
    return int(v * S)


def rounded_mask(radius_ratio=0.22):
    m = Image.new("L", (S, S), 0)
    ImageDraw.Draw(m).rounded_rectangle(
        [0, 0, S - 1, S - 1], radius=px(radius_ratio), fill=255
    )
    return m


def gradient():
    g = Image.new("RGB", (S, S))
    d = ImageDraw.Draw(g)
    for y in range(S):
        t = y / (S - 1)
        c = tuple(int(BG_TOP[i] * (1 - t) + BG_BOTTOM[i] * t) for i in range(3))
        d.line([(0, y), (S, y)], fill=c)
    return g


def glow_layer():
    """节点 + 连线的辉光（高斯模糊后叠加）。"""
    layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    cx, cy, cr = CENTER
    for i, j in EDGES:
        a, b = OUTER[i], OUTER[j]
        d.line([(px(a[0]), px(a[1])), (px(b[0]), px(b[1]))],
               fill=(*LINK, 90), width=px(0.012))
    for x, y, r in OUTER:
        d.line([(px(cx), px(cy)), (px(x), px(y))], fill=(*LINK, 110), width=px(0.012))
    for x, y, r in [CENTER] + OUTER:
        d.ellipse([px(x - r), px(y - r), px(x + r), px(y + r)],
                  fill=(*NODE_CORE, 200))
    return layer.filter(ImageFilter.GaussianBlur(px(0.035)))


def artwork(canvas, with_bg=True):
    """在 canvas 上画节点与连线。"""
    d = ImageDraw.Draw(canvas)

    # 辉光
    if with_bg:
        canvas.alpha_composite(glow_layer())
        d = ImageDraw.Draw(canvas)

    cx, cy, cr = CENTER

    # 连线：外围三角 + 中心辐射
    for i, j in EDGES:
        a, b = OUTER[i], OUTER[j]
        d.line([(px(a[0]), px(a[1])), (px(b[0]), px(b[1]))],
               fill=(*LINK, 210), width=px(0.008))
    for x, y, r in OUTER:
        d.line([(px(cx), px(cy)), (px(x), px(y))],
               fill=(*LINK, 235), width=px(0.010))

    # 节点：外圈描边 + 实心 + 高光点
    def node(x, y, r, color):
        x, y, r = px(x), px(y), px(r)
        d.ellipse([x - r, y - r, x + r, y + r], outline=(*color, 230), width=px(0.008))
        ir = int(r * 0.62)
        d.ellipse([x - ir, y - ir, x + ir, y + ir], fill=(*color, 255))
        hr = int(r * 0.22)
        d.ellipse([x - ir * 0.45 - hr, y - ir * 0.45 - hr,
                   x - ir * 0.45 + hr, y - ir * 0.45 + hr], fill=(255, 255, 255, 230))

    for x, y, r in OUTER:
        node(x, y, r, NODE_OUT)
    node(cx, cy, cr, NODE_CORE)
    return canvas


def build_launcher(round_shape=False):
    img = gradient().convert("RGBA")
    img.alpha_composite(glow_layer())
    artwork(img)
    mask = Image.new("L", (S, S), 0)
    md = ImageDraw.Draw(mask)
    if round_shape:
        md.ellipse([0, 0, S - 1, S - 1], fill=255)
    else:
        md.rounded_rectangle([0, 0, S - 1, S - 1], radius=px(0.22), fill=255)
    img.putalpha(mask)
    return img


def build_foreground():
    """自适应图标前景：透明底，只有图案。"""
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    return artwork(img, with_bg=False)


def build_notify():
    """通知栏小图标：白色单色剪影（系统会自动着色）。"""
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    cx, cy, cr = CENTER
    for i, j in EDGES:
        a, b = OUTER[i], OUTER[j]
        d.line([(px(a[0]), px(a[1])), (px(b[0]), px(b[1]))], fill=(255, 255, 255, 255), width=px(0.014))
    for x, y, r in OUTER:
        d.line([(px(cx), px(cy)), (px(x), px(y))], fill=(255, 255, 255, 255), width=px(0.016))
    for x, y, r in OUTER:
        d.ellipse([px(x - r), px(y - r), px(x + r), px(y + r)], fill=(255, 255, 255, 255))
    d.ellipse([px(cx - cr), px(cy - cr), px(cx + cr), px(cy + cr)], fill=(255, 255, 255, 255))
    return img


# 各密度的 launcher 尺寸；foreground 是 launcher 的 1.5 倍（自适应图标规范）
DENSITIES = {
    "mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192,
}


def main():
    square = build_launcher(False)
    circle = build_launcher(True)
    fg = build_foreground()

    for density, size in DENSITIES.items():
        d = RES / f"mipmap-{density}"
        d.mkdir(parents=True, exist_ok=True)
        square.resize((size, size), Image.LANCZOS).save(d / "ic_launcher.png")
        circle.resize((size, size), Image.LANCZOS).save(d / "ic_launcher_round.png")
        # 自适应图标前景规范：108dp / 48dp = 2.25 倍
        fsize = int(round(size * 2.25))
        fg.resize((fsize, fsize), Image.LANCZOS).save(d / "ic_launcher_foreground.png")
        print(f"{density}: launcher {size}px, foreground {fsize}px")

    notify = build_notify().resize((96, 96), Image.LANCZOS)
    nd = RES / "drawable"
    nd.mkdir(parents=True, exist_ok=True)
    notify.save(nd / "ic_stat_notify.png")
    print("drawable/ic_stat_notify.png: 96px")

    # 预览图（放在项目外，不进构建与仓库）
    preview = Path("C:/Users/Alan/WorkBuddy/2026-11-29-00-39-47/icon-preview.png")
    square.resize((512, 512), Image.LANCZOS).convert("RGB").save(preview)
    print(f"预览：{preview}")


if __name__ == "__main__":
    main()
