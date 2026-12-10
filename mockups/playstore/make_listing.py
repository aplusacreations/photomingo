"""Build Play Store listing assets from the demo captures.

Outputs to mockups/playstore/ (next to this script):
  01..05-*.png   framed 1080x1920 phone screenshots with captions
  feature-graphic-1024x500.png
  icon-512.png
"""
from PIL import Image, ImageDraw, ImageFont, ImageFilter
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__))).replace("\\", "/")
OUT = f"{ROOT}/playstore"
os.makedirs(OUT, exist_ok=True)

FONT_B = "C:/Windows/Fonts/segoeuib.ttf"
FONT_R = "C:/Windows/Fonts/segoeui.ttf"
CREAM = (253, 246, 236)
PINK = ((232, 86, 123), (201, 62, 98))
TEAL = ((46, 196, 182), (30, 156, 145))

# --- new logo, circle-cropped -------------------------------------------------
icon = Image.open(f"{ROOT}/logo-concepts/playstore-icon-512.png").convert("RGBA")
_row = [icon.getpixel((x, icon.height // 2)) for x in range(icon.width)]
_ink = [x for x, p in enumerate(_row) if min(p[:3]) < 235]  # non-white
_r = (_ink[-1] - _ink[0]) / 2 + 1
_cx = (_ink[0] + _ink[-1]) / 2
mask = Image.new("L", icon.size, 0)
ImageDraw.Draw(mask).ellipse((_cx - _r, _cx - _r, _cx + _r, _cx + _r), fill=255)
icon.putalpha(mask)


def patch_logo(im, dim):
    """Replace the old pink logo (circle x27..95, y86..154) with the new one."""
    im = im.convert("RGBA")
    bg = im.getpixel((200, 122))
    d = ImageDraw.Draw(im)
    d.rectangle((22, 81, 100, 159), fill=bg)  # wipe old circle incl. antialias fringe
    logo = icon.resize((70, 70), Image.LANCZOS)
    if dim < 1.0:
        rgb = logo.convert("RGB").point(lambda v: int(v * dim))
        logo = Image.merge("RGBA", (*rgb.split(), logo.split()[3]))
    im.alpha_composite(logo, (26, 85))
    return im


def gradient(w, h, c0, c1):
    base = Image.new("RGB", (1, h))
    for y in range(h):
        t = y / (h - 1)
        base.putpixel((0, y), tuple(int(c0[i] + (c1[i] - c0[i]) * t) for i in range(3)))
    return base.resize((w, h))


def frame(shot, title, sub, colors, out_path):
    W, H = 1080, 1920
    canvas = gradient(W, H, *colors).convert("RGBA")
    d = ImageDraw.Draw(canvas)

    # caption
    ft = ImageFont.truetype(FONT_B, 66)
    size = 38
    fs = ImageFont.truetype(FONT_R, size)
    while d.textlength(sub, font=fs) > 960 and size > 24:
        size -= 1
        fs = ImageFont.truetype(FONT_R, size)
    tw = d.textlength(title, font=ft)
    d.text(((W - tw) / 2, 120), title, font=ft, fill=CREAM)
    sw = d.textlength(sub, font=fs)
    d.text(((W - sw) / 2, 215), sub, font=fs, fill=CREAM + (225,))

    # phone image: width 820, rounded top corners, dark bezel, bleeds off bottom
    pw = 820
    ph = int(shot.height * pw / shot.width)
    s = shot.convert("RGBA").resize((pw, ph), Image.LANCZOS)
    r = 52
    m = Image.new("L", s.size, 0)
    ImageDraw.Draw(m).rounded_rectangle((0, 0, pw - 1, ph + r), r, fill=255)
    s.putalpha(m)

    bez = 14
    x0, y0 = (W - pw) // 2, 330
    # soft shadow
    sh = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    ImageDraw.Draw(sh).rounded_rectangle(
        (x0 - bez, y0 - bez, x0 + pw + bez, H + 100), r + bez, fill=(0, 0, 0, 120))
    sh = sh.filter(ImageFilter.GaussianBlur(28))
    canvas.alpha_composite(sh)
    ImageDraw.Draw(canvas).rounded_rectangle(
        (x0 - bez, y0 - bez, x0 + pw + bez, H + 100), r + bez, fill=(20, 16, 26, 255))
    canvas.alpha_composite(s, (x0, y0))
    canvas.convert("RGB").save(out_path, optimize=True)


shots = [
    ("demo_gallery.png", 1.0, "One gallery. All your photos.",
     "Device · Dropbox · OneDrive · pCloud · Google Photos · WebDAV", PINK, "01-gallery"),
    ("demo_duplicates.png", None, "Find duplicates across clouds",
     "Pick where each copy lives, in bulk", TEAL, "02-duplicates"),
    ("demo_filter.png", 0.4, "Filter by source or folder",
     "Pick exactly which sources you see", PINK, "03-filter"),
    ("demo_cloud.png", 0.4, "See what isn't backed up",
     "Show only photos missing from a cloud", TEAL, "04-backup-status"),
    ("demo_settings.png", None, "Back up and clean up",
     "Upload the gaps, reclaim the space", PINK, "05-settings"),
]
for fn, dim, title, sub, colors, name in shots:
    im = Image.open(f"{ROOT}/demo-screens/{fn}")
    if dim is not None:
        im = patch_logo(im, dim)
    frame(im, title, sub, colors, f"{OUT}/{name}.png")
    print("wrote", name)

# --- feature graphic: banner edges + the real logo mark + wordmark -----------
b = Image.open(f"{ROOT}/kofi/banner-v1.png").convert("RGB")
tw = int(round(b.height * 1024 / 500))
x = (b.width - tw) // 2
fg = b.crop((x, 0, x + tw, b.height)).resize((1024, 500), Image.LANCZOS).convert("RGBA")
rect = (198, 36, 906, 464)  # region holding the illustrated bird + old text
ring = [fg.getpixel((px, py)) for px in range(rect[0]-6, rect[2]+6, 4) for py in (rect[1]-6, rect[3]+6)] +        [fg.getpixel((px, py)) for py in range(rect[1]-6, rect[3]+6, 4) for px in (rect[0]-6, rect[2]+6)]
cream = [c for c in ring if min(c[:3]) > 200]  # drop decoration pixels
cream.sort(key=lambda c: sum(c[:3]))
mean = tuple(cream[len(cream) // 2][:3]) + (255,)
ImageDraw.Draw(fg).rectangle(rect, fill=mean)
mark = icon.resize((300, 300), Image.LANCZOS)
fg.alpha_composite(mark, (235, 100))
d = ImageDraw.Draw(fg)
INK = (43, 34, 48)
TEALD = (30, 156, 145)
size = 82
fw = ImageFont.truetype(FONT_B, size)
while d.textlength("Photomingo", font=fw) > 1024 - 565 - 40:
    size -= 2
    fw = ImageFont.truetype(FONT_B, size)
ft2 = ImageFont.truetype(FONT_R, 32)
d.text((565, 168), "Photomingo", font=fw, fill=INK)
d.text((568, 275), "One gallery. All your photos.", font=ft2, fill=TEALD)
fg.convert("RGB").save(f"{OUT}/feature-graphic-1024x500.png", optimize=True)
print("wrote feature graphic")

# --- 512 icon (Play wants 32-bit PNG, no rounding: Play masks it) -------------
Image.open(f"{ROOT}/logo-concepts/playstore-icon-512.png").convert("RGBA").save(
    f"{OUT}/icon-512.png", optimize=True)
print("wrote icon")
