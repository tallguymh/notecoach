import tempfile
import unittest
from pathlib import Path

from music21 import clef as m21clef
from music21 import converter, key as m21key, note, stream

import validation


CLEFS = {
    "TrebleClef": m21clef.TrebleClef,
    "Treble8vbClef": m21clef.Treble8vbClef,
    "Treble8vaClef": m21clef.Treble8vaClef,
    "BassClef": m21clef.BassClef,
    "FBaritoneClef": m21clef.FBaritoneClef,
    "AltoClef": m21clef.AltoClef,
}


def _part(clef_name: str | None, fifths: int | None, n_notes: int = 4) -> stream.Part:
    p = stream.Part()
    if clef_name is not None:
        p.append(CLEFS[clef_name]())
    if fifths is not None:
        p.append(m21key.KeySignature(fifths))
    for i in range(n_notes):
        p.append(note.Note("C4", quarterLength=1.0))
    return p


def _score(top: str | None, bottom: str | None, fifths: int | None = 3) -> stream.Score:
    s = stream.Score()
    s.append(_part(top, fifths))
    s.append(_part(bottom, fifths))
    return s


def _raw_mxl(clefs: list[str | None], fifths: int | None = 3) -> Path:
    """Build MusicXML by hand so a staff can genuinely have no <clef>.

    music21 substitutes a treble clef whenever a part carries notes without one,
    so writing a clef-less part through music21 does not produce a clef-less
    file -- the case this test needs to cover.
    """
    d = Path(tempfile.mkdtemp())
    path = d / "s.musicxml"
    parts = []
    for i, clef_name in enumerate(clefs):
        clef_xml = ""
        if clef_name is not None:
            sign, line = clef_name
            clef_xml = f"<clef><sign>{sign}</sign><line>{line}</line></clef>"
        key_xml = f"<key><fifths>{fifths}</fifths></key>" if fifths is not None else ""
        notes = "".join("<note><pitch><step>C</step><octave>4</octave></pitch>"
                        "<duration>1</duration><type>quarter</type></note>"
                        for _ in range(2))
        parts.append(
            f'<part id="P{i}"><measure number="1"><attributes><divisions>1</divisions>'
            f"{key_xml}{clef_xml}</attributes>{notes}</measure></part>")
    part_list = "".join(f'<score-part id="P{i}"><part-name>p</part-name></score-part>'
                        for i in range(len(clefs)))
    path.write_text(
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<score-partwise version="3.1">\n'
        f"<part-list>{part_list}</part-list>\n" + "\n".join(parts) +
        "\n</score-partwise>\n")
    return path


class ValidateSystemTest(unittest.TestCase):
    def _validate(self, score, n_staves=2):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "s.mxl"
            score.write("musicxml", fp=str(path))
            return validation.validate_system(path, 0, Path("img.png"), n_staves)

    def _validate_raw(self, clefs, n_staves=2):
        return validation.validate_system(_raw_mxl(clefs), 0, Path("img.png"), n_staves)

    def test_correct_grand_staff_passes(self):
        report = self._validate(_score("TrebleClef", "BassClef"))
        self.assertTrue(report.ok, report.fatal)
        self.assertEqual(report.score, 0)
        self.assertEqual([s.expected_role for s in report.staffs],
                         ["treble", "bass"])
        self.assertEqual([s.key_fifths for s in report.staffs], [3, 3])

    def test_missing_clef_is_fatal(self):
        report = self._validate_raw([("G", "2"), None])
        self.assertFalse(report.ok)
        self.assertTrue(any("no clef" in f for f in report.fatal), report.fatal)

    def test_missing_clef_is_read_from_the_file_not_inferred(self):
        """A clef-less treble staff must not look correct just because the
        default assumption happens to be treble."""
        report = self._validate_raw([None, ("F", "4")])
        self.assertFalse(report.ok)
        self.assertTrue(any("no clef" in f for f in report.fatal), report.fatal)

    def test_archives_are_read_from_container_rootfile(self):
        """A zipped score must not be read from META-INF/container.xml."""
        import zipfile
        raw = _raw_mxl([("G", "2"), ("F", "4")])
        zipped = raw.with_suffix(".mxl")
        with zipfile.ZipFile(zipped, "w") as zf:
            zf.writestr("META-INF/container.xml",
                        '<?xml version="1.0"?><container><rootfiles>'
                        '<rootfile full-path="s.musicxml"/></rootfiles></container>')
            zf.write(raw, "s.musicxml")
        report = validation.validate_system(zipped, 0, Path("i.png"), 2)
        self.assertTrue(report.ok, report.fatal)

    def test_treble_clef_on_a_bass_staff_is_fatal(self):
        report = self._validate(_score("TrebleClef", "TrebleClef"))
        self.assertFalse(report.ok)
        self.assertTrue(any("bass staff" in f for f in report.fatal), report.fatal)

    def test_baritone_clef_is_not_accepted_as_bass(self):
        """FBaritoneClef looks bass-ish but reads an octave out, so it must not
        pass validation just because it is in the bass family."""
        report = self._validate(_score("TrebleClef", "FBaritoneClef"))
        self.assertFalse(report.ok)
        self.assertTrue(any("FBaritoneClef" in f for f in report.fatal), report.fatal)

    def test_unexpected_clef_type_is_rejected(self):
        report = self._validate(_score("AltoClef", "BassClef"))
        self.assertFalse(report.ok)

    def test_missing_notes_is_fatal(self):
        score = stream.Score()
        score.append(_part("TrebleClef", 3, n_notes=4))
        score.append(_part("BassClef", 3, n_notes=0))
        report = self._validate(score)
        self.assertFalse(report.ok)
        self.assertTrue(any("no notes" in f for f in report.fatal), report.fatal)

    def test_transposing_clef_is_a_warning_not_a_failure(self):
        report = self._validate(_score("Treble8vbClef", "BassClef"))
        self.assertTrue(report.ok, report.fatal)
        self.assertTrue(report.warnings)

    def test_no_key_signature_anywhere_is_a_warning(self):
        report = self._validate(_score("TrebleClef", "BassClef", fifths=None))
        self.assertTrue(report.ok, report.fatal)
        self.assertTrue(any("no key signature" in w for w in report.warnings))

    def test_part_count_mismatch_is_a_warning(self):
        report = self._validate(_score("TrebleClef", "BassClef"), n_staves=3)
        self.assertTrue(any("expected 3 part" in w for w in report.warnings))

    def test_summary_labels_the_system_not_the_last_staff(self):
        """Regression: the summary once printed the leaked staff loop variable,
        so every system reported itself as sys1."""
        report = self._validate(_score("TrebleClef", "BassClef"))
        self.assertIn("sys0", report.summary())
        report.index = 7
        self.assertIn("sys7", report.summary())
        self.assertNotIn("sys1", report.summary())

    def test_score_ranks_a_worse_reading_higher(self):
        clean = self._validate(_score("TrebleClef", "BassClef"))
        broken = self._validate(_score("TrebleClef", "TrebleClef"))
        self.assertLess(clean.score, broken.score)


