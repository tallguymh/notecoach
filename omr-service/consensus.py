"""Confirm Oemer notes against a second, independent read of the same page.

DISABLED BY DEFAULT. Kept with its tests, but ``NOTECOACH_OMR_CONFIRM_UPSCALE``
defaults to 0 because it measurably regresses. See the "Known open issue" note in
the top-level README before enabling anything here.

Why the idea looked right
-------------------------
Measured against true page-1 ground truth (256 noteheads, bars 1-16 of the
River Flows in You score):

    single read at 1.0x    278 read   97.7% recall   89.9% ordered
    single read at 1.5x    275 read   98.4% recall   91.6% ordered
    single read at 2.0x    273 read   98.0% recall   91.9% ordered
    confirmed 1.5x + 2.0x 268 read   97.7% recall   93.3% ordered   <- offline

Oemer's dominant residual error is not missed notes, it is the ~25 extra
noteheads it reports per page. Reading the same page at two resolutions makes
those extras fall out unevenly, so anything only one resolution saw is suspect.

This is deliberately *not* the fusion that `merge.py` attempted. That one unioned
two different engines whose timelines did not agree, which manufactured events at
times no instrument ever played and drove ordered accuracy down to 61.8%. Here
both reads describe the same page, so alignment is meaningful, and the operation
is an intersection: notes can only be removed, never invented.

Why it is off
-------------
The offline gain does not survive the real path:

    primary Oemer @1.5x     275 read   98.4% recall   91.6% ordered
    after confirm()         286 read   98.4% recall   88.1% ordered

The note count went *up*, which an intersection cannot do, so the
``deepcopy`` -> ``score.write(musicxml)`` round-trip this module performs is
inflating noteheads, and whatever the filter drops costs more ordering than the
spurious notes it removes. The unit tests pass because they count note *objects*
in memory and never round-trip through a file; the inflation only appears once
music21 has written and re-read the score.

Before re-enabling this, round-trip the score through
``write("musicxml") -> parse`` in a test and assert the note count is unchanged.
That single assertion would have caught the regression.
"""

from __future__ import annotations

import copy


def lcs_aligned_indices(a: list[int], b: list[int]) -> set[int]:
    """Indices of ``a`` that participate in a longest common subsequence with ``b``.

    A real LCS is required rather than ``difflib``: matching blocks are
    contiguous, so a sequence that interleaves two voices undercounts a correct
    reading in both directions and cannot distinguish them.
    """
    n, m = len(a), len(b)
    if n == 0 or m == 0:
        return set()
    dp = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n - 1, -1, -1):
        row, nxt = dp[i], dp[i + 1]
        ai = a[i]
        for j in range(m - 1, -1, -1):
            row[j] = nxt[j + 1] + 1 if ai == b[j] else max(nxt[j], row[j + 1])
    keep: set[int] = set()
    i = j = 0
    while i < n and j < m:
        if a[i] == b[j]:
            keep.add(i)
            i += 1
            j += 1
        elif dp[i + 1][j] >= dp[i][j + 1]:
            i += 1
        else:
            j += 1
    return keep


def _pitch_entries(part) -> tuple[list[int], list[int]]:
    """Pitches in scorer order plus, for each, the note object it came from.

    Mirrors ``bench_omr.accuracy.part_pitches`` exactly: a chord contributes one
    entry per pitch, and entries are ordered by onset then pitch. Matching that
    ordering is what lets an aligned index be traced back to a note to remove.
    """
    entries: list[tuple[float, int, object]] = []
    for note in part.flatten().notes:
        if not note.pitches:
            continue
        offset = float(note.getOffsetInHierarchy(part))
        for pitch in note.pitches:
            entries.append((offset, pitch.midi, note))
    entries.sort(key=lambda e: (e[0], e[1]))
    return [e[1] for e in entries], [id(e[2]) for e in entries]


def confirm(score, other):
    """Return a copy of ``score`` keeping only notes ``other`` also read.

    ``other`` is an independent transcription of the same page. If it contains no
    notes at all there is nothing to confirm against, so ``score`` is returned
    unchanged rather than silently emptied.
    """
    from music21 import stream

    if other is None or len(other.parts) != len(score.parts):
        return score

    out = copy.deepcopy(score)
    for index, part in enumerate(out.parts):
        pitches, owners = _pitch_entries(part)
        ref_pitches, _ = _pitch_entries(other.parts[index])
        if not ref_pitches:
            continue
        confirmed_entries = lcs_aligned_indices(pitches, ref_pitches)

        # A note survives only if every one of its pitches was confirmed; a
        # half-confirmed chord is a chord the two reads disagree about.
        survivors: dict[int, bool] = {}
        for idx, owner in enumerate(owners):
            survivors.setdefault(owner, True)
            if idx not in confirmed_entries:
                survivors[owner] = False

        doomed = [n for n in part.flatten().notes
                  if n.pitches and not survivors.get(id(n), False)]
        for note in doomed:
            try:
                part.remove(note)
            except ValueError:  # already gone via a shared object
                continue
        if not list(part.flatten().notes):
            # never hand back a silenced staff: validation would reject the
            # score and we would lose an otherwise fine reading
            part.mergeAttributes(score.parts[index])
            out.parts[index] = copy.deepcopy(score.parts[index])
    return out


def confirmed_note_count(score, other) -> int:
    """Number of noteheads surviving confirmation; used by tests and logging."""
    total = 0
    for index, part in enumerate(score.parts):
        if index >= len(other.parts):
            continue
        pitches, owners = _pitch_entries(part)
        ref_pitches, _ = _pitch_entries(other.parts[index])
        if not ref_pitches:
            total += sum(1 for p in part.flatten().notes if p.pitches)
            continue
        keep = lcs_aligned_indices(pitches, ref_pitches)
        total += len({owners[i] for i in sorted(keep)})
    return total


__all__ = ["confirm", "confirmed_note_count", "lcs_aligned_indices", "stream"]