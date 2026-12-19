"""Generates LumaCam's own looks as 33-point .cube files for the app and the site."""
import colorsys
import hashlib
import os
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


def luma_blue_hd(c):
    """Clean daylight: deep blue sky, lively greens, crisp and bright."""
    c = hue_shift(c, [(212, 65, 2, 1.75, 1.04), (115, 65, 6, 1.5, 1.05), (12, 40, -2, 1.35, 1.02)])
    c = [curve(v, .3) for v in c]
    return split(c, (-.015, .0, .03), (-.015, .005, .02))


def luma_smooth(c):
    """Turquoise skies against deep reds, with soft dark greens."""
    c = hue_shift(c, [(212, 80, -26, 1.7, 1.0), (115, 60, 10, 1.15, .9), (8, 40, -10, 1.5, .98)])
    c = [curve(v, .5) for v in c]
    c = split(c, (-.02, .015, .035), (-.01, .012, .01))
    return [fade(v, .015, .985) for v in c]


def luma_cinema(c):
    """Film-like: pale skies, olive and amber leaves, rust instead of red."""
    c = hue_shift(c, [(110, 80, -54, 1.0, .94), (212, 85, -30, .35, 1.02), (8, 45, 12, 1.05, .95)])
    c = [curve(v, .45) for v in sat(c, .92)]
    c = split(c, (-.005, .01, .012), (.012, .016, -.004))
    return [fade(v, .035, .96) for v in c]


def luma_macro(c):
    """For close-ups: glowing greens, warm dark backgrounds, strong separation."""
    c = hue_shift(c, [(105, 70, 4, 1.45, 1.16), (14, 45, -4, 1.4, .92), (50, 35, 2, 1.25, 1.06), (212, 70, 0, .9, .85)])
    c = [curve(v, .75) for v in c]
    return split(c, (.018, -.004, -.012), (.02, .014, -.008))


def gamma(c, g):
    return [clamp(v) ** g for v in c]


def tokyo_film(c):
    """Airy film: lifted blacks, warm light, mint shadows, pale cyan skies."""
    c = hue_shift(c, [(212, 80, -14, .72, 1.03), (110, 70, -18, .8, 1.0), (10, 45, 4, .95, 1.0)])
    c = [curve(v, .15) for v in sat(c, .9)]
    c = split(c, (-.01, .02, .02), (.045, .02, -.03))
    return [fade(v, .075, .97) for v in c]


def cafe_mood(c):
    """Low and warm, like a café after dark: deep browns, quiet colours, soft highlights."""
    c = gamma(sat(c, .72), 1.32)
    c = hue_shift(c, [(25, 60, -4, 1.2, 1.0), (110, 70, -30, .6, .85), (212, 80, -20, .45, .85)])
    c = [curve(v, .45) for v in c]
    c = split(c, (.012, .004, -.008), (.03, .012, -.03))
    return [fade(v, .02, .93) for v in c]


def forest_matte(c):
    """Dark, deep greens and a matte finish."""
    c = hue_shift(c, [(105, 75, 18, .82, .8), (55, 35, 20, .75, .9), (212, 80, -8, .6, .95), (10, 45, 0, .85, 1.0)])
    c = gamma(sat(c, .85), 1.15)
    c = [curve(v, .35) for v in c]
    c = split(c, (-.01, .012, .01), (.0, .01, .0))
    return [fade(v, .045, .94) for v in c]


def old_town(c):
    """Muted, cool-shadowed city: grey stone, quiet reds."""
    c = hue_shift(c, [(8, 40, 4, .9, .95), (212, 80, -10, .55, 1.0), (110, 70, -25, .6, .92)])
    c = [curve(v, .4) for v in sat(c, .68)]
    c = split(c, (-.012, .006, .022), (.02, .012, -.01))
    return [fade(v, .035, .96) for v in c]


def street_warm(c):
    """Bright street daylight: warm, punchy, teal in the shade."""
    c = hue_shift(c, [(25, 50, -2, 1.15, 1.02), (212, 75, -12, .9, 1.0), (110, 70, -20, .85, .97)])
    c = [curve(v, .45) for v in sat(c, 1.04)]
    c = split(c, (-.025, .008, .02), (.04, .018, -.035))
    return [fade(v, .015, .985) for v in c]


def rain_leaf(c):
    """Rich, wet greens in deep shade."""
    c = hue_shift(c, [(110, 75, -6, 1.2, .82), (60, 35, 25, .9, .85), (10, 45, -4, .7, .95), (212, 80, -10, .7, .9)])
    c = gamma(c, 1.18)
    c = [curve(v, .5) for v in c]
    return split(c, (-.006, .01, .008), (.01, .015, -.004))


