import hashlib
import os
import tempfile
import unittest
from pathlib import Path

from server import _upscale


class UpscaleTest(unittest.TestCase):
    """The resampling filter is load-bearing, so it gets pinned as a golden hash."""

    # Bytes of cv2.INTER_CUBIC 1.5x on the reference page.png -- the exact image
    # that measured 98.4% recall / 91.6% ordered with correct clefs. Lanczos
    # ringing around staff lines costs Oemer both clefs on the page.
    GOLDEN_1P5X = "3762a7221427794721ab7c1cf5b7b5b6"

    def _reference_page(self):
        # Optional local benchmark image (not shipped in the repo); override
        # with NOTECOACH_BENCH_PAGE. Skips when absent, e.g. on CI.
        return Path(os.environ.get(
            "NOTECOACH_BENCH_PAGE",
            str(Path.home() / "Documents/omr-bench/reference/page.png"),
        ))

    def test_cubic_matches_the_measured_image(self):
        src = self._reference_page()
        if not src.exists():
            self.skipTest("reference page.png not present")
        with tempfile.TemporaryDirectory() as tmp:
            out = _upscale(src, 1.5, Path(tmp))
            self.assertEqual(
                hashlib.md5(out.read_bytes()).hexdigest(), self.GOLDEN_1P5X)

    def test_factor_at_or_below_one_is_a_passthrough(self):
        src = self._reference_page()
        if not src.exists():
            self.skipTest("reference page.png not present")
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(_upscale(src, 1.0, Path(tmp)), src)
            self.assertEqual(_upscale(src, 0.5, Path(tmp)), src)

    def test_output_scales_by_the_factor(self):
        import cv2

        src = self._reference_page()
        if not src.exists():
            self.skipTest("reference page.png not present")
        with tempfile.TemporaryDirectory() as tmp:
            out = _upscale(src, 2.0, Path(tmp))
            got = cv2.imread(str(out), cv2.IMREAD_GRAYSCALE)
            base = cv2.imread(str(src), cv2.IMREAD_GRAYSCALE)
            self.assertEqual(got.shape[0], base.shape[0] * 2)
            self.assertEqual(got.shape[1], base.shape[1] * 2)

    def test_missing_file_is_returned_unchanged(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "nope.png"
            self.assertEqual(_upscale(missing, 1.5, Path(tmp)), missing)


if __name__ == "__main__":
    unittest.main()