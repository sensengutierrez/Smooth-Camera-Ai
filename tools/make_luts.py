"""Generates LumaCam's own looks as 33-point .cube files for the app and the site."""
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


LOOKS = {"Golden Hour": golden, "Teal Amber": teal_amber, "Soft Film": soft_film,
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
