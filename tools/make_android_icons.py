"""
Makes the Android app icon layers from ONE file: assets/logo.png

  - Replace assets/logo.png with your logo (square PNG, 1024x1024 or larger).
  - The build runs this script for you, so you only need to replace the file and commit.

It writes app/src/main/res/drawable-nodpi/ic_elior_foreground.png (the artwork, cut out and
scaled to sit inside Android's adaptive-icon safe zone) and ic_elior_mono.png (the one-colour
version used by Android 13+ themed icons).

If your logo is a finished app icon on a dark background (like the ELIOR icon), the background
colour is removed automatically. If your logo already has a transparent background, it is used as is.
The colour behind the icon is set by "elior_icon_bg" in app/src/main/res/values/elior_theme.xml.
"""
import os

import numpy as np
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "assets", "logo.png")
OUT = os.path.join(ROOT, "app", "src", "main", "res", "drawable-nodpi")
N = 1024


def main():
    os.makedirs(OUT, exist_ok=True)
    logo = Image.open(SRC).convert("RGBA")
    side = max(logo.size)
    square = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    square.paste(logo, ((side - logo.width) // 2, (side - logo.height) // 2), logo)
    a = np.asarray(square.resize((N, N), Image.LANCZOS)).astype(np.int16)

    yy, xx = np.mgrid[0:N, 0:N]
    dist = np.hypot(xx - N / 2, yy - N / 2)
    inside = dist <= 0.452 * N

    transparent_share = float((a[:, :, 3][inside] < 10).mean())
    if transparent_share > 0.2:                       # artwork already has a transparent background
        alpha = a[:, :, 3] / 255.0
        print("logo has a transparent background, using it as is")
    else:                                             # finished icon on a flat dark background: remove the background colour
        ring = (dist > 0.3 * N) & (dist < 0.44 * N)
        bg = np.median(a[:, :, :3][ring], axis=0)
        diff = np.abs(a[:, :, :3] - bg).max(axis=2)
        alpha = np.clip((diff - 8) / 20.0, 0, 1)
        print("removed background colour", tuple(int(v) for v in bg))
    alpha[~inside] = 0
    art_r = float(dist[alpha > 0.5].max())

    rgb = a[:, :, :3].astype(np.uint8)
    keyed = Image.fromarray(np.dstack([rgb, (alpha * 255).astype(np.uint8)]), "RGBA")
    scale = (31 / 108 * 432) / art_r                  # keep the artwork inside the adaptive-icon safe circle
    crop = keyed.resize((round(N * scale), round(N * scale)), Image.LANCZOS)
    fg = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
    fg.paste(crop, ((432 - crop.width) // 2, (432 - crop.height) // 2), crop)
    fg.save(os.path.join(OUT, "ic_elior_foreground.png"))

    mono_a = np.clip(np.asarray(fg.getchannel("A")).astype(np.float32) * 1.8, 0, 255).astype(np.uint8)
    Image.fromarray(np.dstack([np.full((432, 432, 3), 255, np.uint8), mono_a]), "RGBA").save(
        os.path.join(OUT, "ic_elior_mono.png"))
    print("icon layers written to", OUT)


if __name__ == "__main__":
    main()
