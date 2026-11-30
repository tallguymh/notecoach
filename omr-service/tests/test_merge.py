import json
import tempfile
import unittest
from pathlib import Path

from music21 import clef as m21clef
from music21 import converter, note as m21note, pitch as m21pitch, stream

import merge


def _score(pitches_per_part: dict[str, list[int]]) -> stream.Score:
    """Build a score with one part per role, notes one quarter apart."""
    score = stream.Score()
    for role, pitches in pitches_per_part.items():
        part = stream.Part(id=role)
        part.append(m21clef.TrebleClef() if role == "treble" else m21clef.BassClef())
        for i, p in enumerate(pitches):
            n = m21note.Note(pitch=m21pitch.Pitch(midi=p))
            n.quarterLength = 1.0
            part.insert(float(i), n)
        score.insert(0, part)
    return score


def _write(score: stream.Score, path: Path) -> Path:
    score.write("musicxml", fp=str(path))
    return path


def _pitches(path: Path) -> list[list[int]]:
    sc = converter.parse(str(path))
    out = []
    for part in sc.parts:
        out.append([max(p.midi for p in n.pitches)
                    for n in part.recurse().notes if n.pitches])
    return out


TRUTH = {"treble": [60, 62, 64, 65, 67, 69, 71, 72]}


class FuseTest(unittest.TestCase):
    def _fuse(self, aud, oem):
        d = Path(tempfile.mkdtemp())
        a = _write(_score(aud), d / "aud.musicxml")
        o = _write(_score(oem), d / "oem.musicxml")
        return merge.fuse(a, o, d / "out")

    def test_identical_readings_are_unchanged(self):
        fused = self._fuse(TRUTH, TRUTH)
        self.assertEqual(_pitches(fused.musicxml), [TRUTH["treble"]])
        self.assertEqual(fused.stats["treble"]["octave_shift"], 0)

    def test_completeness_is_recovered_when_oemer_drops_notes(self):
        """The whole point: Oemer is right about what it read, Audiveris supplies
        the rest."""
        oem = {"treble": TRUTH["treble"][:4]}
        fused = self._fuse(TRUTH, oem)
        self.assertEqual(_pitches(fused.musicxml), [TRUTH["treble"]])
        self.assertEqual(fused.stats["treble"]["notes_only_oemer"], 0)
        self.assertEqual(fused.stats["treble"]["notes_only_audiveris"], 4)

    def test_oemer_supplies_notes_audiveris_missed(self):
        aud = {"treble": TRUTH["treble"][:3]}
        fused = self._fuse(aud, TRUTH)
        self.assertEqual(_pitches(fused.musicxml), [TRUTH["treble"]])

    def test_audiveris_read_an_octave_high_is_corrected(self):
        """A clef-less staff lands an octave out; the constant is recovered from
        the notes both engines agree on, and applied to the ones only Audiveris
        read."""
        high = {"treble": [p + 12 for p in TRUTH["treble"]]}
        oem = {"treble": TRUTH["treble"][:4]}
        fused = self._fuse(high, oem)
        self.assertEqual(fused.stats["treble"]["octave_shift"], 12)
        self.assertEqual(_pitches(fused.musicxml), [TRUTH["treble"]])

    def test_audiveris_an_octave_low_is_corrected(self):
        low = {"treble": [p - 12 for p in TRUTH["treble"]]}
        oem = {"treble": TRUTH["treble"][:4]}
        fused = self._fuse(low, oem)
        self.assertEqual(fused.stats["treble"]["octave_shift"], -12)
        self.assertEqual(_pitches(fused.musicxml), [TRUTH["treble"]])

    def test_odd_disagreements_are_not_forced_into_an_octave(self):
        """A note-level error must not be 'corrected' into a wholesale shift."""
        aud = {"treble": [60, 62, 65, 65, 67, 69, 71, 72]}  # one note wrong
        fused = self._fuse(aud, TRUTH)
        self.assertEqual(fused.stats["treble"]["octave_shift"], 0)

    def test_grand_staff_keeps_both_hands(self):
        truth = {"treble": [72, 74, 76], "bass": [48, 50, 52]}
        fused = self._fuse(truth, {"treble": [72, 74], "bass": [48, 50]})
        parts = _pitches(fused.musicxml)
        self.assertEqual(len(parts), 2)
        self.assertIn(truth["treble"], parts)
        self.assertIn(truth["bass"], parts)

    def test_output_carries_the_expected_clefs(self):
        fused = self._fuse(TRUTH, TRUTH)
        sc = converter.parse(str(fused.musicxml))
        roles = [merge._role_of(p) for p in sc.parts]
        self.assertIn("treble", roles)


if __name__ == "__main__":
    unittest.main()