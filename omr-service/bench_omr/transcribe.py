from __future__ import annotations

import subprocess
import sys
from pathlib import Path

from music21 import converter

OMR_RUNNER = Path(__file__).resolve().parents[1] / "oemer_runner.py"


def run_oemer(image: Path, out_dir: Path, timeout: int = 900, extra_args: list[str] | None = None) -> Path | None:
    out_dir.mkdir(parents=True, exist_ok=True)
    cmd = [sys.executable, str(OMR_RUNNER), str(image), "-o", str(out_dir)] + (extra_args or [])
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    cuts = sorted(out_dir.glob("*.musicxml"))
    if proc.returncode != 0 or not cuts:
        detail = proc.stderr[-1800:] if proc.stderr else "no musicxml produced"
        print(f"[omr] FAILED for {image.name}:\n{detail}", file=sys.stderr)
        return None
    return cuts[0]


def flatten_notes(musicxml: Path) -> list[tuple[float, int]]:
    """Flatten a score to (offset, midi) events, ordered by musical time.

    ``offset`` restarts at zero in every part, so parts must be placed in a
    common timeline before sorting -- otherwise Part 2's opening notes are
    treated as earlier than Part 1's, and the event sequence is scrambled.
    Offsets are also rebased per part so the first sounding event is at 0.0.
    """
    score = converter.parse(str(musicxml))
    events: list[tuple[float, int]] = []
    for part in score.parts:
        part_events: list[tuple[float, int]] = []
        for n in part.recurse().notes:
            part_events.append((float(n.offset), max(p.midi for p in n.pitches)))
        if not part_events:
            continue
        base = min(offset for offset, _ in part_events)
        # Rank parts by their first event so a part's internal order is kept
        # while multi-part timelines stay monotonic.
        events.extend((offset - base, midi) for offset, midi in part_events)
    # Stable sort keeps simultaneous notes in the order their parts were added.
    events.sort(key=lambda t: t[0])
    return events