class ExpectedRolesTest(unittest.TestCase):
    def test_roles(self):
        self.assertEqual(validation.expected_roles(1), ["treble"])
        self.assertEqual(validation.expected_roles(2), ["treble", "bass"])
        self.assertEqual(validation.expected_roles(4),
                         ["treble", "bass", "bass", "bass"])


class MultiStaffPartTest(unittest.TestCase):
    """Oemer packs a piano grand staff into ONE <part> with numbered staves.

    music21 parses that file back as two parts, so validation has to expand the
    part by staff number. When it did not, a page Oemer had read perfectly --
    treble on staff 1, bass on staff 2 -- was reported as "BassClef on a treble
    staff" plus "no clef detected", rejected, and pushed onto the Audiveris
    fallback at roughly half the accuracy.
    """

    ONE_PART_TWO_STAVES = """<?xml version="1.0" encoding="UTF-8"?>
<score-partwise version="3.1">
  <part-list>
    <score-part id="P1"><part-name>Piano</part-name></score-part>
  </part-list>
  <part id="P1">
    <measure number="1">
      <attributes>
        <divisions>1</divisions>
        <key><fifths>3</fifths></key>
        <clef number="1"><sign>G</sign><line>2</line></clef>
        <clef number="2"><sign>F</sign><line>4</line></clef>
      </attributes>
    </measure>
    <measure number="2">
      <note><pitch><step>E</step><octave>5</octave></pitch><duration>1</duration></note>
      <note><pitch><step>A</step><octave>2</octave></pitch><duration>1</duration></note>
    </measure>
  </part>
</score-partwise>
"""

    def _write(self, tmpdir, body):
        path = Path(tmpdir) / "one_part.musicxml"
        path.write_text(body)
        return path

    def test_numbered_staves_become_separate_entries(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, self.ONE_PART_TWO_STAVES)
            self.assertEqual(validation._clefs_per_part(path),
                             [["TrebleClef"], ["BassClef"]])

    def test_a_correct_grand_staff_passes_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, self.ONE_PART_TWO_STAVES)
            report = validation.validate_system(path, 0, "/nonexistent.png", 2)
            self.assertTrue(report.ok, msg=f"fatal={report.fatal} "
                                           f"warnings={report.warnings}")

    def test_upper_staff_missing_its_clef_is_still_caught(self):
        body = self.ONE_PART_TWO_STAVES.replace(
            '<clef number="1"><sign>G</sign><line>2</line></clef>', "")
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, body)
            report = validation.validate_system(path, 0, "/nonexistent.png", 2)
            self.assertFalse(report.ok)
            self.assertTrue(any("no clef" in p for p in report.fatal), report.fatal)

    def test_single_staff_part_is_unaffected(self):
        body = """<?xml version="1.0" encoding="UTF-8"?>
<score-partwise version="3.1"><part-list>
<score-part id="P1"><part-name>Piano</part-name></score-part></part-list>
<part id="P1"><measure number="1"><attributes><divisions>1</divisions>
<key><fifths>0</fifths></key>
<clef><sign>G</sign><line>2</line></clef></attributes></measure>
<measure number="2">
<note><pitch><step>C</step><octave>5</octave></pitch><duration>4</duration></note>
</measure></part></score-partwise>
"""
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(tmp, body)
            self.assertEqual(validation._clefs_per_part(path), [["TrebleClef"]])
            report = validation.validate_system(path, 0, "/nonexistent.png", 1)
            self.assertTrue(report.ok, msg=f"fatal={report.fatal}")


if __name__ == "__main__":
    unittest.main()