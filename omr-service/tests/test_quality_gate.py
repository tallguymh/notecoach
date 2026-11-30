"""Behavioural tests for the capture-quality gate on synthetic images.

The gate decides whether an uploaded photo is readable *before* OMR runs, so a
wrong verdict either rejects good sheet music or lets an unreadable page become a
silently wrong score. ``test_sheet_prep`` pins the threshold *values*; this file
pins what the gate actually *does* to images, by rendering pages with a known
number of barlines / staff spacing / blur and asserting the verdict.

Run with:

    omr-service/.venv/bin/python -m unittest discover -s omr-service/tests
"""
from __future__ import annotations

import os
import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import cv2  # noqa: E402

import quality_gate  # noqa: E402


def render_page(
    width: int = 1400,
    height: int = 1000,
    n_systems: int = 3,
    barlines: int = 4,
    interline: int = 24,
    blur: int = 0,
    paper: int = 244,
    line_level: int = 150,
    bar_level: int = 60,
    bar_thickness: int = 2,
) -> np.ndarray:
    """A synthetic sheet-music photo with a controllable amount of structure.

    ``barlines`` is the number of *gaps* per system, so the number of vertical
    strokes drawn is ``barlines + 1``. ``blur`` is a Gaussian kernel size: 0
    leaves the page crisp and larger values wash out the thin barline strokes,
    which is the real failure the gate exists to catch.
    """
    img = np.full((height, width), paper, np.uint8)
    img[:12, :] = 30
    img[-12:, :] = 30
    img[:, :12] = 30
    img[:, -12:] = 30
    margin_x = 140
    y = 120
    for _ in range(n_systems):
        rows = [int(y + i * interline) for i in range(5)]
        for r in rows:
            cv2.line(img, (margin_x, r), (width - margin_x, r), line_level, 1)
        if barlines > 0:
            for b in range(barlines + 1):
                x = min(margin_x + int(b * (width - 2 * margin_x) / barlines),
                        width - margin_x)
                cv2.line(img, (x, rows[0]), (x, rows[-1]), bar_level, bar_thickness)
        y += int(interline * 7.5)
    if blur > 0:
        img = cv2.GaussianBlur(img, (blur | 1, blur | 1), 0)
    return img


def assess_image(img: np.ndarray) -> quality_gate.Verdict:
    fd, path = tempfile.mkstemp(suffix=".png")
    os.close(fd)
    try:
        cv2.imwrite(path, img)
        return quality_gate.assess(Path(path))
    finally:
        os.unlink(path)


class ReadablePageTest(unittest.TestCase):
    """A page with clear staves and barlines must pass every check."""

    def test_clear_page_is_accepted(self):
        v = assess_image(render_page())
        self.assertTrue(v.ok, f"expected accept, got {v.failures}")
        self.assertEqual([], v.failures)
        self.assertGreaterEqual(v.metrics["staves_found"], 1)

    def test_noise_floor_does_not_reject_a_clean_page(self):
        img = render_page()
        noisy = np.clip(
            img.astype(np.float32)
            + np.random.default_rng(0).normal(0, 6, img.shape),
            0, 255,
        ).astype(np.uint8)
        self.assertTrue(assess_image(noisy).ok)

    def test_more_barlines_means_more_evidence(self):
        # The metric that decides the verdict must actually respond to the
        # structure it claims to measure; a flat response would mean the gate is
        # gating on something else entirely.
        sparse = assess_image(render_page(barlines=1)).metrics["barline_evidence_per_1000px"]
        dense = assess_image(render_page(barlines=6)).metrics["barline_evidence_per_1000px"]
        self.assertGreater(dense, sparse)


class UnreadablePageTest(unittest.TestCase):
    """Each documented failure mode must produce its own actionable code."""

    def test_blank_page_reports_no_staves(self):
        v = assess_image(np.full((1000, 1400), 244, np.uint8))
        self.assertFalse(v.ok)
        self.assertIn("no_staves", v.failures)

    def test_staff_lines_too_close_reports_no_staves(self):
        # Sub-resolvable interline: the lines blur into one band and no staff can
        # be detected, which is the "photographed from too far away" case.
        v = assess_image(render_page(interline=1))
        self.assertFalse(v.ok)
        self.assertIn("no_staves", v.failures)

    def test_faint_barlines_report_no_barlines(self):
        # Staff geometry is intact but the vertical strokes are too faint to
        # carry rhythm: the decisive readability failure.
        v = assess_image(render_page(bar_level=230, bar_thickness=1))
        self.assertFalse(v.ok)
        self.assertIn("no_barlines", v.failures)

    def test_blur_erodes_barline_evidence(self):
        # A crisp page passes; adding blur until the barlines stop spanning the
        # staff must flip the verdict. This is the exact silent-OMR-failure the
        # gate was built to catch.
        crisp = assess_image(render_page(bar_thickness=1, bar_level=120, blur=1))
        blurred = assess_image(render_page(bar_thickness=1, bar_level=120, blur=9))
        self.assertTrue(crisp.ok, f"crisp page should pass: {crisp.failures}")
        self.assertFalse(blurred.ok)
        self.assertIn("no_barlines", blurred.failures)


class VerdictShapeTest(unittest.TestCase):
    """The app renders this struct directly, so its shape is part of the API."""

    def test_verdict_serializes_with_expected_keys(self):
        d = assess_image(render_page()).to_dict()
        for key in ("ok", "score", "message", "metrics", "failures"):
            self.assertIn(key, d)
        self.assertIsInstance(d["ok"], bool)
        self.assertIsInstance(d["failures"], list)

    def test_rejection_message_is_actionable(self):
        v = assess_image(render_page(bar_level=230, bar_thickness=1))
        self.assertFalse(v.ok)
        # The app shows this verbatim; it must tell the user what to do.
        self.assertTrue(len(v.message) > 0)
        self.assertEqual(v.message[0], v.message[0].upper())


if __name__ == "__main__":
    unittest.main()
