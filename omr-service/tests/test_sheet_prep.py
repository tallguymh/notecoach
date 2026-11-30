"""Regression tests for the capture-preparation and quality-gate bugs.

Each test here pins a defect that shipped and silently corrupted results, so
the failure mode cannot come back unnoticed. Run with:

    omr-service/.venv/bin/python -m unittest discover -s omr-service/tests
"""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import cv2  # noqa: E402

import quality_gate  # noqa: E402
import sheet_prep  # noqa: E402
from sheet_prep import System, group_staves  # noqa: E402


def make_staff(top: int, interline: float = 11.0, x0: int = 0, x1: int = 2000) -> System:
    rows = [int(round(top + i * interline)) for i in range(5)]
    return System(index=0, rows=rows, interline=interline, x0=x0, x1=x1)


class GroupStavesTest(unittest.TestCase):
    """Bugs 1+2: staves were concatenated treble/bass, which scrambled order."""

    def test_pairs_grand_staff_piano_staves(self):
        # Two staves per system, tightly spaced (144px apart); systems well
        # separated (194px apart). This is the measured PDF layout.
        tops = [0, 144, 338, 482, 676, 820]
        groups = group_staves([make_staff(t) for t in tops])
        self.assertEqual([len(g) for g in groups], [2, 2, 2])

    def test_keeps_single_staff_music_unpaired(self):
        # A monophonic/vocal part has one staff per system. Grouping must not
        # invent systems that do not exist, or every downstream part count is
        # wrong.
        tops = [0, 200, 400, 600]
        groups = group_staves([make_staff(t) for t in tops])
        self.assertEqual([len(g) for g in groups], [1, 1, 1, 1])

    def test_single_stave_is_its_own_group(self):
        groups = group_staves([make_staff(0)])
        self.assertEqual([len(g) for g in groups], [1])

    def test_empty_input(self):
        self.assertEqual(group_staves([]), [])

    def test_three_staff_organ_groups_all_three(self):
        tops = [0, 140, 280, 560]
        groups = group_staves([make_staff(t) for t in tops])
        self.assertEqual([len(g) for g in groups], [3, 1])

    def test_groups_preserve_top_to_bottom_order(self):
        tops = [0, 144, 338, 482]
        groups = group_staves([make_staff(t) for t in tops])
        flat = [s.rows[0] for g in groups for s in g]
        self.assertEqual(flat, tops)


class RenderGroupTest(unittest.TestCase):
    """Bug 3: a grand-staff system must reach Audiveris as one image."""

    def test_renders_both_staves_into_one_image(self):
        flat = np.full((600, 1200), 255, np.uint8)
        treble, bass = make_staff(100), make_staff(240)
        with tempfile.TemporaryDirectory() as tmp:
            out = sheet_prep.render_group(
                flat, [treble, bass], Path(tmp) / "system_00.png")
            rendered = cv2.imread(str(out), cv2.IMREAD_GRAYSCALE)
        self.assertIsNotNone(rendered)
        # One image, ten reconstructed staff lines: five per stave. A separate
        # render per stave would only ever produce five.
        inked = (rendered < 128).sum(axis=1) > 0.5 * rendered.shape[1]
        bands = [i for i, on in enumerate(inked) if on and (i == 0 or not inked[i - 1])]
        self.assertEqual(len(bands), 10)


class PreparePageTest(unittest.TestCase):
    """Bug 4: a bad page-quad warp silently destroyed staff detection."""

    def _page_with_staves(self, n_staves: int = 2) -> np.ndarray:
        img = np.full((1400, 1000), 255, np.uint8)
        for i in range(n_staves):
            top = 150 + i * 220
            for line in range(5):
                img[top + line * 11, 100:900] = 0
        return img

    def test_staves_survive_and_flat_is_the_measured_image(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "page.png"
            cv2.imwrite(str(src), self._page_with_staves(3))
            result = sheet_prep.prepare_page(src, Path(tmp) / "systems")
        self.assertGreaterEqual(len(result.systems), 2)
        # `flat` must be the image the systems were detected in, otherwise every
        # metric indexed into it is meaningless.
        self.assertIsNotNone(result.flat)
        self.assertEqual(len(result.groups), len(result.systems))
        self.assertEqual(result.quality["staffs_found"], len(result.systems))
        self.assertEqual(result.quality["systems_found"], len(result.groups))

    def test_one_image_per_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "page.png"
            cv2.imwrite(str(src), self._page_with_staves(2))
            out_dir = Path(tmp) / "systems"
            result = sheet_prep.prepare_page(src, out_dir)
            images = sorted(out_dir.glob("system_*.png"))
        self.assertEqual(len(images), len(result.groups))


class GateThresholdTest(unittest.TestCase):
    """Bug 5: the gate rejected readable pages for being small, not bad.

    Thresholds are pinned to the measured separation between real readable and
    unreadable captures rather than to round numbers.
    """

    def test_readable_scan_is_not_rejected_for_small_interline(self):
        self.assertLess(quality_gate.MIN_INTERLINE_PX, 7.5)

    def test_glare_bound_leaves_headroom_above_worst_real_capture(self):
        self.assertGreaterEqual(quality_gate.MAX_GLARE_FRACTION, 0.0648)

    def test_barline_threshold_sits_in_the_measured_gap(self):
        # Nine captures scored against ground truth: every capture reaching 87%+
        # measured >= 10.9 columns/1000px, and the two genuinely unreadable ones
        # measured 1.3 and 2.7. A real teaser page measures 3.7, so the empty
        # band is 2.7-3.7 and the floor belongs inside it. Anything at the 2.7
        # failure level or below must be rejected.
        self.assertGreater(quality_gate.MIN_BARLINE_EVIDENCE, 2.7)
        self.assertLessEqual(quality_gate.MIN_BARLINE_EVIDENCE, 3.7)

    def test_contrast_does_not_reject_on_its_own(self):
        # staff_line_contrast does not track accuracy: it reads 2.0 on a capture
        # transcribing at 99.2% and 0.0 on one reaching 95.0%. Gating on it
        # rejected three readable pages, so it must not produce a failure code.
        self.assertFalse(hasattr(quality_gate, "MIN_LINE_CONTRAST"))
        source = Path(quality_gate.__file__).read_text()
        self.assertNotIn('failures.append("low_contrast")', source)

    def test_metrics_are_measured_on_prepared_image(self):
        # Gate must not re-derive the flattened page independently.
        source = Path(quality_gate.__file__).read_text()
        self.assertIn("prepared.flat", source)


class ProvisioningTest(unittest.TestCase):
    """Bug 8: the container image built but Audiveris could not start in it.

    Audiveris registers its GTK toolkit through JNA even under -batch and exits
    with UnsatisfiedLinkError when the library is missing. Nothing else in the
    service fails, so this only shows up as a 100% conversion failure in
    production -- pin it here instead.
    """

    def setUp(self):
        self.dockerfile = (Path(__file__).resolve().parent.parent
                           / "Dockerfile").read_text()

    def test_image_provides_the_gtk_library_audiveris_loads(self):
        self.assertIn("libgtk-3-0", self.dockerfile)

    def test_image_provisions_audiveris_itself(self):
        # The runtime must not depend on a host directory or a second image.
        self.assertIn("/opt/audiveris", self.dockerfile)
        self.assertIn("AUDIVERIS_SHA256", self.dockerfile)

    def test_image_is_amd64(self):
        # Audiveris publishes no other architecture; the pin is deliberate.
        self.assertIn("--platform=linux/amd64", self.dockerfile)


if __name__ == "__main__":
    unittest.main()