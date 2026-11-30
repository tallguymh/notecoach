import unittest

from music21 import chord, note, stream

from consensus import confirm, confirmed_note_count, lcs_aligned_indices


def make_score(pitches_per_part, part_count=1):
    """Build a score from lists of MIDI pitches, one list per part."""
    score = stream.Score()
    for pitches in pitches_per_part[:part_count]:
        part = stream.Part()
        for midi in pitches:
            n = note.Note()
            n.pitch.midi = midi
            part.append(n)
        score.insert(0, part)
    return score


def count(score):
    return sum(1 for p in score.parts for n in p.flatten().notes if n.pitches)


class LcsIndicesTest(unittest.TestCase):
    def test_identical_sequences_confirm_everything(self):
        self.assertEqual(lcs_aligned_indices([1, 2, 3], [1, 2, 3]), {0, 1, 2})

    def test_nothing_common(self):
        self.assertEqual(lcs_aligned_indices([1, 2], [8, 9]), set())

    def test_empty_input(self):
        self.assertEqual(lcs_aligned_indices([], [1, 2]), set())
        self.assertEqual(lcs_aligned_indices([1, 2], []), set())

    def test_extra_element_is_dropped(self):
        # 'b' is not in the reference, so only a and c are confirmed
        self.assertEqual(lcs_aligned_indices([60, 99, 62], [60, 62]), {0, 2})

    def test_repeated_pitches_align_monotonically(self):
        # duplicates must not let one reference note confirm two readings
        keep = lcs_aligned_indices([60, 60, 60], [60, 60])
        self.assertEqual(len(keep), 2)


class ConfirmTest(unittest.TestCase):
    def test_identical_reads_are_untouched(self):
        a = make_score([[60, 62, 64]])
        b = make_score([[60, 62, 64]])
        self.assertEqual(count(confirm(a, b)), 3)

    def test_spurious_notes_are_removed(self):
        a = make_score([[60, 62, 64, 65, 67]])   # two extras
        b = make_score([[60, 62, 64]])
        self.assertEqual(count(confirm(a, b)), 3)

    def test_no_notes_are_ever_invented(self):
        # every run has an extra the other lacks; intersection keeps only
        # what both saw
        a = make_score([[60, 62, 70]])
        b = make_score([[60, 62, 71]])
        result = confirm(a, b)
        kept = sorted(n.pitch.midi for n in result.parts[0].flatten().notes)
        self.assertEqual(kept, [60, 62])

    def test_empty_reference_does_not_empty_the_score(self):
        a = make_score([[60, 62]])
        b = make_score([[]])
        self.assertEqual(count(confirm(a, b)), 2)

    def test_missing_part_is_tolerated(self):
        a = make_score([[60, 62, 64], [48, 50]], part_count=2)
        b = make_score([[60, 62, 64]], part_count=1)
        self.assertEqual(count(confirm(a, b)), 5)

    def test_part_count_mismatch_returns_input(self):
        a = make_score([[60, 62]], part_count=1)
        b = make_score([[60, 62], [48]], part_count=2)
        self.assertEqual(count(confirm(a, b)), 2)

    def test_original_score_is_not_mutated(self):
        a = make_score([[60, 62, 64, 65]])
        b = make_score([[60, 62, 64]])
        confirm(a, b)
        self.assertEqual(count(a), 4)

    def test_chord_survives_when_fully_confirmed(self):
        from music21 import pitch as m21pitch

        def chord_score():
            score = stream.Score()
            part = stream.Part()
            for pitches in ((60, 64, 67), (62, 65)):
                part.append(chord.Chord([m21pitch.Pitch(x) for x in pitches]))
            score.insert(0, part)
            return score

        self.assertEqual(confirmed_note_count(chord_score(), chord_score()), 2)

    def test_partly_confirmed_chord_is_dropped(self):
        from music21 import pitch as m21pitch
        full = stream.Score()
        p = stream.Part()
        p.append(chord.Chord([m21pitch.Pitch(x) for x in (60, 64, 67)]))
        full.insert(0, p)

        partial = stream.Score()
        q = stream.Part()
        q.append(chord.Chord([m21pitch.Pitch(x) for x in (60, 64)]))
        q.append(note.Note(m21pitch.Pitch(72)))
        partial.insert(0, q)

        # the chord disagrees between reads, so it is not confirmed; the
        # standalone 72 is agreed on and survives
        self.assertEqual(confirmed_note_count(full, partial), 1)

    def test_never_returns_an_empty_staff(self):
        a = make_score([[60, 62]], part_count=1)
        b = make_score([[]])
        # guarded by the empty-reference branch, but assert the invariant too
        self.assertGreaterEqual(count(confirm(a, b)), 1)


if __name__ == "__main__":
    unittest.main()