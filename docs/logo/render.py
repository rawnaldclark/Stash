"""Draws the Stash record logo and puts it everywhere the app, the website and the README show it.

    pip install numpy pillow shapely        (and rsvg-convert: librsvg2-bin on Debian and Ubuntu, librsvg in Homebrew)
    python docs/logo/render.py

Written next to this file:
  stash-logo.svg            the logo
  stash-logo-small.svg      a simpler cut for 48 px and under: larger label, plain S
  stash-logo-spinning.svg   the logo turning. Only the S turns; the light and the shadow stay where they are.
                            A CSS animation and no script, so it works in an <img>. Still for reduced motion.

The S is drawn here, not taken from a font. Half of it is drawn; the other half is that half turned 180 degrees about the
spindle hole, so it turns in place and the record doesn't wobble. The shadow falls one way, so a picture of the whole logo
shouldn't be rotated: turn only the S, as stash-logo-spinning.svg and the website's mini player do.
"""

import base64
import io
import math
import random
import subprocess
from pathlib import Path

import numpy as np
from PIL import Image
from shapely import affinity
from shapely.geometry import Polygon
from shapely.ops import unary_union

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]

# --- Shapes: (0, 0) is the spindle hole, and y points down, as in SVG ---------

def round_corners(pts, closed=True):
    """(x, y, radius) corners -> straight lines and true arcs."""
    n, cs = len(pts), []
    for i, (x, y, r) in enumerate(pts):
        p = np.array([x, y], float)
        if not closed and i in (0, n - 1):
            cs.append((tuple(p), tuple(p), None))
            continue
        a = np.array(pts[i - 1][:2], float) - p
        b = np.array(pts[(i + 1) % n][:2], float) - p
        a /= np.linalg.norm(a)
        b /= np.linalg.norm(b)
        half = math.acos(np.clip(a @ b, -1, 1)) / 2
        t = r / math.tan(half)
        c = p + (a + b) / np.linalg.norm(a + b) * (r / math.sin(half))
        cs.append((tuple(p + a * t), tuple(p + b * t), (tuple(c), r, 1 if a[0] * b[1] - a[1] * b[0] < 0 else 0)))
    segs = []
    for i in range(n if closed else n - 1):
        q, w, nxt = cs[i], cs[(i + 1) % n], pts[(i + 1) % n]
        if q[2]:
            segs.append(('A', q[1], q[2][1], q[2][2], q[2][0], q[0]))
        run = np.subtract(w[0], q[1])
        assert run @ np.subtract(nxt[:2], pts[i][:2]) > -1e-6, f'corners {i} and {i + 1} run into each other'
        if np.linalg.norm(run) > 1e-6:
            segs.append(('L', w[0], None, None, None, q[1]))
    return segs  # (kind, end, radius, sweep flag, centre, start)


def path(segs, closed=True, nd=3):
    f = lambda v: f'{round(v, nd) + 0:g}'
    d = [f'M{f(segs[0][5][0])} {f(segs[0][5][1])}']
    for kind, end, r, sweep, c, start in segs:
        d.append(f'L{f(end[0])} {f(end[1])}' if kind == 'L' else f'A{f(r)} {f(r)} 0 0 {sweep} {f(end[0])} {f(end[1])}')
    return ''.join(d) + ('Z' if closed else '')


def points(segs, step=0.2):
    out = []
    for kind, end, r, sweep, c, start in segs:
        if kind == 'L':
            out.append(start)
            continue
        a0, a1 = (math.atan2(p[1] - c[1], p[0] - c[0]) for p in (start, end))
        turn = (a1 - a0) % math.tau if sweep else -((a0 - a1) % math.tau)
        n = max(8, int(abs(turn) * r / step))
        out += [(c[0] + r * math.cos(a0 + turn * k / n), c[1] + r * math.sin(a0 + turn * k / n)) for k in range(n)]
    return out


def half_turn(pts):
    return [(-x, -y, r) for x, y, r in pts]


