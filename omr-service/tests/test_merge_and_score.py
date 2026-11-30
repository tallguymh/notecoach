"""Regression tests for MusicXML assembly and scoring.

Bug 6: merging per-system scores concatenated duplicate measure numbers, which
made music21 derive inconsistent offsets and abort mid-export, losing the page.
"""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import audiveris_runner  # noqa: E402
from bench_omr import metrics  # noqa: E402


def build_score(path: Path, treble: list[tuple[str, float]],
                bass: list[tuple[str, float]], measures: int = 2) -> Path:
    """Write a small two-part MusicXML file shaped like an Audiveris system."""
    from music21 import note, stream

    score = stream.Score()
    for pitches in (treble, bass):
        part = stream.Part()
        # Pickup measure carries the notes, then numbered measures follow, which
        # is the shape Audiveris emits and the shape merge_systems assumes.
        pickup = stream.Measure(number=0)
        for degree, length in pitches:
            pickup.append(note.Note(degree, quarterLength=length))
        part.append(pickup)
        for number in range(1, measures + 1):
            measure = stream.Measure(number=number)
            measure.append(note.Rest(quarterLength=4.0))
            part.append(measure)
        score.append(part)
    score.write("musicxml", fp=str(path))
    return path


class MergeSystemsTest(unittest.TestCase):
    def test_renumbers_measures_into_one_continuous_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = build_score(Path(tmp) / "a.musicxml", [("C5", 1.0)], [("C3", 2.0)])
            b = build_score(Path(tmp) / "b.musicxml", [("D5", 1.0)], [("D3", 2.0)])
            merged_path = audiveris_runner.merge_systems([a, b])
            self.assertIsNotNone(merged_path)
            from music21 import converter

            merged = converter.parse(str(merged_path))
        for part in merged.parts:
            numbers = [str(m.number) for m in part.getElementsByClass("Measure")]
            self.assertEqual(len(numbers), len(set(numbers)),
                             f"duplicate measure numbers: {numbers}")

    def test_keeps_one_part_per_staff_in_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = build_score(Path(tmp) / "a.musicxml", [("C5", 1.0)], [("C3", 2.0)])
            b = build_score(Path(tmp) / "b.musicxml", [("E5", 1.0)], [("E3", 2.0)])
            merged_path = audiveris_runner.merge_systems([a, b])
            from music21 import converter

            merged = converter.parse(str(merged_path))
        self.assertEqual(len(merged.parts), 2)
        # Treble part first, bass second -- not interleaved into one part.
        first = [n.nameWithOctave for n in merged.parts[0].flatten().notes]
        self.assertEqual(first[:2], ["C5", "E5"])

    def test_pickup_measure_keeps_its_number(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = build_score(Path(tmp) / "a.musicxml", [("C5", 1.0)], [("C3", 2.0)])
            merged_path = audiveris_runner.merge_systems([a, a])
            from music21 import converter

            merged = converter.parse(str(merged_path))
        numbers = [str(m.number) for m in merged.parts[0].getElementsByClass("Measure")]
        self.assertEqual(numbers[0], "0")

    def test_unreadable_system_does_not_lose_the_page(self):
        with tempfile.TemporaryDirectory() as tmp:
            good = build_score(Path(tmp) / "good.musicxml", [("C5", 1.0)], [("C3", 2.0)])
            bad = Path(tmp) / "bad.musicxml"
            bad.write_text("this is not xml at all")
            merged_path = audiveris_runner.merge_systems([good, bad])
        self.assertIsNotNone(merged_path)

    def test_single_system_is_returned_as_is(self):
        with tempfile.TemporaryDirectory() as tmp:
            only = build_score(Path(tmp) / "only.musicxml", [("C5", 1.0)], [("C3", 2.0)])
            self.assertEqual(audiveris_runner.merge_systems([only]), only)

    def test_no_systems_returns_none(self):
        self.assertIsNone(audiveris_runner.merge_systems([]))


class TimeoutTest(unittest.TestCase):
    def test_default_timeout_is_configurable(self):
        import os

        previous = os.environ.pop("NOTECOACH_AUDIVERIS_TIMEOUT", None)
        try:
            self.assertGreaterEqual(audiveris_runner.default_timeout(), 900)
            os.environ["NOTECOACH_AUDIVERIS_TIMEOUT"] = "60"
            self.assertEqual(audiveris_runner.default_timeout(), 60)
            os.environ["NOTECOACH_AUDIVERIS_TIMEOUT"] = "not-a-number"
            self.assertGreater(audiveris_runner.default_timeout(), 0)
        finally:
            os.environ.pop("NOTECOACH_AUDIVERIS_TIMEOUT", None)
            if previous is not None:
                os.environ["NOTECOACH_AUDIVERIS_TIMEOUT"] = previous


class AlignTest(unittest.TestCase):
    """Bug 7: aligning an OMR sequence shorter than ground truth raised."""

    def test_shorter_prediction_does_not_raise(self):
        pairs = metrics.align([60, 62, 64, 65, 67, 69], [60, 62, 64])
        self.assertEqual([p for p in pairs if p[2]],
                         [(60, 60, True), (62, 62, True), (64, 64, True)])
        self.assertEqual([p for p in pairs if p[1] is None],
                         [(65, None, False), (67, None, False), (69, None, False)])

    def test_longer_prediction_is_booked_as_insertions(self):
        pairs = metrics.align([60, 62], [60, 62, 64, 67])
        self.assertEqual([p for p in pairs if p[0] is None],
                         [(None, 64, False), (None, 67, False)])

    def test_identical_sequences_match_throughout(self):
        seq = [60, 62, 64, 65, 67]
        pairs = metrics.align(seq, list(seq))
        self.assertTrue(all(p[2] for p in pairs))

    def test_empty_prediction(self):
        self.assertIsNotNone(metrics.align([], [60, 62]))
        self.assertIsNotNone(metrics.align([60, 62], []))


if __name__ == "__main__":
    unittest.main()