def cream(c):
    """Soft and creamy: bright, low contrast, gentle pastel colour."""
    c = [curve(v, -.12) for v in sat(c, .82)]
    c = split(c, (.02, .015, .0), (.03, .02, -.015))
    return [fade(v, .09, .99) for v in c]


def noir_warm(c):
    """Almost black and white, with a little warmth left in the skin."""
    c = [curve(v, .6) for v in sat(c, .22)]
    c = split(c, (.0, .0, .01), (.03, .015, -.015))
    return [fade(v, .02, .97) for v in c]


def filmic(x, contrast, toe=0.0, shoulder=1.0, pivot=0.42):
    """A film-like tone curve: an S around [pivot], a lifted [toe] and a soft [shoulder] instead of hard clipping."""
    x = clamp(x)
    if x < pivot:
        t = x / pivot
        y = pivot * t ** (1 + contrast)
    else:
        t = (x - pivot) / (1 - pivot)
        y = pivot + (1 - pivot) * (1 - (1 - t) ** (1 + contrast))
    return toe + y * (shoulder - toe)


def by_light(c, shadow, mid, light):
    """Adds a colour to shadows, mid-tones and highlights separately, keeping brightness."""
    y = clamp(luma(c))
    ws = (1 - y) ** 2
    wl = y ** 2
    wm = max(0.0, 1 - ws - wl)
    return [v + shadow[i] * ws + mid[i] * wm + light[i] * wl for i, v in enumerate(c)]


def chrome_slide(c):
    """Slide film: deep blue skies, rich reds, dense shadows, punchy."""
    c = hue_shift(c, [(0, 35, 0, 1.35, .88), (30, 30, -6, 1.2, 1.0), (212, 60, 4, 1.45, .78), (110, 60, -10, 1.2, .88)])
    c = sat(c, 1.22)
    c = [filmic(v, 1.0, .0, .985) for v in c]
    return by_light(c, (-.015, -.008, .03), (.02, .006, -.014), (.035, .018, -.025))


def street_neg(c):
    """Classic negative: hard contrast, muted colour, teal shade, warm light, olive greens, brick reds."""
    c = hue_shift(c, [(110, 70, -36, .58, .88), (212, 70, -20, .5, 1.02), (5, 35, 8, .8, .92), (45, 30, -6, .8, 1.0)])
    c = sat(c, .86)
    c = [filmic(v, .95, .05, .93) for v in c]
    return by_light(c, (-.075, .02, .06), (.006, .0, -.012), (.06, .02, -.05))


def portrait_400(c):
    """Portrait negative: gentle contrast, creamy highlights, warm skin, soft greens and blues."""
    c = hue_shift(c, [(110, 70, -20, .66, 1.0), (212, 70, -10, .58, 1.05), (20, 35, 3, 1.08, 1.03)])
    c = sat(c, 1.0)
    c = [filmic(v, .32, .065, .95, .38) for v in c]
    return by_light(c, (-.015, .018, .025), (.035, .012, -.025), (.045, .03, -.012))


def vivid_slide(c):
    """Vivid slide for landscapes: strong greens and blues, clean whites."""
    c = hue_shift(c, [(110, 70, -4, 1.45, .92), (212, 65, 0, 1.5, .85), (40, 35, -2, 1.2, 1.0), (0, 30, 0, 1.25, .95)])
    c = sat(c, 1.12)
    c = [filmic(v, .62, .0, 1.0) for v in c]
    return by_light(c, (-.012, -.004, .018), (.0, .0, .0), (.012, .008, .0))


def cine_print(c):
    """Cinema print: teal shadows and orange light, dense blacks, glowing skin."""
    c = hue_shift(c, [(212, 80, -28, 1.15, .88), (110, 70, 45, .62, .82), (30, 40, -4, 1.2, 1.03)])
    c = [filmic(v, .8, .012, .96) for v in c]
    return by_light(c, (-.1, .03, .09), (.015, .0, -.02), (.09, .03, -.08))


def cine_flat(c):
    """Flat cinema negative: low contrast, quiet colour, cool shadows, for a calm and expensive look."""
    c = hue_shift(c, [(110, 70, -24, .58, .92), (212, 70, -14, .5, 1.0), (10, 40, 5, .8, .97)])
    c = sat(c, .76)
    c = [filmic(v, .18, .085, .9, .4) for v in c]
    return by_light(c, (-.035, .022, .04), (.0, .006, -.004), (.025, .018, -.008))


