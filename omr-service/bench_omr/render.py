from __future__ import annotations

import os
import subprocess
import shutil
import sys
from pathlib import Path

from PIL import Image


def _load_cairosvg():
    """Import cairosvg, pointing the loader at Homebrew's cairo if needed.

    Homebrew's cairo is not on the default search path, so ctypes cannot find
    ``libcairo.2.dylib`` on its own. Setting DYLD_FALLBACK_LIBRARY_PATH here
    before the dlopen is enough, which keeps callers from having to export it.
    """
    try:
        import cairosvg
        return cairosvg
    except Exception:
        pass
    extra = [p for p in ("/opt/homebrew/lib", "/usr/local/lib") if Path(p).exists()]
    if not extra:
        return None
    prev = os.environ.get("DYLD_FALLBACK_LIBRARY_PATH", "")
    os.environ["DYLD_FALLBACK_LIBRARY_PATH"] = ":".join(extra + ([prev] if prev else []))
    try:
        import cairosvg
        return cairosvg
    except Exception:
        return None


def rasterize_svg(svg: Path, out: Path, max_size: int = 2200) -> bool:
    """Rasterise an SVG at a controlled width.

    cairosvg is preferred because it honours ``output_width`` exactly and is
    deterministic. qlmanage is only a fallback: it caches by content and its
    ``-s`` size is not reliable (asking for 3300 produced a *smaller* raster than
    asking for 2200), so any resolution measured through it is untrustworthy.
    """
    cairosvg = _load_cairosvg()
    if cairosvg is not None:
        try:
            cairosvg.svg2png(url=str(svg), write_to=str(out), output_width=max_size)
            return True
        except Exception as exc:
            print(f"[raster] cairosvg failed: {exc}", file=sys.stderr)
    if shutil.which("qlmanage"):
        tmp = svg.parent / "gl_thumb"
        tmp.mkdir(parents=True, exist_ok=True)
        proc = subprocess.run(
            ["qlmanage", "-t", "-s", str(max_size), "-o", str(tmp), str(svg)],
            capture_output=True,
            text=True,
        )
        thumb = tmp / (svg.name + ".png")
        if proc.returncode == 0 and thumb.exists():
            out.write_bytes(thumb.read_bytes())
            return True
        print(f"[raster] qlmanage failed: {proc.stderr[-200:]}", file=sys.stderr)
    return False


def render_png(musicxml: Path, out_png: Path, workdir: Path, pad: int = 120,
               scale: int = 100, max_size: int = 2200) -> bool:
    """Rasterise a MusicXML fixture to PNG.

    ``max_size`` is the knob that actually controls resolution. ``scale`` is
    *not*: verovio's scale option does not change the layout, every scale renders
    the same 21000x29700pt A4 page (only sub-byte spacing differences), and
    rasterisation then normalises to ``max_size`` regardless. Two fixtures
    rendered at scale 60 and 120 came out byte-identical, which makes it look
    like a working knob when it does nothing.

    qlmanage is macOS's thumbnail generator: it caches by content, so reusing a
    filename can hand back a stale raster. The SVG is therefore written under a
    unique name per render to keep repeated calls honest.
    """
    if out_png.exists():
        return True
    import verovio

    workdir.mkdir(parents=True, exist_ok=True)
    svg = workdir / f"{musicxml.stem}_s{scale}_{max_size}_{os.getpid()}.svg"
    tk = verovio.toolkit()
    tk.setOptions({"breaks": "auto", "scale": scale})
    if not tk.loadFile(str(musicxml)):
        print(f"[render] verovio failed to load {musicxml}", file=sys.stderr)
        return False
    tk.renderToSVGFile(str(svg))
    tmp_png = workdir / (svg.name + ".png")
    if not rasterize_svg(svg, tmp_png, max_size=max_size):
        return False
    im = Image.open(tmp_png).convert("L")
    bbox = im.point(lambda v: 255 - v).getbbox()
    if bbox is None:
        print(f"[render] no content in {musicxml}", file=sys.stderr)
        return False
    crop = im.crop(bbox)
    if crop.height < 500:
        crop = crop.resize((crop.width * 2, crop.height * 2), Image.LANCZOS)
    padded = Image.new("L", (crop.width + 2 * pad, crop.height + 2 * pad), 255)
    padded.paste(crop, (pad, pad))
    padded.save(out_png)
    print(f"[render] {musicxml.name} -> {out_png.name} "
          f"({padded.width}x{padded.height}, max_size={max_size})")
    return True