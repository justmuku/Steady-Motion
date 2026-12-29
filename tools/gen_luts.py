#!/usr/bin/env python3
"""Generate .cube LUT files for the Steady Motion camera app.

Each look is a 3D LUT of size N (default 33). The .cube format lists
N^3 lines ordered with RED varying fastest, then GREEN, then BLUE.

We keep the math dependency-free (pure Python) so it runs anywhere.
"""
import os
import math

N = 33  # LUT_3D_SIZE
OUT_DIR = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "luts")
os.makedirs(OUT_DIR, exist_ok=True)


def clamp(x, lo=0.0, hi=1.0):
    return max(lo, min(hi, x))


def lerp(a, b, t):
    return a + (b - a) * t


def saturate(rgb, s):
    r, g, b = rgb
    l = 0.2126 * r + 0.7152 * g + 0.0722 * b
    return [clamp(lerp(l, c, s)) for c in (r, g, b)]


def contrast(rgb, c):
    return [clamp((c - 0.5) * x + 0.5) for x in rgb]


def lift_gain(rgb, lift, gain):
    return [clamp(lift + x * gain) for x in rgb]


def white_balance(rgb, temp):
    # temp > 0 -> warmer (more red, less blue)
    r, g, b = rgb
    return [clamp(r + temp * 0.10), clamp(g), clamp(b - temp * 0.10)]


def tint_green(rgb, t):
    # t > 0 -> greener / less magenta
    r, g, b = rgb
    return [clamp(r - t * 0.06), clamp(g + t * 0.06), clamp(b - t * 0.06)]


def luminance(rgb):
    r, g, b = rgb
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def teal_orange(rgb, amount):
    r, g, b = rgb
    l = luminance(rgb)
    d = l - 0.5
    # highlights -> warm/orange, shadows -> cool/teal
    r = clamp(r + amount * 0.16 * d)
    g = clamp(g + amount * 0.04 * (-d))
    b = clamp(b + amount * 0.10 * (-d))
    return [r, g, b]


def sepia(rgb):
    r, g, b = rgb
    nr = 0.393 * r + 0.769 * g + 0.189 * b
    ng = 0.349 * r + 0.686 * g + 0.168 * b
    nb = 0.272 * r + 0.534 * g + 0.131 * b
    return [clamp(nr), clamp(ng), clamp(nb)]


def gamma(rgb, g):
    return [clamp(math.pow(c, 1.0 / g)) for c in rgb]


def identity(rgb):
    return [clamp(c) for c in rgb]


# Each look: (title, transform-function)
LOOKS = {
    "vivid": ("Vivid", lambda c: saturate(contrast(c, 1.12), 1.25)),
    "warm": ("Golden Hour", lambda c: lift_gain(white_balance(contrast(c, 1.06), 0.55), 0.02, 1.02)),
    "cool": ("Arctic", lambda c: lift_gain(white_balance(saturate(c, 0.85), -0.55), 0.03, 1.0)),
    "mono": ("Mono", lambda c: [clamp(luminance(c))] * 3),
    "noir": ("Noir", lambda c: [clamp((luminance(c) - 0.5) * 1.6 + 0.08)] * 3),
    "vintage": ("Vintage", lambda c: sepia(lift_gain(saturate(c, 0.8), 0.06, 0.95))),
    "cinematic": ("Cinematic", lambda c: teal_orange(lift_gain(contrast(c, 1.08), 0.04, 1.02), 1.0)),
    "fade": ("Faded Film", lambda c: lift_gain(saturate(c, 0.9), 0.08, 0.92)),
    "beauty": ("Beauty", lambda c: lift_gain(white_balance(contrast(c, 0.94), 0.18), 0.05, 1.0)),
    "cyberpunk": ("Cyberpunk", lambda c: saturate(teal_orange(contrast(c, 1.15), -0.6), 1.2)),
    "sunset": ("Sunset", lambda c: lift_gain(white_balance(contrast(c, 1.05), 0.7), 0.02, 1.03)),
    "cream": ("Cream", lambda c: lift_gain(saturate(white_balance(c, 0.25), 0.95), 0.07, 0.96)),
}


def build_cube(name, title, fn):
    lines = []
    lines.append("TITLE \"%s\"" % title)
    lines.append("LUT_3D_SIZE %d" % N)
    lines.append("DOMAIN_MIN 0.0 0.0 0.0")
    lines.append("DOMAIN_MAX 1.0 1.0 1.0")
    # order: blue outer, green middle, red inner (fastest)
    for b in range(N):
        for g in range(N):
            for r in range(N):
                rr = r / (N - 1)
                gg = g / (N - 1)
                bb = b / (N - 1)
                out = fn([rr, gg, bb])
                lines.append("%.6f %.6f %.6f" % (out[0], out[1], out[2]))
    path = os.path.join(OUT_DIR, "%s.cube" % name)
    with open(path, "w") as f:
        f.write("\n".join(lines) + "\n")
    return path


def main():
    for name, (title, fn) in LOOKS.items():
        p = build_cube(name, title, fn)
        print("wrote", os.path.relpath(p))
    print("total looks:", len(LOOKS))


if __name__ == "__main__":
    main()
