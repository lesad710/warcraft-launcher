#!/usr/bin/env python3
"""Draws the Blizz4A launcher icon: an ice-blue snowflake inside a gold ring with a fiery "4" at its
heart, on a dark frost-to-night field. Writes legacy PNGs and an adaptive icon."""
import os, sys, math
from PIL import Image, ImageDraw, ImageFont, ImageFilter

OUT = sys.argv[1]
GOLD, GOLD_DK, GOLD_LT = (226, 186, 98), (140, 98, 34), (255, 232, 168)
ICE, ICE_LT, ICE_DK = (120, 200, 255), (225, 245, 255), (40, 110, 190)
BG_TOP, BG_BOT = (16, 30, 58), (4, 6, 14)

def background(size):
    im = Image.new("RGBA", (size, size))
    d = ImageDraw.Draw(im)
    for y in range(size):
        t = y / (size - 1)
        c = tuple(int(BG_TOP[i] * (1 - t) + BG_BOT[i] * t) for i in range(3))
        d.line([(0, y), (size, y)], fill=c + (255,))
    glow = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    ImageDraw.Draw(glow).ellipse([size * .16, size * .16, size * .84, size * .84], fill=(70, 150, 255, 110))
    return Image.alpha_composite(im, glow.filter(ImageFilter.GaussianBlur(size * .09)))

def emblem(size):
    """Ring + snowflake + 4 on transparency, drawn at 4x and downsampled."""
    S = size * 4
    im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    c = S / 2
    # gold ring
    R = S * .40
    d.ellipse([c - R, c - R, c + R, c + R], outline=GOLD_DK, width=int(S * .05))
    d.ellipse([c - R + S * .012, c - R + S * .012, c + R - S * .012, c + R - S * .012], outline=GOLD, width=int(S * .026))
    # snowflake: six arms with two pairs of barbs each
    flake = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    fd = ImageDraw.Draw(flake)
    arm, w = S * .33, int(S * .03)
    for k in range(6):
        ang = math.radians(90 + 60 * k)
        ex, ey = c + arm * math.cos(ang), c - arm * math.sin(ang)
        fd.line([(c, c), (ex, ey)], fill=ICE, width=w)
        for f, blen in ((.55, .11), (.80, .07)):
            bx, by = c + arm * f * math.cos(ang), c - arm * f * math.sin(ang)
            for sgn in (-1, 1):
                ba = ang + sgn * math.radians(45)
                fd.line([(bx, by), (bx + S * blen * math.cos(ba), by - S * blen * math.sin(ba))], fill=ICE, width=int(w * .8))
        fd.ellipse([ex - w, ey - w, ex + w, ey + w], fill=ICE_LT)
    glow = flake.filter(ImageFilter.GaussianBlur(S * .02))
    im = Image.alpha_composite(im, glow)
    im = Image.alpha_composite(im, flake)
    d = ImageDraw.Draw(im)
    # dark disc behind the 4
    r = S * .15
    d.ellipse([c - r, c - r, c + r, c + r], fill=(10, 14, 28, 255), outline=GOLD, width=int(S * .014))
    # fiery 4: orange with a hot yellow inner stroke
    font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf", int(S * .22))
    bb = d.textbbox((0, 0), "4", font=font)
    tx, ty = c - (bb[0] + bb[2]) / 2, c - (bb[1] + bb[3]) / 2
    fire = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(fire).text((tx, ty), "4", font=font, fill=(255, 120, 20, 255))
    im = Image.alpha_composite(im, fire.filter(ImageFilter.GaussianBlur(S * .012)))
    d = ImageDraw.Draw(im)
    d.text((tx, ty), "4", font=font, fill=(255, 214, 90), stroke_width=int(S * .006), stroke_fill=(200, 70, 10))
    return im.resize((size, size), Image.LANCZOS)

dens = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}
for name, k in dens.items():
    d = os.path.join(OUT, f"mipmap-{name}")
    os.makedirs(d, exist_ok=True)
    s = int(48 * k)
    icon = background(s)
    icon = Image.alpha_composite(icon, emblem(s))
    mask = Image.new("L", (s, s), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, s - 1, s - 1], radius=s * .22, fill=255)
    sq = Image.new("RGBA", (s, s), (0, 0, 0, 0)); sq.paste(icon, (0, 0), mask)
    sq.save(os.path.join(d, "ic_launcher.png"))
    rmask = Image.new("L", (s, s), 0); ImageDraw.Draw(rmask).ellipse([0, 0, s - 1, s - 1], fill=255)
    rd = Image.new("RGBA", (s, s), (0, 0, 0, 0)); rd.paste(icon, (0, 0), rmask)
    rd.save(os.path.join(d, "ic_launcher_round.png"))
    # adaptive layers: 108dp, artwork inside the 66dp safe zone
    a = int(108 * k)
    fg = Image.new("RGBA", (a, a), (0, 0, 0, 0))
    e = emblem(int(72 * k)); fg.paste(e, ((a - e.width) // 2, (a - e.height) // 2), e)
    fg.save(os.path.join(d, "ic_launcher_foreground.png"))
    background(a).save(os.path.join(d, "ic_launcher_background.png"))
any_ = os.path.join(OUT, "mipmap-anydpi-v26"); os.makedirs(any_, exist_ok=True)
xml = ('<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
       '    <background android:drawable="@mipmap/ic_launcher_background" />\n'
       '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n</adaptive-icon>\n')
for n in ("ic_launcher.xml", "ic_launcher_round.xml"):
    open(os.path.join(any_, n), "w").write(xml)
print("ok")
