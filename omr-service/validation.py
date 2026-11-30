"""Structural validation of a transcription.

The premise of this module: we do not know the right pitches, but we do know the
*shape* of a correct answer. A piano system's staff roles are fixed by the
notation itself -- the top staff carries a treble clef and the lower staves carry
bass clefs -- so a transcription that reports no clef, or a treble clef on a bass
staff, is detectably wrong without ever looking at the ground truth.

Nothing here patches pitches. A system that fails is re-transcribed from a
different render; a constant semitone offset fitted against a reference score is
exactly the kind of guess that silently breaks on the next piece of music.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

from music21 import clef as m21clef
from music21 import converter, key as m21key


# music21 Clef subclass -> the staff role it represents.
#
# Deliberately narrow. Anything outside this table is treated as unrecognised for
# the job, because a clef that merely *looks* bass-ish reads the wrong pitches:
# FBaritoneClef puts F3 on the middle line where BassClef puts it on the fourth,
# so accepting it as "a bass clef" would wave through an octave error -- which is
# exactly the failure this module exists to catch. Narrow validation cannot lose
# us a correct answer: a rejected variant is simply re-transcribed, and if every
# variant is rejected we still keep the least-bad one.
_CLEF_ROLES = {
    "TrebleClef": "treble",
    "Treble8vbClef": "treble",
    "BassClef": "bass",
}

# Clefs that transpose the written staff. They are legitimate but they mean the
# part is not a plain grand staff, so they are reported rather than accepted.
_TRANSPOSING = {"Treble8vaClef", "Treble8vbClef", "Treble15maClef",
                "Bass8vaClef", "Bass8vbClef", "CSharpClef"}

# Clefs that transpose the written staff. They are legitimate but they mean the
# part is not a plain grand staff, so they are reported rather than accepted.
_TRANSPOSING = {"Treble8vaClef", "Treble8vbClef", "Treble15maClef",
                "Bass8vaClef", "Bass8vbClef"}

# Role expected for each staff of a system, top staff first.
def expected_roles(n_staves: int) -> list[str]:
    return ["treble"] + ["bass"] * max(0, n_staves - 1)


@dataclass
class StaffReport:
    index: int
    expected_role: str
    clef_name: str | None
    clef_role: str | None
    key_fifths: int | None
    notes: int
    problems: list[str] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not self.problems


@dataclass
class SystemReport:
    index: int
    image: Path
    staffs: list[StaffReport]
    parts: int
    fatal: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)

    @property
    def score(self) -> int:
        """Lower is better; 0 means structurally sound."""
        return len(self.fatal) * 10 + len(self.warnings)

    @property
    def ok(self) -> bool:
        return not self.fatal

    def summary(self) -> str:
        bits = []
        for s in self.staffs:
            clef = s.clef_name or "NONE"
            mark = "" if s.ok else "!"
            bits.append(f"s{s.index}:{s.expected_role}/{clef}"
                        f"{'' if s.key_fifths is None else f'/k{s.key_fifths}'}"
                        f"/n{s.notes}{mark}")
        head = "ok  " if self.ok else "FAIL"
        return f"[{head}] sys{self.index} parts={self.parts} " + " ".join(bits)


def _clefs_in(blob: str) -> list[tuple[int | None, str]]:
    """``(staff_number_or_None, clef_name)`` for every ``<clef>`` in ``blob``.

    The staff number comes from the clef's own ``number`` attribute. It matters:
    Oemer writes a piano grand staff as a *single* MusicXML part holding two
    staves, distinguished only by ``<clef number="1">`` / ``<clef number="2">``,
    while music21 parses that same file back out as two parts. Keying clefs by
    staff number is what keeps the two views lined up.
    """
    sign_to_name = {("G", "2"): "TrebleClef", ("G", "1"): "FrenchClef",
                    ("F", "4"): "BassClef", ("F", "3"): "FBaritoneClef",
                    ("C", "3"): "AltoClef", ("C", "4"): "TenorClef",
                    ("G", "8"): "Treble8vaClef", ("G", "15"): "Treble15maClef",
                    ("F", "5"): "SubBassClef", ("percussion", ""): "PercussionClef"}
    found: list[tuple[int | None, str]] = []
    for attrs, inner in re.findall(r"<clef([^>]*)/?>(?:(.*?)</clef>)?", blob, re.S):
        tag = inner or attrs
        sign = re.search(r"<sign>(.*?)</sign>", tag)
        if not sign:
            continue
        line = re.search(r"<line>(.*?)</line>", tag)
        octave_change = re.search(r"<clef-octave-change>(.*?)</clef-octave-change>", tag)
        s = sign.group(1).strip()
        ln = line.group(1).strip() if line else ""
        oc = octave_change.group(1).strip() if octave_change else "0"
        base = sign_to_name.get((s, ln)) or sign_to_name.get((s, ""), "UnknownClef")
        if oc not in ("", "0"):
            base = base.replace("Clef", "8vbClef" if oc == "-1" else "8vaClef")
        staff_no = re.search(r'number\s*=\s*"?(\d+)', attrs)
        found.append((int(staff_no.group(1)) if staff_no else None, base))
    return found


def _clef_names_in(blob: str) -> list[str]:
    return [name for _, name in _clefs_in(blob)]


def _clefs_per_part(mxl: Path) -> list[list[str]]:
    """Clefs for each <part>, in order.

    Splitting by part rather than pooling every clef in the file is what keeps a
    clef-less staff honest: pooled clefs would let staff 1 inherit the clef that
    belongs to staff 0.
    """
    import zipfile

    # Accept a str as well as a Path. A caller who passes the wrong type used to
    # get [] back, because the broad except below swallowed the AttributeError --
    # which reads as "this transcription has no clefs" and silently fails a
    # perfectly good score. Failing loudly is the only safe behaviour here.
    mxl = Path(mxl)

    try:
        if zipfile.is_zipfile(mxl):
            with zipfile.ZipFile(mxl) as zf:
                entries = {n: zf.read(n) for n in zf.namelist()
                           if n.endswith((".xml", ".musicxml"))}
                if not entries:
                    return []
                # Resolve the real root file via META-INF/container.xml; picking
                # the alphabetically first entry lands on the container, which has
                # no musical content at all.
                blob = b""
                container = next((v for k, v in entries.items()
                                  if k.endswith("container.xml")), None)
                if container:
                    target = re.search(r'full-path\s*=\s*"([^"]+)"',
                                       container.decode("utf-8", "replace"))
                    if target:
                        want = target.group(1).lstrip("/")
                        blob = entries.get(want) or entries.get(want.split("/")[-1]) or b""
                if not blob:
                    # otherwise the score is the largest part in the archive
                    blob = max(entries.values(), key=len)
                blob = blob.decode("utf-8", "replace")
        else:
            blob = mxl.read_text(errors="replace")
    except Exception:
        return []

    # `<part-list>` also starts with "<part", so match the id attribute: a bare
    # \b boundary matches "<part-list>" too and shreds the document.
    chunks = re.split(r"<part\s+id\s*=\s*\"[^\"]*\"[^>]*>", blob)[1:]
    if not chunks:
        # Some writers omit <part> wrappers around the whole score body.
        return [_expand_staves(_clefs_in(blob), _declared_staves(blob))]

    staves: list[list[str]] = []
    for chunk in chunks:
        staves.extend(_expand_staves(_clefs_in(chunk), _declared_staves(chunk)))
    return staves


def _declared_staves(chunk: str) -> int:
    """Staff count a part claims via <staves>, so empty slots can be preserved."""
    counts = [int(n) for n in re.findall(r"<staves>\s*(\d+)\s*</staves>", chunk)]
    return max(counts) if counts else 0


def _expand_staves(clefs: list[tuple[int | None, str]],
                   declared_staves: int = 0) -> list[list[str]]:
    """Turn one part's clefs into one entry per staff it contains.

    A part carrying several numbered staves (a piano grand staff) becomes several
    entries, ordered by staff number. Without this a two-staff part looks like a
    single staff whose clef is whichever came last -- which read "BassClef on a
    treble staff" and "no clef detected" on a page Oemer had in fact read
    perfectly, pushing a correct transcription onto the Audiveris fallback.

    Slots are positional. If one staff's clef is missing it has to stay missing,
    otherwise the clef below it slides up and the report blames the wrong staff:
    a grand staff with the treble clef deleted must say "staff 0 has no clef",
    not "staff 0 has a bass clef".
    """
    numbered: dict[int, list[str]] = {}
    unnumbered: list[str] = []
    for staff_no, name in clefs:
        if staff_no is None:
            unnumbered.append(name)
        else:
            numbered.setdefault(staff_no, []).append(name)
    if not numbered:
        return [unnumbered]
    span = max(max(numbered), declared_staves, 1)
    out = [numbered.get(i, []) for i in range(1, span + 1)]
    if unnumbered:
        out.append(unnumbered)
    return out


def _last_key_fifths(part) -> int | None:
    keys = list(part.flatten().getElementsByClass(m21key.KeySignature))
    if not keys:
        return None
    try:
        return int(keys[-1].sharps)
    except Exception:
        return None


def validate_system(mxl: Path, index: int, image: Path, n_staves: int) -> SystemReport:
    """Check one system's transcription against the notation it came from."""
    score = converter.parse(str(mxl))
    parts = list(score.parts)
    report = SystemReport(index=index, image=image, staffs=[], parts=len(parts))

    if len(parts) != n_staves:
        # Not fatal on its own -- a system can legitimately come back merged --
        # but it invalidates the staff-by-staff clef comparison below.
        report.warnings.append(f"expected {n_staves} part(s), got {len(parts)}")

    per_part = _clefs_per_part(mxl)
    roles = expected_roles(n_staves)
    for i in range(min(len(parts), n_staves)):
        role = roles[i]
        staff_clefs = per_part[i] if i < len(per_part) else []
        clef_name = staff_clefs[-1] if staff_clefs else None
        clef_role = _CLEF_ROLES.get(clef_name or "")
        notes = len(list(parts[i].flatten().notes))
        staff = StaffReport(index=i, expected_role=role, clef_name=clef_name,
                            clef_role=clef_role,
                            key_fifths=_last_key_fifths(parts[i]), notes=notes)
        if clef_name is None:
            staff.problems.append("no clef detected")
        elif clef_role is None:
            staff.problems.append(f"unrecognised clef {clef_name}")
        elif clef_role != role:
            staff.problems.append(f"{clef_name} on a {role} staff")
        if notes == 0:
            staff.problems.append("no notes")
        report.staffs.append(staff)

    for staff in report.staffs:
        for problem in staff.problems:
            report.fatal.append(f"staff {staff.index}: {problem}")
        if staff.clef_name in _TRANSPOSING:
            report.warnings.append(f"staff {staff.index}: transposing clef "
                                   f"{staff.clef_name}")

    if report.staffs and all(s.key_fifths is None for s in report.staffs):
        report.warnings.append("no key signature on any staff")
    return report


def validate_page(mxl_paths: list[Path], images: list[Path],
                  staves_per_image: list[int]) -> list[SystemReport]:
    return [validate_system(mxl, i, images[i], staves_per_image[i])
            for i, mxl in enumerate(mxl_paths)]