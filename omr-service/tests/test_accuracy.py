"""Tests for the accuracy metric.

These matter as much as the OMR tests: a metric that flatters a broken
recogniser would have hidden the interleaving bug in the first place.
"""
from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from bench_omr import accuracy  # noqa: E402


class ScorePartTest(unittest.TestCase):
    def test_exact_subsequence_scores_full(self):
        reference = [60, 62, 64, 65, 67, 69, 71, 72]
        scored = accuracy.score_part([62, 65, 69], reference)
        self.assertEqual(scored.matched, 3)
        self.assertEqual(accuracy.PageScore(parts=[scored]).precision, 1.0)

    def test_reports_where_the_match_starts(self):
        # Regression: the position was read off a backwards walk and always
        # came back as len(reference), which made the diagnostic worthless.
        matched, first = accuracy.lcs_match([62, 65, 69],
                                            [60, 62, 64, 65, 67, 69, 71, 72])
        self.assertEqual((matched, first), (3, 1))
        self.assertEqual(accuracy.lcs_match([64], [60, 62, 64]), (1, 2))
        self.assertEqual(accuracy.lcs_match([60, 62, 64], [60, 62, 64]), (3, 0))

    def test_reported_start_is_inside_the_reference(self):
        reference = list(range(40, 90))
        scored = accuracy.score_part([55, 60, 65], reference)
        self.assertLess(scored.window_start, len(reference))

    def test_identical_scores_full(self):
        reference = [60, 61, 62, 63]
        self.assertEqual(accuracy.score_part(list(reference), reference).matched, 4)

    def test_wrong_order_scores_below_right_order(self):
        reference = list(range(60, 80))
        in_order = accuracy.score_part(list(range(60, 70)), reference)
        reversed_order = accuracy.score_part(list(range(69, 59, -1)), reference)
        self.assertGreater(in_order.matched, reversed_order.matched)

    def test_reference_notes_are_never_matched_twice(self):
        # An LCS is a subsequence, so this is why no cross-part cursor is
        # needed to stop repeated material inflating a score.
        reference = [60, 62, 64]
        self.assertEqual(accuracy.score_part([60, 60, 60], reference).matched, 1)

    def test_simultaneous_parts_are_both_scored(self):
        # The hands sound together; scoring them as if sequential scored a
        # correct bass part as zero.
        reference = [48, 60, 50, 62, 52, 64, 54, 67]
        page = accuracy.score_page([[60, 62, 64], [48, 50, 52]], reference)
        self.assertEqual(page.parts[0].matched, 3)
        self.assertEqual(page.parts[1].matched, 3)


class InterleavedHandsTest(unittest.TestCase):
    """The regression this metric exists for.

    Rendering each staff separately and concatenating gives treble, bass,
    treble, bass. The pitches are all present, so an order-blind metric reports
    a perfect score and the bug ships. These cases pin that ordering is scored.
    """

    def setUp(self):
        # A piano reference: bass note then chord tones at each onset.
        self.reference = []
        for i in range(12):
            self.reference += [48 + (i % 4), 60 + (i % 5), 64 + (i % 3), 67]
        self.treble = [60 + (i % 5) for i in range(12)]
        self.bass = [48 + (i % 4) for i in range(12)]

    def test_interleaved_output_scores_worse_than_separated(self):
        interleaved = [p for pair in zip(self.treble, self.bass) for p in pair]
        good = accuracy.score_page([self.treble, self.bass], self.reference)
        bad = accuracy.score_page([interleaved], self.reference)
        self.assertGreater(good.precision, bad.precision)

    def test_treble_alone_scores_high_despite_other_hand_present(self):
        # Slack exists so the other hand's notes are not counted as errors.
        page = accuracy.score_page([self.treble], self.reference)
        self.assertGreater(page.precision, 0.9)

    def test_bass_alone_scores_high_despite_other_hand_present(self):
        page = accuracy.score_page([self.bass], self.reference)
        self.assertGreater(page.precision, 0.9)

    def test_order_blind_metric_would_have_hidden_the_bug(self):
        # Demonstrates why multiset alone is not a sufficient check.
        interleaved = [p for pair in zip(self.treble, self.bass) for p in pair]
        self.assertEqual(accuracy.multiset_recall(interleaved, self.reference), 1.0)
        page = accuracy.score_page([interleaved], self.reference)
        self.assertLess(page.precision, 1.0)


