"""Generates the Overtime app icon for the Windows app (master PNG, window icon PNG, multi-size ICO) and,
optionally, the Android app's launcher icon layers.

Design (2026-12-13): Next Player's rounded play triangle, hollow (a smaller copy cut out of its middle), in near
black (#0A0A0B) on a circle with a light-to-deeper blue gradient (#B4E3F9 top-left to #5EB6E6 bottom-right),
a soft light glow behind the triangle, and the triangle raised off the surface: a soft shadow below-right of
it and a lit top-left edge, over the flat long shadow at 45 degrees. The circle casts a soft drop shadow. Both apps share this look; on Android the
circle sits on a transparent background. (Until 2026-12-13: a flat #8AD0F2 wavy "cookie" shape traced from the
Android Studio icon, with a flat long shadow; set CIRCLE = False and RAISED = False for that look.)

Symbols in tools/symbols: play_rounded_108px.svg (Next Player's launcher glyph, GPL-3.0 like the Android app)
and wavy_outline_128px.svg (the outline traced from the Android Studio icon).

Run from the repo root:
    python tools/make_icon.py
    python tools/make_icon.py --android <OvertimeAndroid>/app/src/main/res
"""
import argparse
import math
import re
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
ICON_DIR = ROOT / "composeApp" / "icons"
RES_DIR = ROOT / "composeApp" / "src" / "jvmMain" / "resources"
SYMBOLS = Path(__file__).resolve().parent / "symbols"

BACKGROUND = (0x8A, 0xD0, 0xF2)  # light blue (#8AD0F2): the flat colour of the old wavy icon
GRADIENT = ((0xB4, 0xE3, 0xF9), (0x5E, 0xB6, 0xE6))  # top-left, bottom-right of the circle (None: flat)
CIRCLE = True                 # a plain circle; False draws the wavy Android Studio outline
RAISED = True                 # the triangle raised with a soft shadow and a lit edge
LONG_SHADOW = True            # the flat long shadow at 45 degrees (kept with the raised look, as the user asked)
GLYPH = (0x0A, 0x0A, 0x0B)       # near black (#0A0A0B)

ICO_SIZES = [16, 20, 24, 32, 40, 48, 64, 96, 128, 256]
SS = 8                        # supersampling factor (at least 1024 px are drawn)

SHAPE_SHARE = 0.93            # the wavy shape's width as a share of the icon (room for its drop shadow)
WAVE_DEPTH = 0.8              # share of the Android Studio outline's wave depth (shallower waves)
PLAY_SHARE = 0.50             # the triangle's height as a share of the icon (0.44 until the user asked for bigger)
PLAY_HOLE = 0.36              # the hollow inside: the same triangle at this scale, with the same centre point,
PLAY_HOLE_SHIFT = -0.02       # then moved this share of the triangle's height to the right (negative: left)
# Where the triangle is centred: 0 = its centroid (looks too far right), 1 = its bounding box centre (looks
# too far left); the point this far between the two goes in the icon's middle.
PLAY_CENTRE = 0.5

GLOW_RADIUS = 0.36            # soft light disc behind the triangle, as a share of the icon
GLOW_BLUR = 0.06
GLOW_OPACITY = 0.35

# Flat "long shadow": the triangle's silhouette dragged at 45 degrees to the bottom-right edge, darkest at the
# triangle and fading towards the far corner, cut off at the shape's edge.
LONG_SHADOW_OPACITY = 0.16
LONG_SHADOW_FADE = 0.75       # share of the opacity lost by the bottom-right corner

# The shape's own drop shadow, as in the Android Studio icon: the same shape in 20 % black, 1.17/128 lower.
DROP_OPACITY = 0.2
DROP_OFFSET = 1.171 / 128

# Raised triangle and soft drop shadow (shares of the icon width): mockup "E" turned down to 55 % (option "B",
# 2026-12-13), so it's only a little 3D.
CIRCLE_SHARE = 0.98            # the circle's diameter as a share of the shape box (0.94 until the user asked for bigger)
SOFT_DROP_OFFSET = 0.0192
SOFT_DROP_BLUR = 0.0146
SOFT_DROP_OPACITY = 0.2825
RAISE_OFFSET = (0.0077, 0.0121)
RAISE_BLUR = 0.0077
RAISE_OPACITY = 0.2475
EDGE_COLOUR = (0x6A, 0x7A, 0x88)
EDGE_WIDTH = 0.0044
EDGE_BLUR = 0.003
EDGE_OPACITY = 0.495

# ---- tiny SVG path reader (M L H V Q T C S Z, absolute and relative) -------------------