def mono_grain(c):
    """Black and white through a red filter: dark skies, bright skin, deep blacks."""
    y = clamp(.5 * c[0] + .42 * c[1] + .08 * c[2])
    y = filmic(y, .8, .015, .985)
    return [y + .012 * y * (1 - y), y, y - .01 * y * (1 - y)]


def night_tungsten(c):
    """Tungsten film at night: lamps turn clean white, shadows go blue-teal, reds glow."""
    c = [c[0] * .9, c[1] * .97, min(1.0, c[2] * 1.1)]
    c = hue_shift(c, [(0, 35, 0, 1.4, 1.0), (212, 70, -14, 1.25, .88), (110, 70, 25, .7, .82)])
    c = [filmic(v, .7, .02, .97) for v in c]
    return by_light(c, (-.05, .01, .06), (.0, .0, .0), (.025, .012, -.01))


def vibrance(c, amount):
    """Richer colour the way a good camera does it: dull colours gain most, strong ones little, brightness stays."""
    h, s_, v = colorsys.rgb_to_hsv(*[clamp(x) for x in c])
    s2 = min(1.0, s_ * (1 + amount * (1 - s_) ** 1.5))
    out = list(colorsys.hsv_to_rgb(h, s2, v))
    y, want = luma(out), luma(c)
    return [x * want / y if y > 0.01 else x for x in out]


def richer(look, amount):
    def rich(c):
        return vibrance(look(c), amount)
    return rich


def keep_skin(look, k=0.8):
    """Faces stay natural: mid-saturated orange keeps a part [k] of its own hue and strength."""
    def guarded(c):
        out = look(c)
        h, s, v = colorsys.rgb_to_hsv(*c)
        d = abs((h * 360 - 18 + 180) % 360 - 180)
        w = max(0.0, 1 - max(0.0, d - 12) / 16) * min(1, s * 6) * clamp((0.68 - s) / 0.16) * min(1, v * 4)
        y, want = luma(out), luma(c)
        own = [x * y / want if want > 0.01 else x for x in c]
        return [o + (a - o) * k * w for o, a in zip(out, own)]
    return guarded


def amplify(look, k):
    """A look that barely showed: the same change, k times as much."""
    def more(c):
        out = look(c)
        return [clamp(a + (o - a) * k) for a, o in zip(c, out)]
    return more


# The gentlest looks changed so little that people saw no difference: each is made clearly visible.
for name, k in (("luma_cinema", 2.6), ("old_town", 2.6), ("old_cinema", 2.2), ("cool_morning", 2.2), ("luma_blue_hd", 2.0),
                ("soft_film", 2.0), ("golden", 2.0), ("cine_flat", 1.9), ("street_warm", 1.9), ("luma_smooth", 1.7),
                ("island_blue", 1.7), ("teal_amber", 1.5), ("tokyo_film", 1.5)):
    globals()[name] = amplify(globals()[name], k)
for name in ("luma_blue_hd", "luma_smooth", "luma_cinema", "luma_macro", "tokyo_film", "cafe_mood", "forest_matte", "old_town", "street_warm", "cream"):
    globals()[name] = keep_skin(globals()[name])
# The film looks get the dense, rich colour of a camera's own film modes.
for name, amount in (("chrome_slide", .55), ("street_neg", .7), ("portrait_400", .6), ("cine_print", .5),
                     ("cine_flat", .55), ("night_tungsten", .45), ("vivid_slide", .45)):
    globals()[name] = richer(globals()[name], amount)
# Film changes skin too, as film does; only the worst is kept away from faces.
for name in ("chrome_slide", "street_neg", "portrait_400", "cine_print", "cine_flat", "night_tungsten", "vivid_slide"):
    globals()[name] = keep_skin(globals()[name], 0.4)


# Bold looks: as strong as a look can be while staying clean. Each changes the picture at a glance.
def bold_cine(c):
    """Teal and orange movie grade: deep shadows, teal greens and blues, glowing warm light, warm skin."""
    c = hue_shift(c, [(105, 75, -40, .72, .86), (200, 60, -10, 1.15, .9), (28, 30, 2, 1.3, 1.04)])
    c = [filmic(v, 1.35, .0, .975) for v in c]
    c = [clamp(v) ** 1.16 for v in c]
    return by_light(c, (-.09, .03, .075), (-.01, .004, .01), (.075, .022, -.07))


