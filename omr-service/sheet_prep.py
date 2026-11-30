"""Sheet-music photo preparation for Audiveris.

Turns an arbitrary photo (or scan) of sheet music into a set of per-system
binary images that Audiveris can read.

Why this exists
---------------
A camera photo of a page rarely reaches Audiveris in a usable state:

* The page is a quad in frame, not an axis-aligned rectangle, so staff lines
  are slanted and unevenly spaced. Audiveris needs evenly spaced lines.
* Illumination falls off across the page, so a single global threshold either
  loses the faint half of the page or floods the near half with shadow.
* Phone photos carry far more sensor noise than a scan. Downscaling to a
  moderate working size is the cheapest effective denoiser available, and it
  measurably beats morphological despeckling (which also deletes real
  noteheads).
* Staff lines are usually the *faintest* ink on the page -- on real phone
  photos they can be only ~30/255 deep while the music itself is near black.
  A single threshold cannot keep the music and the lines at once, so we
  threshold for music and then redraw the staff lines from the geometry we
  detected.

The output is one PNG per detected system, each with reconstructed staff lines
and a normalized interline spacing.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from pathlib import Path

import cv2
import numpy as np


# Working resolution. A phone photo is downscaled to this long edge before
# anything else: it denoises, and it keeps per-system images small enough that
# Audiveris's curve-tracking step stays well inside memory.
WORKING_LONG_EDGE = 2000

# Interline spacing (px) we normalize every system to. Audiveris is happiest
# with staff heights in roughly the 20-200px range and less happy with very
# small ones, so we resample rather than trusting the capture distance.
TARGET_INTERLINE = 76.0

# Drawn staff-line thickness as a fraction of interline. Music fonts draw
# lines around 0.10-0.14 IL; too thick and Audiveris sees spurious line
# clusters, too thin and it loses the line entirely.
LINE_THICKNESS_IL = 0.10

# Symbol threshold on the flatfielded image. Chosen because music is dark
# (<150) while staff lines are faint (~215); this keeps music and drops lines.
SYMBOL_THRESHOLD = 190

# Staff-line detection uses a deliberately permissive threshold instead. On a
# real phone photo the staff lines are the faintest ink on the page -- often
# only ~30/255 below the paper -- so reusing the music threshold here finds no
# lines at all. Geometry comes from line detection; ink comes from the strict
# symbol threshold; the two are combined at render time.
LINE_THRESHOLD = 245


@dataclass
class System:
    """One detected 5-line staff system."""

    index: int
    rows: list[int]
    interline: float
    x0: int
    x1: int

    @property
    def staff_height(self) -> float:
        return 4.0 * self.interline


@dataclass
class PrepResult:
    systems: list[System] = field(default_factory=list)
    quality: dict = field(default_factory=dict)
    notes: list[str] = field(default_factory=list)
    # The flattened page the systems were actually detected in. Callers that
    # measure the systems (the quality gate) must index into this same array:
    # re-deriving it independently risks measuring a differently-warped image,
    # which silently invalidates every row and extent in `systems`.
    flat: np.ndarray | None = None
    # Multi-staff systems, each a list of the 5-line staves it contains. One
    # entry per image handed to Audiveris; `systems` stays per-staff because the
    # quality metrics are measured per staff.
    groups: list[list[System]] = field(default_factory=list)


def load_oriented(path: Path) -> np.ndarray | None:
    """Read an image as grayscale, honouring EXIF orientation.

    Phone cameras record the sensor orientation in EXIF rather than rotating
    the pixels, so a naive read can yield a sideways page.
    """
    img = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if img is None:
        return None
    try:
        from PIL import Image, ImageOps

        with Image.open(path) as pil:
            fixed = ImageOps.exif_transpose(pil)
            arr = np.array(fixed.convert("RGB"))
        img = cv2.cvtColor(arr, cv2.COLOR_RGB2BGR)
    except Exception:  # noqa: BLE001 - fall back to the raw read
        pass
    return cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)


def downscale_to(img: np.ndarray, long_edge: int = WORKING_LONG_EDGE) -> np.ndarray:
    h, w = img.shape[:2]
    scale = long_edge / float(max(h, w))
    if scale >= 1.0:
        return img
    interp = cv2.INTER_AREA if scale < 1.0 else cv2.INTER_CUBIC
    return cv2.resize(img, (int(round(w * scale)), int(round(h * scale))), interpolation=interp)


def _order_quad(pts: np.ndarray) -> np.ndarray:
    """Order 4 points as top-left, top-right, bottom-right, bottom-left."""
    pts = pts.reshape(4, 2).astype(np.float32)
    s = pts.sum(axis=1)
    d = np.diff(pts, axis=1).ravel()
    return np.array(
        [pts[np.argmin(s)], pts[np.argmin(d)], pts[np.argmax(s)], pts[np.argmax(d)]],
        dtype=np.float32,
    )


def _best_quad(cnt: np.ndarray) -> np.ndarray | None:
    """Reduce a contour to a 4-point polygon, tolerating ragged boundaries.

    A page photographed on a desk often touches the image border, which makes
    its contour ragged: a fixed simplification tolerance either keeps too many
    vertices (and we reject the page) or collapses it to a triangle. So we
    sweep the tolerance and take the first quad that still covers most of the
    contour, falling back to the convex hull and then to a bounding box.
    """
    peri = cv2.arcLength(cnt, True)
    if peri <= 0:
        return None
    target = cv2.contourArea(cnt)
    for source in (cnt, cv2.convexHull(cnt)):
        p = cv2.arcLength(source, True)
        for eps in (0.010, 0.015, 0.020, 0.025, 0.030, 0.040, 0.050, 0.070, 0.090):
            approx = cv2.approxPolyDP(source, eps * p, True)
            if len(approx) != 4:
                continue
            if not cv2.isContourConvex(approx):
                continue
            # A quad should account for most of the shape; a wild approximation
            # that collapses to a sliver is worse than no deskew at all.
            if cv2.contourArea(approx) < 0.55 * target:
                continue
            return approx
    box = cv2.boxPoints(cv2.minAreaRect(cnt))
    return box.reshape(4, 1, 2).astype(np.int32)


def detect_page_quad(gray: np.ndarray) -> np.ndarray | None:
    """Find the dominant bright quadrilateral (the sheet of paper) in frame.

    Returns a quad in the coordinates of ``gray``, or None when the page fills
    the frame or cannot be isolated.
    """
    h, w = gray.shape[:2]
    small = downscale_to(gray, 900) if max(gray.shape[:2]) > 900 else gray
    sh, sw = small.shape[:2]
    blur = cv2.GaussianBlur(small, (5, 5), 0)
    # Paper is the bright, low-texture region; use Otsu then keep large blobs.
    _, bw = cv2.threshold(blur, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    bw = cv2.morphologyEx(bw, cv2.MORPH_CLOSE, np.ones((9, 9), np.uint8))
    contours, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not contours:
        return None
    page_area = float(sh * sw)
    best = None
    for cnt in contours:
        area = cv2.contourArea(cnt)
        if area < 0.20 * page_area:
            continue
        if best is None or area > best[0]:
            best = (area, cnt)
    if best is None:
        return None
    quad = _best_quad(best[1])
    if quad is None:
        return None
    quad = _order_quad(quad)
    # Map back to full resolution.
    quad[:, 0] *= w / float(sw)
    quad[:, 1] *= h / float(sh)
    return quad


def flatten_illumination(gray: np.ndarray, sigma: int = 31) -> np.ndarray:
    """Divide out slow illumination variation, keeping the ink structure.

    A heavily blurred copy of the page estimates the paper/lighting level; the
    ratio of the original to that estimate is flat, which lets one global
    threshold work across the whole page regardless of falloff or glare.
    """
    # Light contrast enhancement for poor camera quality
    try:
        clahe = cv2.createCLAHE(clipLimit=2.5, tileGridSize=(8, 8))
        gray = clahe.apply(gray)
        # Denoise while preserving edges (barlines/staves)
        gray = cv2.bilateralFilter(gray, d=5, sigmaColor=75, sigmaSpace=75)
        # Mild sharpening
        kernel = np.array([[-0.25,-0.25,-0.25], [-0.25,3,-0.25], [-0.25,-0.25,-0.25]])
        gray = cv2.filter2D(gray, -1, kernel)
    except Exception:
        pass
    gray = gray.astype(np.float32)
    background = cv2.GaussianBlur(gray, (0, 0), sigma)
    background = np.maximum(background, 1.0)
    flat = gray / background * 255.0
    return np.clip(flat, 0, 255).astype(np.uint8)


def _staff_line_mask(ink: np.ndarray) -> np.ndarray:
    """Isolate long horizontal runs -- the staff lines.

    Eroding with a wide horizontal kernel keeps only ink that is continuous
    across a large fraction of the page, which is what distinguishes a staff
    line from a note stem or a beam.
    """
    h, w = ink.shape
    length = max(15, int(0.10 * w))
    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (length, 1))
    eroded = cv2.erode(ink, kernel)
    return cv2.dilate(eroded, kernel)


def _group_lines(ys: list[float], interline_range: tuple[int, int]) -> list[list[int]]:
    """Group candidate line positions into 5-line systems.

    Repeatedly takes the most evenly spaced five-line window and removes those
    candidates, so every system on the page is found regardless of how many
    strays are interleaved. Splitting the list on a fixed gap threshold is
    fragile: system separation scales with the music, so any constant either
    merges two systems or shatters one. Scoring windows for spacing uniformity
    is scale-free, and a window that straddles a system boundary is rejected
    automatically because one of its gaps is far larger than the rest.
    """
    lo, hi = interline_range
    remaining = list(range(len(ys)))
    groups: list[list[int]] = []
    while len(remaining) >= 5:
        best: tuple[float, list[int]] | None = None
        for s in range(len(remaining) - 4):
            window = remaining[s : s + 5]
            gaps = np.diff([ys[i] for i in window])
            med = float(np.median(gaps))
            if not (lo <= med <= hi):
                continue
            # Reject windows containing a system-sized jump between lines.
            if float(np.max(gaps)) > 1.6 * med:
                continue
            score = float(np.sum(np.abs(gaps - med)))
            if best is None or score < best[0]:
                best = (score, window)
        if best is None:
            break
        groups.append(best[1])
        drop = set(best[1])
        remaining = [i for i in remaining if i not in drop]
    return groups


def detect_systems(flat: np.ndarray, min_interline: int = 3,
                   max_interline: int = 120,
                   line_threshold: int = LINE_THRESHOLD) -> list[System]:
    """Detect 5-line staff systems in a flattened page image.

    Finds candidate staff lines as long horizontal runs, then groups them into
    systems of five with regular spacing. Returns systems sorted top to bottom.
    """
    h, w = flat.shape[:2]
    ink = (flat < line_threshold).astype(np.uint8) * 255
    lines = _staff_line_mask(ink)

    n, labels, stats, centroids = cv2.connectedComponentsWithStats(lines, connectivity=8)
    ys: list[float] = []
    for i in range(1, n):
        x, y, lw, lh, area = (stats[i, cv2.CC_STAT_LEFT], stats[i, cv2.CC_STAT_TOP],
                             stats[i, cv2.CC_STAT_WIDTH], stats[i, cv2.CC_STAT_HEIGHT],
                             stats[i, cv2.CC_STAT_AREA])
        if lh > 0 and lw / float(lh) < 12:
            continue
        if lw < 0.25 * w or area < 0.05 * w * 2:
            continue
        ys.append(float(centroids[i][1]))
    if len(ys) < 5:
        return []
    ys.sort()

    systems: list[System] = []
    for window in _group_lines(ys, (min_interline, max_interline)):
        rows = [int(round(ys[i])) for i in window]
        interline = (rows[-1] - rows[0]) / 4.0
        if not (min_interline <= interline <= max_interline):
            continue
        x0, x1 = _system_extent(ink, rows, int(round(interline)))
        systems.append(System(index=len(systems), rows=rows, interline=interline, x0=x0, x1=x1))
    # Windows are extracted best-first, so restore reading order for callers.
    systems.sort(key=lambda s: s.rows[0])
    for i, system in enumerate(systems):
        system.index = i
    return systems


def _system_extent(ink: np.ndarray, rows: list[int], interline: int) -> tuple[int, int]:
    """Horizontal ink extent of one system, padded to include the whole staff."""
    h, w = ink.shape
    top = max(0, rows[0] - int(2.2 * interline))
    bot = min(h, rows[-1] + int(2.2 * interline))
    band = (ink[top:bot] > 0).any(axis=0)
    xs = np.where(band)[0]
    if len(xs) == 0:
        return 0, w
    pad = int(1.5 * interline)
    return max(0, int(xs.min()) - pad), min(w, int(xs.max()) + pad)


def group_staves(staves: list[System]) -> list[list[System]]:
    """Group single 5-line staves into the multi-staff systems they belong to.

    Piano music puts two staves on each system, joined by a brace, and an
    engraver spaces the two staves of one system closer together than two
    consecutive systems. Rendering each staff separately and concatenating the
    results interleaves them as treble, bass, treble, bass, which scrambles the
    music no matter how well each staff was recognised.

    Consecutive vertical gaps are therefore clustered: the smaller cluster is
    the within-system gap, the larger one separates systems. Single-staff music
    has no such split, so the clusters coincide and every stave stays on its
    own -- grouping must not invent braces that are not there.
    """
    if len(staves) < 2:
        return [[s] for s in staves]

    gaps = [staves[i + 1].rows[0] - staves[i].rows[0] for i in range(len(staves) - 1)]
    lo, hi = min(gaps), max(gaps)
    if hi <= 0:
        return [[s] for s in staves]

    # 2-means on the gaps; iterate a few times, it converges immediately for
    # this shape of distribution.
    c_lo, c_hi = lo, hi
    for _ in range(16):
        within = [g for g in gaps if abs(g - c_lo) <= abs(g - c_hi)]
        outside = [g for g in gaps if abs(g - c_lo) > abs(g - c_hi)]
        new_lo = sum(within) / len(within) if within else c_lo
        new_hi = sum(outside) / len(outside) if outside else c_hi
        if abs(new_lo - c_lo) < 1e-6 and abs(new_hi - c_hi) < 1e-6:
            c_lo, c_hi = new_lo, new_hi
            break
        c_lo, c_hi = new_lo, new_hi

    # Only treat the gap as "within system" if the two clusters are actually
    # distinguishable. Engraving margins are generous but not arbitrary: a
    # uniform gap distribution means a single-staff part, and pairing on noise
    # would merge unrelated systems.
    separated = c_hi > c_lo * 1.15
    groups: list[list[System]] = [[staves[0]]]
    for i, gap in enumerate(gaps):
        if separated and gap <= (c_lo + c_hi) / 2.0:
            groups[-1].append(staves[i + 1])
        else:
            groups.append([staves[i + 1]])
    return groups



def render_group(flat: np.ndarray, staves: list[System], out_path: Path,
                 target_interline: float = TARGET_INTERLINE,
                 threshold: int = SYMBOL_THRESHOLD,
                 line_thickness_il: float = LINE_THICKNESS_IL,
                 ) -> Path:
    """Write one system -- all of its staves -- as a single binarized PNG.

    Multi-staff systems must reach Audiveris as one image. Given separate
    images it cannot see that two staves share barlines and voices, so it
    cannot pair the hands or resolve cross-staff beaming.
    """
    h, w = flat.shape[:2]
    base_sp = max(s.interline for s in staves)
    top = max(0, int(staves[0].rows[0] - 3.0 * base_sp))
    bot = min(h, int(staves[-1].rows[-1] + 3.0 * base_sp))
    left = max(0, min(s.x0 for s in staves))
    right = min(w, max(s.x1 for s in staves))
    sub = flat[top:bot, left:right]

    mask = (sub < threshold).astype(np.uint8)
    canvas = mask * 255
    thickness = max(2, int(round(base_sp * line_thickness_il)))
    for s in staves:
        for row in s.rows:
            y = row - top - (thickness - 1) // 2
            y0 = max(0, y)
            y1 = min(canvas.shape[0], y + thickness)
            if y1 > y0:
                canvas[y0:y1, :] = 255

    img = 255 - canvas
    scale = max(1.0, target_interline / base_sp)
    if scale > 1.0:
        img = cv2.resize(img, None, fx=scale, fy=scale, interpolation=cv2.INTER_NEAREST)
    margin = max(10, int(1.2 * base_sp * scale))
    img = cv2.copyMakeBorder(img, margin, margin, margin, margin,
                             cv2.BORDER_CONSTANT, value=255)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if not cv2.imwrite(str(out_path), img):
        raise RuntimeError(f"could not write {out_path}")
    return out_path


def prepare_page(image_path: Path, out_dir: Path, working_long_edge: int = WORKING_LONG_EDGE,
                 target_interline: float = TARGET_INTERLINE,
                 threshold: int = SYMBOL_THRESHOLD,
                 render_groups: bool = True) -> PrepResult:
    """Full pipeline: read, orient, deskew, flatten, detect, render.

    Set ``render_groups=False`` to stop after detection. Writing the system
    images is most of this function's cost (measured ~80% on a dense page) and
    the quality gate only reads the detected geometry, so capture preflight has
    no reason to pay for it.
    """
    result = PrepResult()
    gray = load_oriented(image_path)
    if gray is None:
        raise ValueError(f"could not read {image_path}")

    original = (gray.shape[1], gray.shape[0])
    gray = downscale_to(gray, working_long_edge)
    result.notes.append(f"downscaled {original[0]}x{original[1]} -> {gray.shape[1]}x{gray.shape[0]}")

    quad = detect_page_quad(gray)
    flat = flatten_illumination(gray)
    systems = detect_systems(flat)

    if quad is not None:
        (tl, tr, br, bl) = quad
        width = int(max(np.linalg.norm(tr - tl), np.linalg.norm(br - bl)))
        height = int(max(np.linalg.norm(bl - tl), np.linalg.norm(br - tr)))
        width, height = max(width, 16), max(height, 16)
        dst = np.array([[0, 0], [width - 1, 0], [width - 1, height - 1], [0, height - 1]],
                       dtype=np.float32)
        matrix = cv2.getPerspectiveTransform(quad.astype(np.float32), dst)
        warped = cv2.warpPerspective(gray, matrix, (width, height),
                                     flags=cv2.INTER_LINEAR, borderValue=255)
        warped_systems = detect_systems(flatten_illumination(warped))
        # A page quad is only trustworthy if correcting with it actually helps.
        # On a head-on photo the detector often latches onto the music block or
        # a shadow instead of the page; warping to that shape shears the staff
        # lines and destroys the long horizontal runs detection depends on, so
        # a photo that reads fine unwarped can come back with zero systems.
        # Verify empirically instead of trusting the geometry.
        if len(warped_systems) >= len(systems):
            gray, flat, systems = warped, flatten_illumination(warped), warped_systems
            result.notes.append(f"deskewed page quad -> {width}x{height}")
        else:
            result.notes.append(
                f"rejected page quad (systems {len(systems)} -> {len(warped_systems)}); "
                "used image as shot"
            )
    else:
        result.notes.append("page fills frame; no deskew applied")
    if not systems:
        result.quality = {"staffs_found": 0}
        return result

    out_dir.mkdir(parents=True, exist_ok=True)
    groups = group_staves(systems)
    result.groups = groups
    if render_groups:
        for gi, staves in enumerate(groups):
            render_group(flat, staves, out_dir / f"system_{gi:02d}.png",
                         target_interline=target_interline, threshold=threshold)

    result.systems = systems
    result.flat = flat
    result.quality = {
        "staffs_found": len(systems),
        "systems_found": len(groups),
        "interline_min": round(min(s.interline for s in systems), 1),
        "interline_max": round(max(s.interline for s in systems), 1),
        "page_size": [int(flat.shape[1]), int(flat.shape[0])],
    }
    return result