_TOKEN = re.compile(r"[MmLlHhVvQqTtCcSsZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
_ARGS = {"M": 2, "L": 2, "H": 1, "V": 1, "Q": 4, "T": 2, "C": 6, "S": 4, "Z": 0}
_STEPS = 16


def _quad(p0, p1, p2):
    return [((1 - t) ** 2 * p0[0] + 2 * (1 - t) * t * p1[0] + t * t * p2[0],
             (1 - t) ** 2 * p0[1] + 2 * (1 - t) * t * p1[1] + t * t * p2[1])
            for t in (i / _STEPS for i in range(1, _STEPS + 1))]


def _cubic(p0, p1, p2, p3):
    return [((1 - t) ** 3 * p0[0] + 3 * (1 - t) ** 2 * t * p1[0] + 3 * (1 - t) * t * t * p2[0] + t ** 3 * p3[0],
             (1 - t) ** 3 * p0[1] + 3 * (1 - t) ** 2 * t * p1[1] + 3 * (1 - t) * t * t * p2[1] + t ** 3 * p3[1])
            for t in (i / _STEPS for i in range(1, _STEPS + 1))]


def parse_path(d):
    """Flattens an SVG path into a list of closed polygons (lists of (x, y))."""
    tokens = _TOKEN.findall(d)
    polygons, current = [], []
    x = y = sx = sy = 0.0
    last_ctrl, last_cmd, cmd, i = None, None, None, 0
    while i < len(tokens):
        if tokens[i].isalpha():
            cmd = tokens[i]
            i += 1
        elif cmd in ("M", "m"):
            cmd = "L" if cmd == "M" else "l"  # extra pairs after a move are lines
        up = cmd.upper()
        rel = cmd.islower()
        args = [float(t) for t in tokens[i:i + _ARGS[up]]]
        i += _ARGS[up]
        ox, oy = (x, y) if rel else (0.0, 0.0)
        if up == "M":
            if len(current) > 2:
                polygons.append(current)
            x, y = ox + args[0], oy + args[1]
            sx, sy = x, y
            current = [(x, y)]
        elif up == "L":
            x, y = ox + args[0], oy + args[1]
            current.append((x, y))
        elif up == "H":
            x = (x if rel else 0.0) + args[0]
            current.append((x, y))
        elif up == "V":
            y = (y if rel else 0.0) + args[0]
            current.append((x, y))
        elif up in ("Q", "T"):
            if up == "Q":
                c = (ox + args[0], oy + args[1])
                end = (ox + args[2], oy + args[3])
            else:
                c = (2 * x - last_ctrl[0], 2 * y - last_ctrl[1]) if last_cmd in ("Q", "T") else (x, y)
                end = (ox + args[0], oy + args[1])
            current += _quad((x, y), c, end)
            last_ctrl = c
            x, y = end
        elif up in ("C", "S"):
            if up == "C":
                c1 = (ox + args[0], oy + args[1])
                c2 = (ox + args[2], oy + args[3])
                end = (ox + args[4], oy + args[5])
            else:
                c1 = (2 * x - last_ctrl[0], 2 * y - last_ctrl[1]) if last_cmd in ("C", "S") else (x, y)
                c2 = (ox + args[0], oy + args[1])
                end = (ox + args[2], oy + args[3])
            current += _cubic((x, y), c1, c2, end)
            last_ctrl = c2
            x, y = end
        elif up == "Z":
            if len(current) > 2:
                polygons.append(current)
            current = []
            x, y = sx, sy
        last_cmd = up
    if len(current) > 2:
        polygons.append(current)
    return polygons


def _symbol(name):
    svg = (SYMBOLS / name).read_text()
    return parse_path(re.search(r'\sd="([^"]+)"', svg).group(1))[0]


def _bounds(points):
    xs = [p[0] for p in points]
    ys = [p[1] for p in points]
    return min(xs), max(xs), min(ys), max(ys)


def _shallower(points, depth):
    """Pulls every point of a wavy outline towards its outer radius, so the waves are [depth] as deep."""
    cx = sum(p[0] for p in points) / len(points)
    cy = sum(p[1] for p in points) / len(points)
    radii = [math.hypot(x - cx, y - cy) for x, y in points]
    outer = max(radii)
    return [(cx + (x - cx) * (outer - (outer - r) * depth) / r, cy + (y - cy) * (outer - (outer - r) * depth) / r)
            for (x, y), r in zip(points, radii)]


PLAY = _symbol("play_rounded_108px.svg")
OUTLINE = _shallower(_symbol("wavy_outline_128px.svg"), WAVE_DEPTH)


def _fill(points, s, box, centre, dx=0.0, dy=0.0, height=False):
    """Fills [points] scaled so their width (or height) is [box] px, with [centre] at the canvas middle."""
    x0, x1, y0, y1 = _bounds(points)
    scale = box / ((y1 - y0) if height else (x1 - x0))
    cx, cy = centre
    mask = Image.new("L", (s, s), 0)
    ImageDraw.Draw(mask).polygon(
        [(s / 2 + dx + (x - cx) * scale, s / 2 + dy + (y - cy) * scale) for x, y in points], fill=255)
    return mask


def _shape_mask(s, box, dy=0.0):
    if CIRCLE:
        r = box * CIRCLE_SHARE / 2
        mask = Image.new("L", (s, s), 0)
        ImageDraw.Draw(mask).ellipse([s / 2 - r, s / 2 - r + dy, s / 2 + r, s / 2 + r + dy], fill=255)
        return mask
    x0, x1, y0, y1 = _bounds(OUTLINE)
    return _fill(OUTLINE, s, box, ((x0 + x1) / 2, (y0 + y1) / 2), dy=dy)


def play_centre():
    """The triangle's point that goes in the icon's middle: PLAY_CENTRE of the way from its centroid to its
    box centre."""
    x0, x1, y0, y1 = _bounds(PLAY)
    centroid, box = (2 * x0 + x1) / 3, (x0 + x1) / 2
    return centroid + (box - centroid) * PLAY_CENTRE, (y0 + y1) / 2


def _play_masks(s, height):
    """The solid triangle and its hole: the same triangle scaled by PLAY_HOLE about the centre point, so the
    hole's own centre point is in the icon's middle too."""
    cx, cy = play_centre()
    solid = _fill(PLAY, s, height, (cx, cy), height=True)
    x0, x1, y0, y1 = _bounds(PLAY)
    shift = PLAY_HOLE_SHIFT * (y1 - y0)
    hole = _fill([(cx + (x - cx) * PLAY_HOLE + shift, cy + (y - cy) * PLAY_HOLE) for x, y in PLAY], s,
                 height * PLAY_HOLE, (cx, cy), height=True)
    return solid, hole


def _scaled(mask, opacity):
    return mask.point(lambda v: round(v * opacity))


def _shifted(mask, dx, dy):
    """[mask] moved by (dx, dy) pixels, with empty space coming in at the edges."""
    out = Image.new("L", mask.size, 0)
    out.paste(mask, (round(dx), round(dy)))
    return out


def _long_shadow(glyph, length):
    """The glyph dragged diagonally (down and right) by up to [length] px: every shift 0..length,
    built by doubling (shift 1, 2, 4, ...) so it costs a handful of image operations."""
    acc = glyph
    k = 1
    while k < length:
        acc = ImageChops.lighter(acc, _shifted(acc, k, k))
        k *= 2
    return acc


def _diagonal_fade(s):
    """255 in the top-left corner down to (1 - LONG_SHADOW_FADE) * 255 in the bottom-right."""
    v = Image.linear_gradient("L").resize((s, s))  # 0 at the top, 255 at the bottom
    h = v.transpose(Image.Transpose.TRANSPOSE)     # 0 at the left, 255 at the right
    diagonal = ImageChops.add(h, v, scale=2.0)      # (x + y) / 2
    return diagonal.point(lambda d: round(255 * (1 - LONG_SHADOW_FADE * d / 255)))


def _paint(img, colour, alpha):
    img.paste(Image.new("RGBA", img.size, colour + (255,)), (0, 0), alpha)


def _gradient(s, icon):
    """GRADIENT across the icon's square (top-left light, bottom-right deep), centred on an s x s canvas."""
    n = max(1, round(icon))
    ramp = Image.linear_gradient("L").resize((n, n)).rotate(45, expand=False)
    light, deep = GRADIENT
    face = Image.composite(Image.new("RGBA", (n, n), deep + (255,)), Image.new("RGBA", (n, n), light + (255,)), ramp)
    out = Image.new("RGBA", (s, s), deep + (255,))
    out.paste(face, (round((s - n) / 2), round((s - n) / 2)))
    return out


def _draw(s, icon):
    """The whole icon, [icon] px wide, centred on a transparent s x s canvas."""
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    box = icon * SHAPE_SHARE
    shape = _shape_mask(s, box)
    if RAISED:
        drop = _shape_mask(s, box, dy=SOFT_DROP_OFFSET * icon).filter(ImageFilter.GaussianBlur(icon * SOFT_DROP_BLUR))
        _paint(img, (0, 0, 0), _scaled(drop, SOFT_DROP_OPACITY))
    else:
        _paint(img, (0, 0, 0), _scaled(_shape_mask(s, box, dy=DROP_OFFSET * box), DROP_OPACITY))
    if GRADIENT:
        img.paste(_gradient(s, icon), (0, 0), shape)
    else:
        _paint(img, BACKGROUND, shape)

    glow = Image.new("L", (s, s), 0)
    r = icon * GLOW_RADIUS
    ImageDraw.Draw(glow).ellipse([s / 2 - r, s / 2 - r, s / 2 + r, s / 2 + r], fill=255)
    glow = _scaled(glow.filter(ImageFilter.GaussianBlur(icon * GLOW_BLUR)), GLOW_OPACITY)
    _paint(img, (255, 255, 255), ImageChops.multiply(glow, shape))

    solid, hole = _play_masks(s, icon * PLAY_SHARE)
    glyph = ImageChops.subtract(solid, hole)
    if LONG_SHADOW:
        # The long shadow comes from the solid triangle and stays out of the hole, which shows the plain shape
        shadow = _scaled(ImageChops.multiply(_long_shadow(solid, s), _diagonal_fade(s)), LONG_SHADOW_OPACITY)
        _paint(img, (0, 0, 0), ImageChops.subtract(ImageChops.multiply(shadow, shape), hole))
    if RAISED:
        # The triangle sits on the surface: a soft shadow below-right of it, then a lit top-left edge.
        dx, dy = RAISE_OFFSET
        raised = _shifted(glyph, icon * dx, icon * dy).filter(ImageFilter.GaussianBlur(icon * RAISE_BLUR))
        _paint(img, (0, 0, 0), _scaled(ImageChops.multiply(raised, shape), RAISE_OPACITY))
        _paint(img, GLYPH, glyph)
        edge = ImageChops.subtract(glyph, _shifted(glyph, icon * EDGE_WIDTH, icon * EDGE_WIDTH))
        _paint(img, EDGE_COLOUR, _scaled(edge.filter(ImageFilter.GaussianBlur(icon * EDGE_BLUR)), EDGE_OPACITY))
    else:
        _paint(img, GLYPH, glyph)
    return img


# ---- Windows icon ---------------------------------------------------------------------

def render(size):
    s = max(size * SS, 1024)
    return _draw(s, s).resize((size, size), Image.LANCZOS)


def write_windows():
    ICON_DIR.mkdir(parents=True, exist_ok=True)
    RES_DIR.mkdir(parents=True, exist_ok=True)

    render(1024).save(ICON_DIR / "overtime.png")
    render(512).save(RES_DIR / "overtime_icon.png")  # window + taskbar icon; 512 px stays sharp on high-DPI screens

    images = [render(size) for size in ICO_SIZES]
    images[-1].save(
        ICON_DIR / "overtime.ico",
        sizes=[(size, size) for size in ICO_SIZES],
        append_images=images[:-1],
    )
    print("Wrote", ICON_DIR / "overtime.png", ICON_DIR / "overtime.ico", RES_DIR / "overtime_icon.png")


# ---- Android launcher icon ------------------------------------------------------------

# Adaptive icon layers are 108 dp; launchers show at most the middle 72 dp through their mask. The
# shape is drawn whole in the foreground on a transparent background, ICON_DP wide, so it fits inside every
# common mask (circle, squircle, rounded square).
ADAPTIVE_DP = 108
ICON_DP = 70
DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}
LEGACY_DP = 48
SPLASH_DP = 288


