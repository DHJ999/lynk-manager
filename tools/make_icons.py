#!/usr/bin/env python3
"""从 assets/icon-master.png（1024x1024 RGBA 原图）重新生成各密度图标。

背景：车机是 160dpi（mdpi），系统只取 mipmap-mdpi 的图，而 OneOS 桌面把图标
画在 160x160 px 的格子里。mdpi 桶如果只有标准的 48px，桌面放大 3.3 倍就糊。
所以 mdpi 这里给 256px（2 倍余量）；其余密度桶按标准尺寸缩放，
xxxhdpi 192px 供 App 内 IconLoader 使用。

用法：
    python tools/make_icons.py
    python tools/make_icons.py path/to/icon-master.png
"""
import os
import sys
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "assets", "icon-master.png")
RES = os.path.join(ROOT, "app", "src", "main", "res")

# 目录 -> 目标像素
TARGETS = {
    "mipmap-mdpi": 256,     # 车机 160dpi 用这桶；桌面画 160px
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}
APP_ICON = (ROOT, "app-icon.png", 512)


def main():
    src = Image.open(SRC).convert("RGBA")
    if src.width != src.height:
        raise SystemExit("icon-master.png 必须是正方形: %s" % (src.size,))
    for folder, px in TARGETS.items():
        out = os.path.join(RES, folder, "ic_launcher.png")
        src.resize((px, px), Image.LANCZOS).save(out, optimize=True)
        print("%-16s %dx%d  %d bytes" % (folder, px, px, os.path.getsize(out)))
    root, name, px = APP_ICON
    out = os.path.join(root, name)
    src.resize((px, px), Image.LANCZOS).save(out, optimize=True)
    print("%-16s %dx%d  %d bytes" % (name, px, px, os.path.getsize(out)))


if __name__ == "__main__":
    main()
