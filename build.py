"""
بناء نسخة exe من البرنامج لويندوز.
الاستخدام:  python build.py
الناتج:      dist/VideoDownloader.exe
"""
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
BUILD.mkdir(exist_ok=True)


def make_ytdlp_zip():
    """نسخة yt-dlp مرفقة داخل البرنامج (يمكن استبدالها بتحديث تلقائي لاحقًا)."""
    import yt_dlp
    pkg = Path(yt_dlp.__file__).parent
    out = BUILD / "yt-dlp.zip"
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for f in pkg.rglob("*"):
            if f.is_file() and "__pycache__" not in f.parts:
                z.write(f, Path("yt_dlp") / f.relative_to(pkg))
    print("yt-dlp.zip:", yt_dlp.version.__version__, f"{out.stat().st_size / 1e6:.1f} MB")


def make_icon():
    from PIL import Image, ImageDraw
    size = 256
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=64, fill="#22c55e")
    dark = "#062b14"
    w = 24
    d.line([(128, 56), (128, 152)], fill=dark, width=w)
    d.line([(88, 112), (128, 152), (168, 112)], fill=dark, width=w, joint="curve")
    for (x, y) in [(128, 56), (88, 112), (168, 112)]:
        d.ellipse([x - w / 2, y - w / 2, x + w / 2, y + w / 2], fill=dark)
    d.rounded_rectangle([64, 176, 192, 200], radius=12, fill=dark)
    img.save(BUILD / "icon.ico", sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])


SPEC = r'''
# -*- mode: python ; coding: utf-8 -*-
from PyInstaller.utils.hooks import collect_data_files, collect_submodules

hidden = collect_submodules("yt_dlp") + ["waitress", "qrcode.image.svg"]
try:
    hidden += collect_submodules("yt_dlp_ejs")
    ejs_data = collect_data_files("yt_dlp_ejs")
except Exception:
    ejs_data = []

a = Analysis(
    ["app.py"],
    pathex=[],
    datas=[("static", "static"), ("build/yt-dlp.zip", ".")]
          + collect_data_files("imageio_ffmpeg") + ejs_data,
    hiddenimports=hidden,
    excludes=["tkinter.test", "unittest", "pytest", "numpy", "PIL"],
)
# yt-dlp نفسه يُحمّل من yt-dlp.zip (حتى يمكن تحديثه)، لكن تحليله أعلاه يضمن إدراج كل ما يحتاجه من مكتبات بايثون
a.pure = [m for m in a.pure if not (m[0] == "yt_dlp" or m[0].startswith("yt_dlp."))]

pyz = PYZ(a.pure)
exe = EXE(
    pyz, a.scripts, a.binaries, a.datas, [],
    name="VideoDownloader",
    icon="build/icon.ico",
    console=True,
    upx=False,
)
'''


def main():
    make_ytdlp_zip()
    make_icon()
    spec = ROOT / "VideoDownloader.spec"
    spec.write_text(SPEC, encoding="utf-8")
    subprocess.check_call([sys.executable, "-m", "PyInstaller", "--noconfirm", "--clean", str(spec)], cwd=ROOT)
    exe = ROOT / "dist" / "VideoDownloader.exe"
    print(f"\nتم البناء: {exe}  ({exe.stat().st_size / 1e6:.0f} MB)")


if __name__ == "__main__":
    main()