def write_android(res):
    res = Path(res)
    for name, density in DENSITIES.items():
        folder = res / f"mipmap-{name}"
        folder.mkdir(parents=True, exist_ok=True)
        px = round(ADAPTIVE_DP * density)
        s = px * SS
        fg = _draw(s, s * ICON_DP / ADAPTIVE_DP).resize((px, px), Image.LANCZOS)
        fg.save(folder / "ic_launcher_foreground.webp", lossless=True)
        legacy = render(round(LEGACY_DP * density))
        legacy.save(folder / "ic_launcher.webp", lossless=True)
        legacy.save(folder / "ic_launcher_round.webp", lossless=True)

    # Splash (windowSplashScreenAnimatedIcon, no icon background): a 288 dp icon of which the middle 192 dp
    # circle shows, the same 2/3 as an adaptive layer, so it's the launcher foreground drawn bigger. Only
    # xxxhdpi: other densities scale it down.
    folder = res / "drawable-xxxhdpi"
    folder.mkdir(parents=True, exist_ok=True)
    px = SPLASH_DP * 4
    s = px * 2
    _draw(s, s * ICON_DP / ADAPTIVE_DP).resize((px, px), Image.LANCZOS).save(folder / "ic_splash.webp", lossless=True)

    # Recents (TaskDescription icon, see the app's RecentsIcon.kt): the whole icon as a flat bitmap, so One UI
    # shows it as it is instead of cropping the adaptive icon into a circle.
    render(LEGACY_DP * 4).save(folder / "ic_recents.webp", lossless=True)
    print("Wrote Android launcher icons under", res)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--android", metavar="RES_DIR", help="also write the Android app's launcher icons")
    args = parser.parse_args()
    write_windows()
    if args.android:
        write_android(args.android)


if __name__ == "__main__":
    main()
