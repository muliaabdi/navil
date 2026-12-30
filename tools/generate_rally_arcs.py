#!/usr/bin/env python3
"""Generate 6-step progressive Rally Cockpit bezel arcs for Mi Band 9 (192x490).

Produces:
  band-app/src/common/rally_arc_{0..5}.png         (Portrait: top U-arc, left -> right)
  band-app/src/common/rally_arc_land_{0..5}.png    (Landscape Left 90° CCW: bottom rail x=7, y=438 -> y=52)
  band-app/src/common/rally_arc_land_r_{0..5}.png  (Landscape Right 90° CW: bottom rail x=185, y=52 -> y=438)
"""
from math import pi, cos, sin, hypot
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter

OUT_DIR = Path(__file__).resolve().parent.parent / "band-app" / "src" / "common"
W, H = 192, 490
SS = 2  # supersampling for smooth anti-aliasing
STEPS = 6  # 0..5 -> 0%, 20%, 40%, 60%, 80%, 100%

TRACK_COLOR = (30, 41, 59, 170)  # #1e293b subtle dim track
BLUE_START = (22, 104, 243)      # #1668f3
CYAN_END = (56, 189, 248)        # #38bdf8


def lerp_color(t: float, alpha: int = 255) -> tuple[int, int, int, int]:
    t = max(0.0, min(1.0, t))
    r = int(BLUE_START[0] + (CYAN_END[0] - BLUE_START[0]) * t)
    g = int(BLUE_START[1] + (CYAN_END[1] - BLUE_START[1]) * t)
    b = int(BLUE_START[2] + (CYAN_END[2] - BLUE_START[2]) * t)
    return (r, g, b, alpha)


def sample_portrait_arc() -> list[tuple[float, float]]:
    """Bottom-left straight -> top semicircle bezel -> bottom-right straight."""
    pts: list[tuple[float, float]] = []
    inset = 6.0
    cx = W / 2.0
    r = cx - inset  # 90px
    top_y_end = 312.0
    arc_cy = inset + r  # 96px

    # Left vertical rising from y=312 -> y=96
    for i in range(60):
        y = top_y_end - (top_y_end - arc_cy) * (i / 60.0)
        pts.append((inset, y))
    # Top semicircle from pi (left) -> 0 (right)
    for i in range(100):
        a = pi - pi * (i / 100.0)
        pts.append((cx + r * cos(a), arc_cy - r * sin(a)))
    # Right vertical falling from y=96 -> y=312
    for i in range(61):
        y = arc_cy + (top_y_end - arc_cy) * (i / 60.0)
        pts.append((W - inset, y))
    return pts


def sample_landscape_arc() -> list[tuple[float, float]]:
    """Left edge rail (bottom when worn 90° CCW) from y=438 -> y=52."""
    pts: list[tuple[float, float]] = []
    x = 7.0
    y_start, y_end = 438.0, 52.0
    n = 160
    for i in range(n + 1):
        t = i / n
        y = y_start + (y_end - y_start) * t
        # Gentle capsule curve inward near both ends
        end_dist = min(t, 1.0 - t)
        curve = 0.0
        if end_dist < 0.12:
            u = (0.12 - end_dist) / 0.12
            curve = 8.0 * (u * u)
        pts.append((x + curve, y))
    return pts


def sample_landscape_right_arc() -> list[tuple[float, float]]:
    """Right edge rail (bottom when worn 90° CW on right wrist) from y=52 -> y=438 (180° opposite left wrist)."""
    return [(W - x, H - y) for (x, y) in sample_landscape_arc()]


def cumulative_lengths(pts: list[tuple[float, float]]) -> list[float]:
    lens = [0.0]
    for i in range(1, len(pts)):
        lens.append(lens[-1] + hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]))
    return lens


def render_step(pts: list[tuple[float, float]], frac: float, stroke_w: float, out_path: Path) -> None:
    cw, ch = W * SS, H * SS
    spts = [(x * SS, y * SS) for (x, y) in pts]
    lens = cumulative_lengths(spts)
    total_len = lens[-1]

    # Base dim track
    base = Image.new("RGBA", (cw, ch), (0, 0, 0, 0))
    bd = ImageDraw.Draw(base)
    bd.line(spts, fill=TRACK_COLOR, width=int(stroke_w * SS), joint="curve")
    # Rounded end caps on track
    tr = stroke_w * SS * 0.5
    for ex, ey in (spts[0], spts[-1]):
        bd.ellipse([ex - tr, ey - tr, ex + tr, ey + tr], fill=TRACK_COLOR)

    if frac > 0.0:
        active_len = total_len * frac
        glow = Image.new("RGBA", (cw, ch), (0, 0, 0, 0))
        core = Image.new("RGBA", (cw, ch), (0, 0, 0, 0))
        gd = ImageDraw.Draw(glow)
        cd = ImageDraw.Draw(core)
        gw = int(stroke_w * 2.2 * SS)
        sw = int(stroke_w * SS)
        cr = sw * 0.5

        for i in range(len(spts) - 1):
            if lens[i] >= active_len:
                break
            p0 = spts[i]
            p1 = spts[i + 1]
            if lens[i + 1] > active_len:
                span = lens[i + 1] - lens[i]
                u = (active_len - lens[i]) / span if span > 0 else 0.0
                p1 = (p0[0] + (p1[0] - p0[0]) * u, p0[1] + (p1[1] - p0[1]) * u)
            t = lens[i] / total_len
            gd.line([p0, p1], fill=lerp_color(t, 125), width=gw)
            cd.line([p0, p1], fill=lerp_color(t, 255), width=sw)
            if i == 0:
                cd.ellipse([p0[0] - cr, p0[1] - cr, p0[0] + cr, p0[1] + cr], fill=lerp_color(0.0, 255))
            if lens[i + 1] >= active_len:
                tip_c = lerp_color(min(1.0, active_len / total_len), 255)
                cd.ellipse([p1[0] - cr, p1[1] - cr, p1[0] + cr, p1[1] + cr], fill=tip_c)
                # Subtle bright head dot for crisp leading edge
                hr = sw * 0.35
                cd.ellipse([p1[0] - hr, p1[1] - hr, p1[0] + hr, p1[1] + hr], fill=(224, 242, 254, 255))

        glow = glow.filter(ImageFilter.GaussianBlur(radius=4.5 * SS))
        base = Image.alpha_composite(base, glow)
        base = Image.alpha_composite(base, core)

    final = base.resize((W, H), Image.Resampling.LANCZOS)
    final.save(out_path, optimize=True)


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    p_pts = sample_portrait_arc()
    l_pts = sample_landscape_arc()
    lr_pts = sample_landscape_right_arc()
    for step in range(STEPS):
        frac = step / (STEPS - 1)
        p_out = OUT_DIR / f"rally_arc_{step}.png"
        l_out = OUT_DIR / f"rally_arc_land_{step}.png"
        lr_out = OUT_DIR / f"rally_arc_land_r_{step}.png"
        render_step(p_pts, frac, 4.5, p_out)
        render_step(l_pts, frac, 5.0, l_out)
        render_step(lr_pts, frac, 5.0, lr_out)
        print(
            f"step {step} ({int(round(frac * 100)):3d}%): "
            f"{p_out.name} ({p_out.stat().st_size}B), "
            f"{l_out.name} ({l_out.stat().st_size}B), "
            f"{lr_out.name} ({lr_out.stat().st_size}B)"
        )


if __name__ == "__main__":
    main()
