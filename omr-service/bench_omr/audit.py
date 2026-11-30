"""Explain why a piano page read badly: clef and key inference per staff.

Bass errors in the River Flows in You page traced back to Audiveris emitting
*no clef and no key signature* for some staves. Without a clef it also gets the
register wrong, and without a key signature it writes C and F naturals into a
piece that only ever uses C#, D, E, F#, G#, A and B -- which is how a 62.6%
bass score looks like a key-detection problem when it is really a clef problem.

Audiveris does not report this as an error, so nothing else surfaces it. Run:

    python -m bench_omr.audit path/to/aud_out

`score_page` in accuracy.py tells you how wrong a result is; this tells you why.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from music21 import converter

# A major and D major share a pitch-class set, so "outside the key" below means
# "a pitch class the piece never uses" and holds for either spelling.
MAJOR_PITCH_CLASSES = frozenset({1, 2, 4, 6, 8, 9, 11})
PITCH_NAMES = {0: "C", 1: "C#", 2: "D", 3: "Eb", 4: "E", 5: "F",
               6: "F#", 7: "G", 8: "G#", 9: "A", 10: "Bb", 11: "B"}


def part_pitch_classes(part) -> list[int]:
    """Pitch classes of a part, unwrapping chords so `Chord` never breaks this."""
    classes: list[int] = []
    for note in part.flatten().notes:
        pitches = getattr(note, "pitches", None)
        if pitches is None:
            pitches = [note.pitch]
        classes.extend(p.pitchClass for p in pitches)
    return classes


def _first(element, kind):
    found = element.recurse().getElementsByClass(kind)
    return found[0] if found else None


def audit_mxl(path: Path) -> list[dict]:
    """One row per part: clef, key signature, and pitches outside the key."""
    score = converter.parse(str(path))
    rows = []
    for index, part in enumerate(score.parts):
        clef = _first(part, "Clef")
        key = _first(part, "KeySignature")
        classes = part_pitch_classes(part)
        outside = [c for c in classes if c not in MAJOR_PITCH_CLASSES]
        names: dict[str, int] = {}
        for pitch_class in outside:
            names[PITCH_NAMES[pitch_class]] = names.get(PITCH_NAMES[pitch_class], 0) + 1
        rows.append({
            "part": index,
            "clef": clef.__class__.__name__ if clef is not None else None,
            "sharps": key.sharps if key is not None else None,
            "notes": len(classes),
            "outside_key": len(outside),
            "outside_names": names,
        })
    return rows


def report(out_dir: Path) -> tuple[int, int]:
    """Print the audit; return (clefs found, staves expected)."""
    found = expected = 0
    for path in sorted(out_dir.glob("*.mxl")):
        rows = audit_mxl(path)
        print(f"\n{path.name}  parts={len(rows)}")
        for row in rows:
            expected += 1
            ok = row["clef"] is not None
            found += ok
            key = f"fifths {row['sharps']}" if row["sharps"] is not None else "NO KEY"
            outside = row["outside_names"] or "-"
            print(f"  part{row['part']}  clef={row['clef'] or 'NONE':14} key={key:12} "
                  f"notes={row['notes']:3} outside_key={row['outside_key']:3} {outside}")
    return found, expected


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out_dir", type=Path, help="directory of .mxl files")
    args = parser.parse_args(argv)
    if not args.out_dir.is_dir():
        print(f"no such directory: {args.out_dir}", file=sys.stderr)
        return 2
    found, expected = report(args.out_dir)
    print(f"\nclef detected on {found}/{expected} staves")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())