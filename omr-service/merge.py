"""Fuse two engines' readings of the same page. REJECTED -- do not wire this up.

Kept only so the negative result is not re-derived from scratch, and because
``tests/test_merge.py`` still pins its behaviour. It is not imported by
``server.py`` and is not copied into the production image.

Why it failed
-------------
The premise above turned out to be wrong on both counts. Measured against true
page-1 ground truth (256 noteheads, bars 1-16):

              read   recall   ordered
    Oemer      275    98.4%     91.6%
    Audiveris  201    52.0%     66.2%
    fused      330     ---      61.8%

Oemer does *not* systematically drop notes on real input -- that conclusion came
from synthetic fixtures whose rasteriser was not reproducible. Its residual error
is ~25 spurious noteheads per page, which is a precision problem, not a recall
problem, so there was nothing for Audiveris to supply.

Worse, the two engines' timelines do not agree, so the union step manufactured
events at times no instrument ever played. On the fixtures only 28/48 notes could
even be aligned, and the derived octave correction was 0 everywhere: Audiveris's
clef failures vary by system rather than by staff, so there is no constant to
recover.

See ``consensus.py`` for the approach that did work: intersect two reads *of the
same engine* instead of unioning two engines, which can only remove notes.
"""

from __future__ import annotations

import copy
from dataclasses import dataclass
from pathlib import Path

from music21 import clef as m21clef
from music21 import converter, note as m21note, pitch as m21pitch, stream

# How far apart two notes may sit in time and still be "the same note", in
# quarter lengths. Both engines quantise to the notated rhythm, so this only has
# to absorb small rounding differences in how each writes its offsets.
TIME_TOLERANCE = 0.2

# The only systematic disagreement worth correcting wholesale. A staff read
# without its clef differs by an octave; anything else is a note-level error
# that a constant cannot fix, so we leave it alone.
OCTAVES = (12, -12)


@dataclass
class Fused:
    musicxml: Path
    stats: dict


def _role_of(part) -> str | None:
    names = list(part.recurse().getElementsByClass(m21clef.Clef))
    if not names:
        return None
    name = names[-1].__class__.__name__
    if name in ("TrebleClef", "Treble8vbClef"):
        return "treble"
    if name == "BassClef":
        return "bass"
    return None


def _parts_by_role(path: Path) -> dict[str, stream.Part]:
    score = converter.parse(str(path))
    out: dict[str, stream.Part] = {}
    for part in score.parts:
        role = _role_of(part)
        if role and role not in out:
            out[role] = part
    return out


def _events(part) -> list[tuple[float, int]]:
    """(offset, midi) for a part, ordered by time."""
    evs = []
    for n in part.recurse().notes:
        if not n.pitches:
            continue
        evs.append((float(n.offset), max(p.midi for p in n.pitches)))
    evs.sort(key=lambda e: e[0])
    return evs


def _match(aud: list[tuple[float, int]],
           oem: list[tuple[float, int]]) -> tuple[list[tuple[int, int]], set[int]]:
    """Pair up notes that are the same musical event in both readings."""
    pairs: list[tuple[int, int]] = []
    taken: set[int] = set()
    for i, (ta, _) in enumerate(aud):
        best = None
        for j, (to, _) in enumerate(oem):
            if j in taken:
                continue
            d = abs(to - ta)
            if d <= TIME_TOLERANCE and (best is None or d < abs(oem[best][0] - ta)):
                best = j
        if best is not None:
            taken.add(best)
            pairs.append((i, best))
    return pairs, taken


def octave_shift(pairs: list[tuple[int, int]],
                 aud: list[tuple[float, int]],
                 oem: list[tuple[float, int]]) -> int:
    """The constant octave Audiveris is off by, or 0 if it is not off.

    Derived from the notes both engines agree on, so it reflects this page rather
    than an assumption carried over from another one.
    """
    if not pairs:
        return 0
    diffs = [aud[i][1] - oem[j][1] for i, j in pairs]
    for oct in OCTAVES:
        if sum(1 for d in diffs if d == oct) > 0.6 * len(diffs):
            return oct
    return 0


def _fuse_role(aud_part, oem_part) -> tuple[list[tuple[float, int]], dict]:
    aud = _events(aud_part)
    oem = _events(oem_part)
    pairs, matched_oem = _match(aud, oem)
    shift = octave_shift(pairs, aud, oem)

    fused: list[tuple[float, int]] = []
    for t, p in oem:
        fused.append((t, p))
    for i, (t, p) in enumerate(aud):
        if i in {a for a, _ in pairs}:
            continue
        fused.append((t, p - shift))
    fused.sort(key=lambda e: e[0])

    stats = {
        "audiveris_notes": len(aud),
        "oemer_notes": len(oem),
        "agreed": len(pairs),
        "octave_shift": shift,
        "fused_notes": len(fused),
        "notes_only_audiveris": len(aud) - len(pairs),
        "notes_only_oemer": len(oem) - len(pairs),
    }
    return fused, stats


def fuse(audiveris_mxl: Path, oemer_mxl: Path, out_dir: Path) -> Fused:
    """Merge the two readings into one score and write it as MusicXML."""
    out_dir.mkdir(parents=True, exist_ok=True)
    aud_parts = _parts_by_role(audiveris_mxl)
    oem_parts = _parts_by_role(oemer_mxl)

    roles = [r for r in ("treble", "bass") if r in aud_parts or r in oem_parts]
    score = stream.Score()
    all_stats: dict = {}
    for role in roles:
        aud_part = aud_parts.get(role)
        oem_part = oem_parts.get(role)
        if aud_part is not None and oem_part is not None:
            fused, stats = _fuse_role(aud_part, oem_part)
        elif oem_part is not None:
            fused, stats = _events(oem_part), {"source": "oemer_only"}
        else:
            fused, stats = _events(aud_part), {"source": "audiveris_only"}
        all_stats[role] = stats

        part = stream.Part(id=role)
        part.append(m21clef.TrebleClef() if role == "treble" else m21clef.BassClef())
        for t, p in fused:
            n = m21note.Note(pitch=m21pitch.Pitch(midi=p))
            n.quarterLength = 1.0
            part.insert(t, n)
        score.insert(0, part)

    path = out_dir / "fused.musicxml"
    score.write("musicxml", fp=str(path))
    return Fused(musicxml=path, stats=all_stats)