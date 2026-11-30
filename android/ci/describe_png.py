"""Prints a coarse text rendering + colour stats of a screenshot so CI logs show what the screen looks like."""
import sys
from collections import Counter

from PIL import Image

im = Image.open(sys.argv[1]).convert("RGB")
w, h = im.size
print(f"size {w}x{h}")
# map area: skip status bar (top ~4%) and bottom nav (~10%)
area = im.crop((0, int(h * 0.05), w, int(h * 0.88))).resize((60, 40))
px = list(area.getdata())
black = sum(1 for p in px if max(p) < 12) / len(px)
print(f"pure-black fraction of map area: {black:.2f}")
print("most common colours:", Counter((p[0] // 16 * 16, p[1] // 16 * 16, p[2] // 16 * 16) for p in px).most_common(8))
ramp = " .:-=+*#%@"
for y in range(40):
    row = ""
    for x in range(60):
        r, g, b = px[y * 60 + x]
        if r > 150 and g < 110 and b < 110:
            row += "R"          # reddish (plates / quakes)
        elif r > 180 and g > 120 and b < 90:
            row += "Y"          # orange / yellow quakes
        else:
            row += ramp[min(9, (r + g + b) // 77)]
    print(row)
