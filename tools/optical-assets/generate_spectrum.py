"""Bake the nine optical bands for compositor-only settings transitions (Pillow)."""
from math import erf, sqrt
from pathlib import Path
from PIL import Image

PALETTE = (
    ("7339a8", "9e429a", "d463a8", "e23244"),
    ("e23244", "eb4752", "ff7378", "ee5c36"),
    ("ee5c36", "f27c2c", "ffa354", "ea9824"),
    ("ea9824", "e6b82e", "ffdc70", "9cb842"),
    ("9cb842", "4eb862", "82e394", "2ab084"),
    ("2ab084", "14a8a0", "5ce6dc", "1994b8"),
    ("1994b8", "2478cc", "68b8ff", "5c5ec4"),
    ("5c5ec4", "8549b8", "bc84f5", "b83d82"),
    ("b83d82", "e23244", "ff6c74", "ee5c36"),
)
SHINE = ((0, 0), (.04, .34), (.11, .10), (.5, .04), (.89, .14), (.955, .48), (1, 0))
FEATHER = ((0, 0), (.032, .38), (.062, 1), (.938, 1), (.968, .38), (1, 0))


def interpolate(stops, position):
    for (start, a), (end, b) in zip(stops, stops[1:]):
        if position <= end:
            return a + (b - a) * (position - start) / (end - start)
    return stops[-1][1]


def bake():
    width, height = 256, 80
    atlas = Image.new("RGBA", (width, height * len(PALETTE)))
    for band, palette in enumerate(PALETTE):
        top, mid, core, bottom = (bytes.fromhex(color) for color in palette)
        stops = tuple(zip((0, .26, .5, .74, 1), (top, mid, core, mid, bottom)))
        for y in range(height):
            # Each sprite extends a quarter-row above and below its grid cell.
            pos = (y + .5) / height * 1.5 - .25
            alpha = (1 + erf((pos + .1) / (.075 * sqrt(2)))) / 2
            alpha *= (1 + erf((1.1 - pos) / (.075 * sqrt(2)))) / 2
            rgb = [interpolate([(t, c[i]) for t, c in stops], max(0, min(1, pos))) for i in range(3)]
            for x in range(width):
                u = (x + .5) / width
                shine = interpolate(SHINE, u)
                color = [c + (255 - c) * shine for c in rgb]
                luminance = sum(c * weight for c, weight in zip(color, (.2126, .7152, .0722)))
                saturated = [round(max(0, min(255, luminance + (c - luminance) * 1.18))) for c in color]
                atlas.putpixel((x, band * height + y), (*saturated, round(255 * alpha * interpolate(FEATHER, u))))
    return atlas


if __name__ == "__main__":
    assets = Path(__file__).resolve().parents[2] / "app/src/main/assets/optical"
    bake().save(assets / "spectrum-bands.png", optimize=True)
