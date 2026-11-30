"""Capture-quality gate for sheet-music photos.

Optical music recognition cannot invent structure that a photo does not
contain. A page photographed out of focus, too far away, at a glancing angle,
or under glare loses the thin vertical strokes -- note stems, barlines, flags,
beams -- that carry the rhythm. The recognizer then sees a handful of floating
noteheads with no metre and no measure boundaries, and returns a plausible
looking but wrong score. That failure is silent: the user gets MIDI and no
warning that the photo was unreadable.

This module measures the image properties that predict that failure and turns
them into an up-front verdict with an actionable message, so a bad photo is
rejected at capture time instead of becoming a silently wrong score.

The checks, and why each one matters:

``staves_found``
    The page must actually contain detectable five-line staves.
``staff_line_contrast``
    Staff lines are the faintest ink on a real photo. If the contrast between
    line and paper is a few levels, the geometry cannot be recovered.
``interline_px``
    Interline spacing must be large enough for stems (~0.1 IL wide) to survive
    to a couple of pixels. Sub-8px spacing means the camera was too far away.
``barline_evidence``
    The strongest predictor. Barlines are full-staff-height vertical strokes
    and are the first thing to vanish under blur. Counting columns whose ink
    runs at least ~85% of the staff height separates a readable page from an
    unreadable one far better than sharpness alone, because it tests for the
    exact structure OMR needs rather than for general crispness.
``glare``
    A bright blown-out patch reflects light off the page and erases ink.
``page_coverage``
    The sheet should fill most of the frame; a distant page wastes resolution
    on background.
``perspective``
    A strongly skewed page gives unevenly spaced staff lines.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from pathlib import Path

import cv2
import numpy as np

import sheet_prep

# A photo passes only if every one of these holds.
#
# Thresholds come from measured accuracy, not from proxy statistics. The
# decisive signal is barline evidence: across nine real captures scored against
# ground truth (three pages, phone camera / phone-app scan / clean render) every
# capture reaching 87%+ measures 10.9-16.6 columns per 1000px, while the two
# genuinely unreadable ones measure 1.3 and 2.7. There is no overlap, and
# MIN_BARLINE_EVIDENCE sits in that gap.
#
# staff_line_contrast was the gate in an earlier revision and is now advisory
# only. Measured directly, it does not track accuracy: it reads 2.0 on a capture
# that transcribes at 99.2% and 0.0 on one that reaches 95.0%, because the value
# is computed on a page already normalised to a fixed interline and so depends
# mostly on the capture device. Gating on it rejected three readable pages,
# including the second-best capture measured. It stays in the metrics and still
# drives the weighted score, but it no longer rejects on its own.
#
# The interline floor is deliberately low. System images are re-rendered at a
# fixed target interline (see sheet_prep.TARGET_INTERLINE), so a small staff in
# the source is upscaled before Audiveris ever sees it and its size is not what
# limits recognition. A crisp, well-focused 1125x1445 scan measures 7.5px and
# transcribes better than a full-resolution blurry one, so requiring 8px
# rejected a good scan for being small rather than bad. The floor now only
# catches pages whose staff lines cannot be resolved at all; distance is caught
# by contrast and coverage, which actually respond to it.
MIN_STAVES = 1
MIN_INTERLINE_PX = 2.0
# Recalibrated against measured accuracy across nine real captures (three pages,
# phone camera / phone-app scan / clean render).
#
# staff_line_contrast does not discriminate. It reads 2.0 on the capture that
# transcribes at 99.2/92.7 and 0.0 on one that reaches 95.0/92.5, because the
# measurement is taken on a page already normalised to a fixed interline and so
# tracks the capture device more than readability. The old 8.0 sat inside that
# noise and rejected three good readings, including the second-best capture
# measured.
#
# Barline evidence separates the population: every capture scoring 87%+
# measures 10.9-16.6, and the two genuine failures measure 1.3 and 2.7. A real
# teaser page in the repo measures 3.7, so the genuinely empty band is 2.7-3.7
# (not 2.7-10.9); the floor sits in the middle of it. Anything at or above the
# 2.7 failure level is treated as too faint to carry rhythm.
MIN_BARLINE_EVIDENCE = 3.0     # columns per system with a near-full-height run
MIN_PAGE_COVERAGE = 0.15
MAX_SKEW_DEGREES = 12.0
# Glare is a weak signal here because illumination is flat-fielded before
# measurement, so a specular highlight that survives flattening is usually not
# what limits the result. The one strongly-glared real capture still measured
# 11.1 contrast and 13.0 barline evidence, so 0.06 rejected a readable page. The
# bound now only catches glare severe enough to be the dominant defect.
MAX_GLARE_FRACTION = 0.25


@dataclass
class Verdict:
    ok: bool
    score: float
    message: str
    metrics: dict = field(default_factory=dict)
    failures: list[str] = field(default_factory=list)

    def to_dict(self) -> dict:
        return {
            "ok": self.ok,
            "score": round(self.score, 3),
            "message": self.message,
            "metrics": self.metrics,
            "failures": self.failures,
        }


def _line_contrast(flat: np.ndarray, system: sheet_prep.System) -> float:
    """Median contrast between staff-line rows and the paper just above them."""
    rows = system.rows
    gaps = np.diff(rows)
    contrasts = []
    for r, gap in zip(rows[:-1], gaps):
        line = flat[max(0, r - 1): r + 2, system.x0: system.x1]
        above = flat[max(0, r - int(gap * 0.6)): r, system.x0: system.x1]
        if line.size == 0 or above.size == 0:
            continue
        # Ignore columns where music sits on the line; compare medians.
        contrasts.append(float(np.median(above) - np.median(line)))
    return float(np.median(contrasts)) if contrasts else 0.0


def _barline_evidence(flat: np.ndarray, system: sheet_prep.System,
                      threshold: int = sheet_prep.SYMBOL_THRESHOLD) -> float:
    """Columns per 1000px whose ink runs nearly the full staff height.

    This is the decisive readability signal: barlines span all five lines, so a
    readable page always shows some, and an unreadable one shows none.
    """
    h, w = flat.shape[:2]
    sp = system.interline
    top = max(0, int(system.rows[0]))
    bot = min(h, int(system.rows[-1]) + 1)
    band = flat[top:bot, system.x0: system.x1]
    if band.size == 0:
        return 0.0
    mask = (band < threshold).astype(np.uint8)
    # A barline spans exactly the five lines, i.e. 4 x interline. Require most
    # of that span so stems and beams (which cover far less) do not count.
    need = int(0.85 * (bot - top))
    if need < 3:
        return 0.0
    heights = np.zeros(mask.shape[1], dtype=np.int32)
    run = np.zeros(mask.shape[1], dtype=np.int32)
    for y in range(mask.shape[0]):
        run = np.where(mask[y], run + 1, 0)
        heights = np.maximum(heights, run)
    hits = int((heights >= need).sum())
    width = max(1, mask.shape[1])
    return 1000.0 * hits / width


def _glare_fraction(gray: np.ndarray) -> float:
    """Fraction of the page that is a blown-out specular highlight.

    Glare must be distinguished from simply white paper: a clean scan is mostly
    textureless white, and flagging that would reject every good input. What
    actually destroys ink is a region *brighter than the page's own paper
    level*, so we compare against the modal paper brightness and only count
    textureless pixels that exceed it.
    """
    small = cv2.resize(gray, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA)
    # Estimate the *paper* level, not the image median: a photo of a page on a
    # dark desk has a median dominated by the background, which would make every
    # normal sheet look like a highlight.
    bright_half = small[small >= np.median(small)]
    paper = float(np.median(bright_half)) if bright_half.size else float(np.median(small))
    brighter = small >= (paper + 10.0)
    if not brighter.any():
        return 0.0
    # Textureless: local standard deviation is negligible.
    f = small.astype(np.float32)
    mean = cv2.blur(f, (9, 9))
    mean_sq = cv2.blur(f ** 2, (9, 9))
    var = np.maximum(mean_sq - mean ** 2, 0)
    return float((brighter & (var < 4.0)).mean())


def _page_coverage(gray: np.ndarray) -> float:
    small = cv2.resize(gray, None, fx=0.4, fy=0.4, interpolation=cv2.INTER_AREA)
    blur = cv2.GaussianBlur(small, (5, 5), 0)
    _, bw = cv2.threshold(blur, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    bright = bw > 128
    n, labels, stats, _ = cv2.connectedComponentsWithStats(bright.astype(np.uint8), 8)
    page = small.shape[0] * small.shape[1]
    if n <= 1:
        return 0.0
    biggest = max(stats[1:, cv2.CC_STAT_AREA])
    return float(biggest) / float(page)


def _skew_degrees(quad: np.ndarray | None) -> float:
    """Largest departure from a rectangle, in degrees."""
    if quad is None:
        return 0.0
    (tl, tr, br, bl) = quad
    def angle(p, q, r):
        v1 = p - q
        v2 = r - q
        n1, n2 = np.linalg.norm(v1), np.linalg.norm(v2)
        if n1 == 0 or n2 == 0:
            return 0.0
        cosv = float(np.clip(np.dot(v1, v2) / (n1 * n2), -1.0, 1.0))
        return math.degrees(math.acos(cosv))
    return max(angle(tl, tr, br), angle(tr, br, bl),
               angle(br, bl, tl), angle(bl, tl, tr)) - 90.0


def assess(image_path: Path, prepared: sheet_prep.PrepResult | None = None,
           work_dir: Path | None = None) -> Verdict:
    """Assess a photo for OMR readability. Never raises on a bad image."""
    metrics: dict = {}
    failures: list[str] = []
    gray = sheet_prep.load_oriented(image_path)
    if gray is None:
        return Verdict(False, 0.0, "That file could not be read as an image.",
                       metrics, ["unreadable"])
    gray = sheet_prep.downscale_to(gray)

    if prepared is None:
        # The gate reads detected geometry only, so skip writing the system
        # images: that is most of prepare_page's cost and nothing here uses it.
        if work_dir is None:
            import tempfile

            with tempfile.TemporaryDirectory(prefix="nc_quality_") as tmp:
                prepared = sheet_prep.prepare_page(image_path, Path(tmp),
                                                   render_groups=False)
        else:
            prepared = sheet_prep.prepare_page(image_path, work_dir,
                                               render_groups=False)

    systems = prepared.systems
    metrics["staves_found"] = len(systems)
    metrics["page_size"] = [int(gray.shape[1]), int(gray.shape[0])]
    metrics["page_coverage"] = round(_page_coverage(gray), 3)
    metrics["glare_fraction"] = round(_glare_fraction(gray), 4)
    metrics["skew_degrees"] = round(_skew_degrees(sheet_prep.detect_page_quad(gray)), 2)

    if not systems:
        return Verdict(
            False, 0.0,
            "No musical staves were found on this page. Point the camera at the "
            "sheet music so the staves fill the frame, and avoid a plain or "
            "textured surface.",
            metrics, ["no_staves"])

    interlines = [s.interline for s in systems]
    contrasts: list[float] = []
    evidence: list[float] = []


    # Measure the systems inside the exact flattened page they were detected
    # in. Recomputing the pipeline here used to warp independently of
    # prepare_page, so system rows and extents were indexed against a
    # differently-shaped image and every metric degraded to zero.
    flat = prepared.flat
    if flat is None:
        flat = sheet_prep.flatten_illumination(gray)
    for s in systems:
        contrasts.append(_line_contrast(flat, s))
        evidence.append(_barline_evidence(flat, s))

    metrics["interline_min"] = round(float(min(interlines)), 1)
    metrics["interline_max"] = round(float(max(interlines)), 1)
    metrics["staff_line_contrast"] = round(float(np.median(contrasts)), 1)
    metrics["barline_evidence_per_1000px"] = round(float(np.median(evidence)), 1)
    metrics["systems_with_barlines"] = int(sum(1 for e in evidence if e >= MIN_BARLINE_EVIDENCE))

    if len(systems) < MIN_STAVES:
        failures.append("no_staves")
    if float(np.median(interlines)) < MIN_INTERLINE_PX:
        failures.append("too_far")
    if float(np.median(evidence)) < MIN_BARLINE_EVIDENCE:
        failures.append("no_barlines")
    if float(metrics["page_coverage"]) < MIN_PAGE_COVERAGE:
        failures.append("page_too_small")
    if abs(float(metrics["skew_degrees"])) > MAX_SKEW_DEGREES:
        failures.append("skewed")
    if float(metrics["glare_fraction"]) > MAX_GLARE_FRACTION:
        failures.append("glare")

    # Weighted score, for ranking rather than pass/fail.
    parts = [
        (min(1.0, float(np.median(evidence)) / 6.0), 0.30),
        (min(1.0, float(np.median(interlines)) / 14.0), 0.20),
        (min(1.0, float(np.median(contrasts)) / 25.0), 0.20),
        (min(1.0, float(metrics["page_coverage"]) / 0.75), 0.15),
        (1.0 if abs(float(metrics["skew_degrees"])) <= MAX_SKEW_DEGREES else 0.0, 0.15),
    ]
    score = sum(w * v for v, w in parts)

    if not failures:
        message = "Looks readable."
    else:
        message = _advice(failures, metrics)
    return Verdict(ok=not failures, score=score, message=message,
                   metrics=metrics, failures=failures)


def _advice(failures: list[str], metrics: dict) -> str:
    """Turn failure codes into one concrete, actionable instruction."""
    if "no_staves" in failures:
        return ("Couldn't find any musical staves. Fill the frame with the sheet "
                "music and make sure you are photographing the printed page.")
    tips: list[str] = []
    if "no_barlines" in failures:
        tips.append("hold the phone still and tap the page to focus, then move "
                    "closer until one staff fills about a third of the screen")
    if "too_far" in failures:
        tips.append("move closer so the staff lines are clearly separated")
    if "glare" in failures:
        tips.append("tilt the phone slightly to move the glare off the page")
    if "skewed" in failures:
        tips.append("hold the phone parallel to the page")
    if "page_too_small" in failures:
        tips.append("move closer so the page fills the frame")
    if not tips:
        tips.append("retake the photo in brighter, even light, closer and square to the page")
    lead = "This photo is too blurry or too far away to read reliably. "
    return lead + "; ".join(tips) + "."