def bold_moody(c):
    """Dark and quiet: low key, muted colour, green-teal shade, only warm things keep their colour."""
    c = hue_shift(c, [(25, 35, 0, 1.25, 1.0), (110, 80, -30, .6, .82), (210, 70, -15, .65, .85)])
    c = sat(c, .8)
    c = [filmic(clamp(v) ** 1.32, 1.05, .015, .95) for v in c]
    return by_light(c, (-.06, .035, .045), (-.012, .01, .008), (.035, .02, -.02))


def bold_night_neon(c):
    """City night: blue-violet shadows, pink and cyan lights, rich colour, deep black."""
    c = hue_shift(c, [(300, 60, 0, 1.4, 1.05), (190, 50, 0, 1.35, 1.05), (40, 35, -8, 1.15, .95)])
    c = sat(c, 1.25)
    c = [filmic(clamp(v) ** 1.15, 1.25, .0, .98) for v in c]
    return by_light(c, (-.02, -.035, .085), (.012, -.012, .02), (.05, -.01, .03))


def bold_golden(c):
    """Late sun everywhere: gold light, amber skin, warm greens, soft rich shadows."""
    c = hue_shift(c, [(100, 60, -18, 1.1, .95), (210, 60, -8, .9, .95), (35, 35, -2, 1.25, 1.05)])
    c = sat(c, 1.2)
    c = [filmic(clamp(v) ** .96, .85, .02, .985) for v in c]
    return by_light(c, (.03, -.005, -.04), (.05, .018, -.05), (.07, .035, -.07))


def bold_clean(c):
    """Bright and airy, like a product or café shot: lifted light, clean whites, fresh soft colour."""
    c = hue_shift(c, [(100, 60, 6, 1.05, 1.06), (30, 30, 0, 1.05, 1.06)])
    c = sat(c, 1.1)
    c = [filmic(clamp(v) ** .74, .45, .03, 1.0) for v in c]
    return by_light(c, (-.01, .0, .02), (.0, .004, .006), (-.012, .0, .016))


def bold_matte(c):
    """Faded print: grey-brown blacks, olive greens, low colour, strong mid-tone contrast."""
    c = hue_shift(c, [(110, 70, -25, .65, .9), (210, 70, -25, .55, .95), (20, 30, 6, .95, 1.0)])
    c = sat(c, .6)
    c = [filmic(clamp(v) ** 1.25, 1.4, .15, .88) for v in c]
    return by_light(c, (.055, .035, -.015), (.02, .008, -.02), (.03, .018, -.03))


def bold_street(c):
    """Hard street look: strong contrast, deep blacks, punchy but true colour."""
    c = sat(c, 1.22)
    c = [filmic(clamp(v) ** 1.08, 1.7, .0, .99, .46) for v in c]
    return by_light(c, (-.02, .0, .025), (.0, .0, .0), (.02, .008, -.015))


def bold_pastel(c):
    """Soft dream: light, low contrast, pink and mint, milky shadows."""
    c = hue_shift(c, [(340, 60, 8, .9, 1.05), (120, 60, 25, .75, 1.08), (35, 35, -10, .85, 1.05), (210, 60, -12, .8, 1.06)])
    c = sat(c, .82)
    c = [filmic(clamp(v) ** .8, .35, .1, .98) for v in c]
    return by_light(c, (.04, .02, .05), (.02, .005, .012), (.012, .0, .01))


def clean_whites(look, k=0.75):
    """Near-white stays white: a warm or cool grade on a white wall or shirt looks like a stain, not a look."""
    def clean(c):
        out = look(c)
        y = clamp(luma(out))
        w = k * clamp((y - .82) / .16) ** 2
        return [v + (y - v) * w for v in out]
    return clean


for name in ("bold_cine", "bold_moody", "bold_night_neon", "bold_golden", "bold_clean", "bold_matte", "bold_street", "bold_pastel"):
    globals()[name] = clean_whites(keep_skin(globals()[name], 0.65 if name == "bold_moody" else 0.35), .4 if name == "bold_golden" else .75)


def bold_warm_film(c):
    """Warm consumer film: honey skin, yellow-green leaves, creamy highlights, soft deep shadows."""
    c = hue_shift(c, [(100, 60, -22, 1.05, .95), (210, 60, -6, .85, .92), (25, 35, 4, 1.15, 1.03)])
    c = sat(c, 1.12)
    c = [filmic(clamp(v) ** 1.04, 1.05, .05, .96) for v in c]
    return by_light(c, (.015, .01, -.02), (.035, .02, -.035), (.05, .035, -.05))


