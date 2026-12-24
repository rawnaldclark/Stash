"""Regenerate the site's fonts from the Android app's own files.

The website copies the app's type instead of re-creating it, so the fonts come
straight from the app module:

  core/ui/src/main/res/font/*.ttf  ->  web/src/assets/fonts/*.woff2

Run it from anywhere after the app's fonts change, then commit the output:

  pip install fonttools brotli
  python web/scripts/make-assets.py

The record logo (favicon.ico, icon-192.png, apple-touch-icon.png and
web/src/assets/brand/) comes from docs/logo/render.py, with the app's icon.

Screenshots aren't handled here: copy the .webp files into
web/src/assets/screenshots/ by hand (see web/README.md).
"""

from pathlib import Path

from fontTools import subset

REPO = Path(__file__).resolve().parents[2]
WEB = REPO / "web"

# --- Fonts -------------------------------------------------------------------

FONT_SRC = REPO / "core/ui/src/main/res/font"
FONT_DST = WEB / "src/assets/fonts"

# Google Fonts' "latin" range, plus arrows (U+2190-2199) for the "->" in links.
LATIN = (
    "U+0000-00FF,U+0131,U+0152-0153,U+02BB-02BC,U+02C6,U+02DA,U+02DC,U+0304,U+0308,U+0329,"
    "U+2000-206F,U+20AC,U+2122,U+2190-2199,U+2212,U+2215,U+FEFF,U+FFFD"
)

FONTS = {
    "inter_regular.ttf": "inter-400.woff2",
    "inter_medium.ttf": "inter-500.woff2",
    "inter_semibold.ttf": "inter-600.woff2",
    # The app's "space_grotesk_semibold.ttf" is really the Medium (500) cut,
    # so the site names it, and uses it, as 500.
    "space_grotesk_semibold.ttf": "space-grotesk-500.woff2",
    "space_grotesk_bold.ttf": "space-grotesk-700.woff2",
}


def make_fonts() -> None:
    FONT_DST.mkdir(parents=True, exist_ok=True)
    for src, dst in FONTS.items():
        out = FONT_DST / dst
        subset.main([
            str(FONT_SRC / src),
            f"--unicodes={LATIN}",
            "--layout-features+=tnum,case",  # defaults, plus tabular figures and case-aware punctuation
            "--name-IDs=*",                  # keeps the copyright and OFL licence inside each file
            "--flavor=woff2",
            f"--output-file={out}",
        ])
        print(f"{out.relative_to(REPO)}: {out.stat().st_size:,} bytes")


if __name__ == "__main__":
    make_fonts()
