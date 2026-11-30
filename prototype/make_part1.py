"""Build chihiro_part1.mid: compact human-playable opening of chihiro.

The full fixture is a sparse 60s machine timeline (18-bar rest before the E
section) which is awkward as real practice sheet music. Part 1 keeps chords
0..13  (opening through the E/G# chord) but re-times them with no rests:
every inter-chord gap is capped at a comfortable ~1.5s, so it plays straight
through. Used as the reference for the recorded validation pass.
"""

from __future__ import annotations

import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import synth

MAX_GAP = 1.5
LAST_CHORD = 13  # events_from_midi index of the E/G# chord (B2 E3 G#3 E4)


def main() -> None:
    ref = synth.events_from_midi(os.path.join("fixtures", "chihiro.mid"))
    seg = ref[:LAST_CHORD + 1]
    base = seg[0].time
    t = base
    out: list[synth.RefEvent] = []
    for i, e in enumerate(seg):
        if i and (e.time - prev_t) <= MAX_GAP:
            t += (e.time - prev_t)
        else:
            t += MAX_GAP
        t = round(t, 3)
        dur = float(np.clip(e.duration, 0.4, (MAX_GAP if i < len(seg) - 1 else 2.2)))
        out.append(synth.RefEvent(t, set(e.pitches), dur))
        prev_t = e.time
    print(f"sliced {len(seg)} chords, {out[-1].time - out[0].time:.1f}s total "
          f"(last chord: {sorted(out[-1].pitches)})")
    synth.write_midi(os.path.join("fixtures", "chihiro_part1.mid"), out)


if __name__ == "__main__":
    main()