def bold_fresh(c):
    """Fresh and green: bright clean leaves and flowers, cool clear light, crisp."""
    c = hue_shift(c, [(100, 60, 10, 1.3, 1.05), (340, 50, 0, 1.2, 1.03), (210, 60, -5, 1.1, 1.0)])
    c = sat(c, 1.12)
    c = [filmic(clamp(v) ** .9, 1.0, .02, .99) for v in c]
    return by_light(c, (-.02, .01, .02), (-.005, .008, .006), (-.01, .0, .01))


def bold_sunset(c):
    """Pink sunset: rose light on everything, violet shadows, warm skin."""
    c = hue_shift(c, [(30, 40, -6, 1.15, 1.02), (210, 70, 25, .9, .95), (110, 60, -20, .8, .95)])
    c = [filmic(clamp(v) ** .98, .95, .03, .98) for v in c]
    return by_light(c, (.02, -.03, .05), (.045, .0, .015), (.06, .015, -.01))


def bold_bw(c):
    """Hard black and white with a touch of warmth, deep blacks, bright whites."""
    y = luma(c)
    y = filmic(clamp(y) ** 1.05, 1.6, .0, .99)
    return [clamp(y + .012), clamp(y + .004), clamp(y - .01)]


for name in ("bold_warm_film", "bold_fresh", "bold_sunset"):
    globals()[name] = clean_whites(keep_skin(globals()[name], 0.45), .6)

LOOKS = {"Luma Blue HD": luma_blue_hd, "Luma Smooth": luma_smooth, "Luma Cinema": luma_cinema, "Luma Macro": luma_macro,
         "Island Blue": island_blue, "Lagoon": lagoon, "Old Cinema": old_cinema, "Ember": ember,
         "Golden Hour": golden, "Teal Amber": teal_amber, "Soft Film": soft_film,
         "Cool Morning": cool_morning, "Deep Mono": deep_mono,
         "Tokyo Film": tokyo_film, "Cafe Mood": cafe_mood, "Forest Matte": forest_matte, "Old Town": old_town,
         "Street Warm": street_warm, "Rain Leaf": rain_leaf, "Cream": cream, "Noir Warm": noir_warm,
         "Film Chrome Slide": chrome_slide, "Film Street Neg": street_neg, "Film Portrait 400": portrait_400,
         "Film Vivid Slide": vivid_slide, "Film Cine Print": cine_print, "Film Cine Flat": cine_flat,
         "Film Mono Grain": mono_grain, "Film Night Tungsten": night_tungsten,
         "Bold Cine": bold_cine, "Bold Moody": bold_moody, "Bold Night Neon": bold_night_neon, "Bold Golden": bold_golden,
         "Bold Clean": bold_clean, "Bold Matte": bold_matte, "Bold Street": bold_street, "Bold Pastel": bold_pastel,
         "Bold Warm Film": bold_warm_film, "Bold Fresh": bold_fresh, "Bold Sunset": bold_sunset, "Bold BW": bold_bw}

def owned(numbers, code):
    """Writes the numbers so that their last decimal, far too small to see, proves who made the file (see Mark.kt)."""
    out, block = [], b""
    for i, v in enumerate(numbers):
        if i % 256 == 0:
            block = hashlib.sha256(f"cube|{code}|{i // 256}".encode()).digest()
        n = round(clamp(v) * 1e6)
        if code and n % 2 != block[i % 256 // 8] >> (i % 8) & 1:
            n += -1 if n >= 1000000 else 1
        out.append(f"{n // 1000000}.{n % 1000000:06d}")
    return out


# The maker's passcode is never stored in the repository. Without it the files are the same, only unmarked.
CODE = os.environ.get("LUMA_PASSCODE", "")

for name, fn in LOOKS.items():
    rows = ["# LumaCam look. Copyright (c) 2026 sensengutierrez. All rights reserved.", f'TITLE "{name}"', f"LUT_3D_SIZE {N}", ""]
    m = N - 1
    flat = [v for b in range(N) for g in range(N) for r in range(N) for v in fn([r / m, g / m, b / m])]
    text = owned(flat, CODE)
    rows += [" ".join(text[i:i + 3]) for i in range(0, len(text), 3)]
    for d in ("app/src/main/assets/luts", "docs/luts"):
        (ROOT / d / (name.replace(" ", "_") + ".cube")).write_text("\n".join(rows) + "\n")
