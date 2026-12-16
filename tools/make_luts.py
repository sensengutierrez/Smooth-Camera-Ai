"""Generates LumaCam's own looks as 33-point .cube files for the app and the site."""
import colorsys
import pathlib

N = 33
ROOT = pathlib.Path(__file__).resolve().parent.parent


def clamp(x):
    return min(1.0, max(0.0, x))


def luma(c):
    return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]


def sat(c, s):
    y = luma(c)
    return [y + (v - y) * s for v in c]


def curve(x, k):
    """Blend towards a smooth S-curve."""
    return x + (x * x * (3 - 2 * x) - x) * k


def fade(x, lo, hi):
    return lo + x * (hi - lo)


def split(c, shadow, light):
    y = clamp(luma(c))
    return [v + shadow[i] * (1 - y) ** 2 * min(1, y * 6) + light[i] * y * y * min(1, (1 - y) * 6) for i, v in enumerate(c)]


def golden(c):
    c = [curve(v, .35) for v in sat(c, 1.06)]
    c = split(c, (.01, .0, -.015), (.05, .015, -.05))
    return [fade(v, .02, .99) for v in c]


def teal_amber(c):
    c = [curve(v, .5) for v in sat(c, 1.1)]
    return split(c, (-.05, .015, .05), (.06, .01, -.06))


def soft_film(c):
    c = [curve(v, .2) for v in sat(c, .85)]
    c = split(c, (.0, .01, .02), (.025, .015, -.01))
    return [fade(v, .07, .95) for v in c]


def cool_morning(c):
    c = [curve(v, .2) for v in sat(c, .95)]
    return [fade(v, .03, 1) for v in split(c, (-.015, .0, .035), (-.03, .0, .035))]


def deep_mono(c):
    y = curve(clamp(.35 * c[0] + .5 * c[1] + .15 * c[2]), .7)
    return [y, y, y]


def hue_shift(c, rules):
    """rules: (centre hue, width, hue offset, saturation gain, brightness gain), hues in degrees, smoothly feathered."""
    h, s, v = colorsys.rgb_to_hsv(*[clamp(x) for x in c])
    h *= 360
    dh, ds, dv = 0.0, 1.0, 1.0
    for centre, width, off, sg, vg in rules:
        d = abs((h - centre + 180) % 360 - 180)
        w = max(0.0, 1 - d / width)
        w = w * w * (3 - 2 * w) * min(1, s * 5)
        dh += off * w
        ds += (sg - 1) * w
        dv += (vg - 1) * w
    return list(colorsys.hsv_to_rgb(((h + dh) % 360) / 360, clamp(s * ds), clamp(v * dv)))


def island_blue(c):
    c = hue_shift(c, [(215, 70, -3, 1.55, 1.0), (110, 70, 8, 1.35, 1.02), (10, 45, 0, 1.25, 1.0)])
    c = [curve(v, .45) for v in c]
    return split(c, (-.01, .0, .02), (-.02, .0, .02))


def lagoon(c):
    c = hue_shift(c, [(215, 75, -22, 1.5, 1.02), (110, 60, 4, 1.2, .95), (8, 45, -6, 1.45, 1.0)])
    c = [curve(v, .55) for v in c]
    return split(c, (-.03, .01, .03), (.0, .01, .01))


def old_cinema(c):
    c = hue_shift(c, [(105, 75, -48, .95, .96), (215, 80, -18, .55, 1.0), (10, 50, 10, 1.1, .98)])
    c = [curve(v, .35) for v in sat(c, .88)]
    c = split(c, (.0, .008, .0), (.01, .015, -.02))
    return [fade(v, .03, .95) for v in c]


def ember(c):
    c = hue_shift(c, [(15, 50, 2, 1.45, 1.0), (105, 60, 5, 1.4, 1.08), (215, 70, -8, .75, .9)])
    c = [curve(v, .8) for v in c]
    return split(c, (.02, -.01, -.02), (.04, .02, -.02))


LOOKS = {"Island Blue": island_blue, "Lagoon": lagoon, "Old Cinema": old_cinema, "Ember": ember,
         "Golden Hour": golden, "Teal Amber": teal_amber, "Soft Film": soft_film,
         "Cool Morning": cool_morning, "Deep Mono": deep_mono}

for name, fn in LOOKS.items():
    rows = [f'TITLE "{name}"', f"LUT_3D_SIZE {N}", ""]
    m = N - 1
    for b in range(N):
        for g in range(N):
            for r in range(N):
                rows.append(" ".join(f"{clamp(v):.5f}" for v in fn([r / m, g / m, b / m])))
    for d in ("app/src/main/assets/luts", "docs/luts"):
        (ROOT / d / (name.replace(" ", "_") + ".cube")).write_text("\n".join(rows) + "\n")
