"""Generate crisp studio-grade brand launcher icons (all mipmap PNG densities + 512px store icon)."""
from pathlib import Path
import math
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
DOCS = ROOT / "docs"

def draw_gradient_bg(size: int) -> Image.Image:
    img = Image.new("RGBA", (size, size), (14, 58, 51, 255))
    px = img.load()
    cx, cy = size * 0.28, size * 0.22
    max_d = math.hypot(size * 0.9, size * 0.9)
    for y in range(size):
        for x in range(size):
            d = min(1.0, math.hypot(x - cx, y - cy) / max_d)
            t = y / max(1, size - 1)
            r = int(28 * (1 - d) + 12 * d + 4 * (1 - t))
            g = int(118 * (1 - d) + 52 * d + 12 * (1 - t))
            b = int(99 * (1 - d) + 46 * d + 8 * (1 - t))
            px[x, y] = (max(0, min(255, r)), max(0, min(255, g)), max(0, min(255, b)), 255)
    # Subtle inner radial ring highlight
    overlay = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    od = ImageDraw.Draw(overlay)
    pad = int(size * 0.14)
    od.ellipse([pad, pad, size - pad, size - pad], outline=(180, 240, 220, 24), width=max(1, size // 64))
    return Image.alpha_composite(img, overlay)

def draw_emblem(size: int, round_mask: bool = False) -> Image.Image:
    scale = 4
    s = size * scale
    canvas = draw_gradient_bg(s)
    draw = ImageDraw.Draw(canvas)

    # Soft dark inner card frame
    # Viewfinder brackets (white with rounded caps)
    bw = int(s * 0.052)
    bl = int(s * 0.155)
    m = int(s * 0.215)
    br = int(s * 0.036)
    white = (246, 252, 249, 255)
    gold = (244, 198, 92, 255)
    mint = (126, 232, 198, 255)

    def corner(x0, y0, sx, sy):
        # Horizontal leg
        hx0 = min(x0, x0 + sx * bl)
        hx1 = max(x0, x0 + sx * bl)
        hy0 = min(y0, y0 + sy * bw)
        hy1 = max(y0, y0 + sy * bw)
        draw.rounded_rectangle([hx0, hy0, hx1, hy1], radius=br, fill=white)
        # Vertical leg
        vx0 = min(x0, x0 + sx * bw)
        vx1 = max(x0, x0 + sx * bw)
        vy0 = min(y0, y0 + sy * bl)
        vy1 = max(y0, y0 + sy * bl)
        draw.rounded_rectangle([vx0, vy0, vx1, vy1], radius=br, fill=white)

    corner(m, m, 1, 1)
    corner(s - m, m, -1, 1)
    corner(m, s - m, 1, -1)
    corner(s - m, s - m, -1, -1)

    # Barcode bars inside viewfinder (electric meter asset code look)
    bars = [
        (0.325, 0.044, white),
        (0.398, 0.064, white),
        (0.490, 0.034, mint),
        (0.550, 0.068, white),
        (0.646, 0.040, white),
    ]
    by0 = int(s * 0.345)
    by1 = int(s * 0.655)
    bar_r = int(s * 0.015)
    for bx_ratio, bw_ratio, color in bars:
        x0 = int(s * bx_ratio)
        x1 = int(s * (bx_ratio + bw_ratio))
        draw.rounded_rectangle([x0, by0, x1, by1], radius=bar_r, fill=color)

    # Gold lightning scan beam / accent dot across middle
    beam_y0 = int(s * 0.486)
    beam_y1 = int(s * 0.514)
    draw.rounded_rectangle([int(s * 0.275), beam_y0, int(s * 0.725), beam_y1], radius=int(s * 0.014), fill=gold)

    # Crisp small lightning bolt badge in top-right quadrant (clear of corner bracket)
    lx, ly = s * 0.79, s * 0.21
    bolt_r = s * 0.082
    draw.ellipse([lx - bolt_r, ly - bolt_r, lx + bolt_r, ly + bolt_r], fill=(244, 198, 92, 255), outline=(14, 58, 51, 255), width=max(2, int(s * 0.016)))
    bolt = [
        (lx + bolt_r * 0.14, ly - bolt_r * 0.56),
        (lx - bolt_r * 0.38, ly + bolt_r * 0.06),
        (lx - bolt_r * 0.02, ly + bolt_r * 0.06),
        (lx - bolt_r * 0.18, ly + bolt_r * 0.56),
        (lx + bolt_r * 0.38, ly - bolt_r * 0.08),
        (lx + bolt_r * 0.02, ly - bolt_r * 0.08),
    ]
    draw.polygon(bolt, fill=(14, 58, 51, 255))

    # Downsample with Lanczos for crisp anti-aliasing
    small = canvas.resize((size, size), Image.Resampling.LANCZOS)

    # Apply rounded-square mask or full circle mask
    mask = Image.new("L", (size * scale, size * scale), 0)
    md = ImageDraw.Draw(mask)
    if round_mask:
        md.ellipse([0, 0, s - 1, s - 1], fill=255)
    else:
        md.rounded_rectangle([0, 0, s - 1, s - 1], radius=int(s * 0.22), fill=255)
    mask_small = mask.resize((size, size), Image.Resampling.LANCZOS)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(small, (0, 0), mask_small)
    return out

def main():
    densities = {
        "mipmap-mdpi": 48,
        "mipmap-hdpi": 72,
        "mipmap-xhdpi": 96,
        "mipmap-xxhdpi": 144,
        "mipmap-xxxhdpi": 192,
    }
    for folder, px in densities.items():
        d = RES / folder
        d.mkdir(parents=True, exist_ok=True)
        draw_emblem(px, round_mask=False).save(d / "ic_launcher.png", "PNG", optimize=True)
        draw_emblem(px, round_mask=True).save(d / "ic_launcher_round.png", "PNG", optimize=True)
    DOCS.mkdir(parents=True, exist_ok=True)
    draw_emblem(512, round_mask=False).save(DOCS / "icon-512.png", "PNG", optimize=True)
    print("ICONS_GENERATED_OK", list(densities.keys()), "docs/icon-512.png")

if __name__ == "__main__":
    main()