class Letter:
    """The S. Only half its corners are drawn; the other half are the same corners turned 180 degrees about the hole.

    a, b      half the width, half the height        term   how far each bar stops short of the bowl beside it
    bar, bowl thickness of the bars and the bowls    spine  thickness of the middle stroke, measured upright
    slope     tilt of the middle stroke              ro, ri radii of the bowls: at the bar, at the middle stroke
    """
    def __init__(self, a, b, term, bar, bowl, slope, spine, ro, ri, tip):
        low = lambda x: slope * x + spine / 2        # the middle stroke's lower edge
        inner = a - bowl
        end = min((b - bar - low(inner)) / 2 - 0.01, 18)   # the notch's round end
        half = [(a - term, -b, tip), (-a, -b, ro), (-a, low(-a), ri), (inner, low(inner), end),
                (inner, b - bar, end), (term - a, b - bar, tip)]
        self.segs = round_corners(half + half_turn(half))
        self.poly = Polygon(points(self.segs))
        self.tip = (a - term - tip, bar - b - tip, tip)   # centre and radius of the upper bar's lower corner
        y, x = bar / 2 - b, bowl / 2 - a             # the thin line runs down the middle of the stroke
        half = [(a - term - bar * 0.42, y, 0), (x, y, ro - bar / 2 + 2), (x, slope * x, ri - bar / 2 + 4)]
        self.line = round_corners(half + half_turn(half)[::-1], closed=False)


def one_way(letter, dx, dy, soft, n=240):
    """The block shade: the letter pushed to the lower left. Inside the letter's two notches it carries on along the same
    diagonal until it meets the letter, so no thin sliver of label is left between them."""
    p = letter.poly
    raw = unary_union([affinity.translate(p, -dx * k / n, dy * k / n) for k in range(n + 1)])
    size = math.hypot(dx, dy)
    nx, ny = dy / size, dx / size                        # square to the diagonal, pointing to the lower right
    bar_x, bar_y, tip = letter.tip                       # the rounded corner where each notch opens
    reach = nx * bar_x + ny * bar_y + tip
    far = 400
    def half(sign):                                      # the side of the diagonal that the notch is on
        at = np.array([nx, ny]) * reach * sign
        along, into = np.array([-ny, nx]) * far, -np.array([nx, ny]) * far * sign
        return Polygon([at - along, at + along, at + along + into, at - along + into])
    x, y = bar_x + tip, bar_y + tip
    upper = Polygon([(-x, y), (x, y), (x, 0), (-x, 0)]).difference(p)
    upper = max(upper.geoms, key=lambda g: g.centroid.x) if hasattr(upper, 'geoms') else upper
    lower = affinity.rotate(upper, 180, origin=(0, 0))
    g = unary_union([raw, p, upper.intersection(half(1)).buffer(.01), lower.intersection(half(-1)).buffer(.01)])
    return g.buffer(soft, quad_segs=60).buffer(-soft, quad_segs=60)


def _circle(a, b, c):
    ax, ay, bx, by, cx, cy = *a, *b, *c
    d = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by))
    if abs(d) < 1e-9:
        return None
    A, B, C = ax * ax + ay * ay, bx * bx + by * by, cx * cx + cy * cy
    o = np.array([(A * (by - cy) + B * (cy - ay) + C * (ay - by)) / d, (A * (cx - bx) + B * (ax - cx) + C * (bx - ax)) / d])
    return o, np.linalg.norm(o - a)