class ScorePageTest(unittest.TestCase):
    def test_reports_per_part_details(self):
        reference = list(range(48, 88))
        page = accuracy.score_page([list(range(60, 70)), list(range(40, 50))],
                                   reference)
        self.assertEqual(len(page.parts), 2)
        self.assertEqual(page.notes, 20)
        self.assertIn("precision", page.describe())

    def test_empty_input_is_safe(self):
        page = accuracy.score_page([], [60, 62, 64])
        self.assertEqual(page.precision, 0.0)
        self.assertEqual(page.notes, 0)

    def test_part_with_no_common_notes_scores_zero(self):
        page = accuracy.score_page([[60, 62], [1, 2, 3]], [60, 62])
        self.assertEqual(page.parts[1].matched, 0)

    def test_multiset_recall_ignores_order(self):
        self.assertEqual(accuracy.multiset_recall([3, 1, 2], [1, 2, 3]), 1.0)
        self.assertEqual(accuracy.multiset_recall([9, 9], [1, 2]), 0.0)


class PartPitchesTest(unittest.TestCase):
    def test_reads_parts_in_order(self):
        from music21 import note, stream

        score = stream.Score()
        for pitch in ("C5", "E4"):
            part = stream.Part()
            part.append(note.Note(pitch))
            score.append(part)
        self.assertEqual(accuracy.part_pitches(score, 0), [72])
        self.assertEqual(accuracy.part_pitches(score, 1), [64])
        self.assertEqual(accuracy.part_pitches(score, 9), [])


if __name__ == "__main__":
    unittest.main()

class OctaveShiftTest(unittest.TestCase):
    """c_scale emitted exactly the right note count with every system an octave
    off, which scored 70% while looking like 48/48. This makes that visible."""

    def test_detects_single_octave_displacement(self):
        reference = [60, 62, 64, 65, 67]
        # Our notes sit an octave high, so the correction moves them down.
        self.assertEqual(accuracy.octave_shift([p + 12 for p in reference], reference), -12)
        self.assertEqual(accuracy.octave_shift([p - 12 for p in reference], reference), 12)

    def test_no_shift_when_notes_are_already_right(self):
        self.assertIsNone(accuracy.octave_shift([60, 62, 64], [60, 62, 64]))

    def test_genuinely_wrong_notes_report_no_shift(self):
        self.assertIsNone(accuracy.octave_shift([61, 63, 65], [60, 62, 64]))

    def test_grand_staff_does_not_report_bogus_shift(self):
        # The bass pitches here also occur in the treble. Plain `p + shift in
        # reference` testing called every grand-staff reading octave-displaced,
        # which is how all 16 measured readings came back shifted. Only a shift
        # that beats the unshifted reading may be reported.
        treble = [72, 74, 76, 77, 79, 81, 83]
        bass = [p - 12 for p in treble]
        reference = treble + bass
        self.assertIsNone(accuracy.octave_shift(treble, reference))
        self.assertIsNone(accuracy.octave_shift(bass, reference))

    def test_repeated_pitch_does_not_satisfy_multiplicity(self):
        # One reference note must not license several of ours.
        reference = [60, 62, 64]
        ours = [48, 48, 48, 48]
        self.assertIsNone(accuracy.octave_shift(ours, reference))

    def test_empty_part(self):
        self.assertIsNone(accuracy.octave_shift([], [60, 62]))