def refit(poly, tol=0.0025):
    """A finely stepped outline -> lines and arcs, so the SVG stays small and easy to edit."""
    ring = np.array(poly.exterior.coords)[:-1]
    # start at the outline's sharpest corner
    v0, v1 = ring - np.roll(ring, 1, 0), np.roll(ring, -1, 0) - ring
    turn = np.abs(np.arctan2(v0[:, 0] * v1[:, 1] - v0[:, 1] * v1[:, 0], (v0 * v1).sum(1)))
    ring = np.roll(ring, -int(turn.argmax()), 0)
    n = len(ring)
    P = np.vstack([ring, ring[:1]])
    segs, i = [], 0

    def fits(i, j):
        a, b, pts = P[i], P[j], P[i:j + 1]
        mids = np.vstack([pts, (pts[1:] + pts[:-1]) / 2])
        u = (b - a) / np.linalg.norm(b - a)
        if np.abs((mids - a) @ [-u[1], u[0]]).max() < tol:
            return ('L', tuple(b), None, None, None, tuple(a))
        if j - i < 4:
            return None
        got = _circle(a, P[(i + j) // 2], b)
        if got is None or got[1] > 2000 or np.abs(np.linalg.norm(mids - got[0], axis=1) - got[1]).max() > tol:
            return None
        m = P[(i + j) // 2]
        cross = (m - a)[0] * (b - m)[1] - (m - a)[1] * (b - m)[0]
        return ('A', tuple(b), got[1], int(cross > 0), tuple(got[0]), tuple(a))

    while i < n:
        best, j, miss = None, i + 1, 0
        while j <= n and miss < 60:
            s = fits(i, j)
            if s:
                best, last, miss = s, j, 0
            else:
                miss += 1
            j += 1
        segs.append(best)
        i = last
    return segs


# --- The drawing -------------------------------------------------------------

# The website's colours (web/src/styles/tokens.css): --ink and --lilac.
INK, LILAC = '#160a26', '#b792f2'
R = 500                                   # the disc; everything below is on this scale

DEEP = '#8557d3'                          # the shadow: the lilac, darker

LETTER = dict(a=120, b=155, term=9, bar=81, bowl=88, slope=0.175, spine=79, ro=80, ri=73, tip=9)
MAIN = dict(label=240, hole=19.5, grooves=90, gaps=5, line=6.5, shadow=(35, 28), light=0.9, rim='#3d3846', s=LETTER)
SMALL = dict(label=290, hole=0, grooves=20, gaps=0, line=0, shadow=None, light=1.0, rim='#4a4455',
             s=dict(a=150, b=188, term=6, bar=84, bowl=100, slope=0.13, spine=92, ro=92, ri=84, tip=6))
TURN = 8                                  # seconds for one turn of the spinning version


def vinyl(p):
    r0, r1 = p['label'] + 36, R - 17      # innermost and outermost groove
    rnd, step = random.Random(7), (r1 - r0) / p['grooves']
    o = [f'<circle r="{R}" fill="{p["rim"]}"/>', f'<circle r="{R - 5}" fill="#1b1720"/>',
         f'<circle r="{R - 9}" fill="#050407"/>', f'<circle r="{R - 14}" fill="#121015"/>']
    for k in range(p['grooves']):
        v = 16 + rnd.choice([-2, -1, 0, 1, 2])
        o.append(f'<circle r="{r1 - (k + .5) * step:.2f}" stroke="#{v:02x}{v - 2:02x}{v + 3:02x}" stroke-width="{step + .6:.2f}"/>')
    o += [f'<circle r="{g:.2f}" stroke="#040305" stroke-width="2.6"/>' for g in gaps(p)]
    o.append(f'<circle r="{r0:.2f}" fill="#060508"/>')
    o += [f'<circle r="{p["label"] + q}" stroke="#17131c" stroke-width="1.6"/>' for q in (26, 17)]
    return ''.join(o)


def gaps(p):
    r0, r1 = p['label'] + 36, R - 17
    return [r0 + (r1 - r0) * k / (p['gaps'] + 1) for k in range(1, p['gaps'] + 1)]


def beam():
    """One gradient does the light: across a ring it reads as brightness by angle, the way real grooves shine.
    It is the same from the middle outwards both ways, so the two beams are half a turn apart and identical."""
    stops = []
    for i in range(-40, 41):
        deg = 90 * (abs(i) / 40) ** 1.5 * (1 if i >= 0 else -1)
        glow = lambda w: math.exp(-(deg / w) ** 2)
        stops.append(f'<stop offset="{(math.sin(math.radians(deg)) + 1) / 2:.4f}" stop-color="#f4eeff" '
                     f'stop-opacity="{.62 * glow(6.5) + .27 * glow(15) + .07 * glow(32):.3f}"/>')
    d = math.sqrt(.5) / 2
    return (f'<linearGradient id="beam" x1="{.5 - d:.4f}" y1="{.5 + d:.4f}" x2="{.5 + d:.4f}" y2="{.5 - d:.4f}">'
            + ''.join(stops) + '</linearGradient>')


def light(p):
    r0, r1 = p['label'] + 36, R - 17
    rnd, step, o = random.Random(11), (r1 - r0) / p['grooves'], []
    for k in range(p['grooves']):
        r = r1 - (k + .5) * step
        gain = p['light'] * (.8 + .2 * rnd.random()) * (.62 + .38 * math.sin(math.pi * (.12 + .8 * (r - r0) / (r1 - r0))))
        if any(abs(r - g) < step * .6 for g in gaps(p)):
            gain *= .45
        o.append(f'<circle r="{r:.2f}" stroke-width="{step:.2f}" stroke-opacity="{gain:.3f}"/>')
    o.append(f'<circle r="{R - 2.5}" stroke-width="5" stroke-opacity="0.7"/>')
    o += [f'<circle r="{p["label"] + q}" stroke-width="1.6" stroke-opacity="0.35"/>' for q in (26, 17)]
    return ''.join(o)


def letter(p, s, extra=''):
    """The S with its thin line."""
    o = f'<path fill="{INK}" d="{path(s.segs, nd=2)}"/>'
    if p['line']:
        o += f'<path stroke="{LILAC}" stroke-width="{p["line"]}" stroke-linecap="round" d="{path(s.line, False, 2)}"/>'
    return f'<g id="s"{extra}>{o}</g>'


def hole(p):
    return f'<circle id="hole" r="{p["hole"]}" fill="#050407"/>' if p['hole'] else ''


def label(p):
    s = Letter(**p['s'])
    o = f'<circle id="label" r="{p["label"]}" fill="{LILAC}"/>'
    if p['shadow']:
        o += f'<path id="shadow" fill="{DEEP}" d="{path(refit(one_way(s, *p["shadow"], soft=4)), nd=2)}"/>'
    return o + letter(p, s) + hole(p)


def turning_label(p, copies=18):
    """The shadow is a stack of copies of the S, each a little further to the lower left. Every copy turns in its own place,
    so the stack always leans the same way while the S on top turns about the hole."""
    s, (dx, dy) = Letter(**p['s']), p['shadow']
    o = f'<circle r="{p["label"]}" fill="{LILAC}"/><g fill="{DEEP}">'
    for k in range(copies, 0, -1):
        o += f'<g transform="translate({-dx * k / copies:.2f} {dy * k / copies:.2f})"><use href="#face" class="turn"/></g>'
    return o + '</g>' + letter(p, s, ' class="turn"') + hole(p)


def wrap(body, defs=''):
    return ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024" width="1024" height="1024">'
            + (f'<defs>{defs}</defs>' if defs else '')
            + f'<g fill="none" transform="translate(512 512) scale({512 / R:g})">{body}</g></svg>\n')


def layers(p, names, turning=False):
    s = Letter(**p['s'])
    parts = {'vinyl': lambda: f'<g id="vinyl">{vinyl(p)}</g>',
             'light': lambda: f'<g id="light" stroke="url(#beam)">{light(p)}</g>',
             'blank': lambda: f'<circle id="label" r="{p["label"]}" fill="{LILAC}"/>',
             'still': lambda: still_record(p),
             'label': lambda: turning_label(p) if turning else label(p),
             's': lambda: letter(p, s) + hole(p)}
    defs = beam() if 'light' in names else ''
    if turning:
        defs += (f'<path id="face" d="{path(s.segs, nd=2)}"/><style>@media (prefers-reduced-motion:no-preference)'
                 f'{{.turn{{animation:turn {TURN}s linear infinite}}}}@keyframes turn{{to{{transform:rotate(360deg)}}}}</style>')
    return wrap(''.join(parts[n]() for n in names), defs)


def render(source, size, over=2):
    """The SVG as a picture; drawn larger and brought down for even edges."""
    raw = subprocess.run(['rsvg-convert', '-w', str(size * over), '-h', str(size * over)], input=source.encode(), check=True, capture_output=True).stdout
    im = Image.open(io.BytesIO(raw)).convert('RGBA')
    if over == 1:
        return im
    # plain averaging keeps edges free of halos; the tiny sizes get a sharper filter
    return im.convert('RGBa').resize((size, size), Image.LANCZOS if size <= 64 else Image.BOX).convert('RGBA')


def still_record(p, size=1024):
    """The record and its light as one picture, so a browser only redraws the S as it turns."""
    buf = io.BytesIO()
    render(layers(p, ('vinyl', 'light')), size).save(buf, 'WEBP', quality=88, method=6)
    data = base64.b64encode(buf.getvalue()).decode()
    return f'<image x="{-R}" y="{-R}" width="{2 * R}" height="{2 * R}" href="data:image/webp;base64,{data}"/>'


# --- Where it goes -----------------------------------------------------------

LAUNCHER_BACKGROUND = (17, 17, 17, 255)   # app/src/main/res/drawable/ic_launcher_background.xml


def logo(size):
    """The logo at this size: the simpler cut when it's small."""
    return render(layers(SMALL if size <= 48 else MAIN, ('vinyl', 'light', 'label')), size, 2 if size > 64 else 16)


def on_canvas(size, record, background=(0, 0, 0, 0)):
    """The logo, `record` pixels wide, in the middle of a square canvas. Both are even, so it's exactly centred."""
    canvas = Image.new('RGBA', (size, size), background)
    canvas.alpha_composite(logo(record), ((size - record) // 2,) * 2)
    return canvas


def save(image, path, **options):
    image.save(REPO / path, optimize=True, **options)
    print(path)


if __name__ == '__main__':
    for name, source in (('stash-logo', layers(MAIN, ('vinyl', 'light', 'label'))),
                         ('stash-logo-small', layers(SMALL, ('vinyl', 'light', 'label'))),
                         ('stash-logo-spinning', layers(MAIN, ('still', 'label'), turning=True))):
        (HERE / f'{name}.svg').write_text(source)
        print(f'docs/logo/{name}.svg')

    # The app. The adaptive icon (Android 8 and up, so every phone Stash runs on) puts the foreground on
    # ic_launcher_background.xml; its canvas is 108 dp at 4x, and launchers show the middle 72 dp.
    res = 'app/src/main/res'
    save(on_canvas(432, 282), f'{res}/drawable/ic_launcher_foreground.png')
    for density, size, record in (('mdpi', 48, 42), ('hdpi', 72, 64), ('xhdpi', 96, 86), ('xxhdpi', 144, 128), ('xxxhdpi', 192, 172)):
        save(on_canvas(size, record, LAUNCHER_BACKGROUND), f'{res}/mipmap-{density}/ic_launcher.png')
        save(logo(size), f'{res}/mipmap-{density}/ic_launcher_round.png')

    # The website. The mini player turns the S on its own, over the record without it.
    save(logo(512), 'web/src/assets/brand/vinyl.png')
    save(render(layers(SMALL, ('vinyl', 'light', 'blank')), 184), 'web/src/assets/brand/vinyl-small-record.png')
    save(render(layers(SMALL, ('s',)), 184), 'web/src/assets/brand/vinyl-small-s.png')
    save(logo(192), 'web/public/icon-192.png')
    # iOS fills transparency with black, so the touch icon gets the launcher's background.
    save(on_canvas(180, 144, LAUNCHER_BACKGROUND).convert('RGB'), 'web/public/apple-touch-icon.png')
    small = [logo(size) for size in (16, 32, 48)]
    small[-1].save(REPO / 'web/public/favicon.ico', sizes=[im.size for im in small], append_images=small[:-1])
    print('web/public/favicon.ico')

    save(logo(256), 'docs/readme/logo.png')
