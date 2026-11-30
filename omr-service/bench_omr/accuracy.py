"""Accuracy scoring against a reference recording.

The first attempt at this was wrong in a way that hid the bug it was meant to
find. Comparing a recognised sequence against a fixed-length window of the
reference only works for monophonic material: a piano reference interleaves
both hands at every onset, while Audiveris separates them into two parts, so a
correct treble line looks like a bad match against that window.

Two properties make this metric fair:

* **Subsequence, not alignment.** A part is matched as an ordered
  *subsequence* (a true LCS), so notes belonging to the other hand are skipped
  rather than counted as errors. ``difflib.SequenceMatcher`` cannot do this --
  it reports contiguous blocks, and so scores a separated treble line and an
  interleaved one identically badly.
* **Each part scored independently.** The hands sound together, not in
  sequence. Sequencing them against each other scored a correct bass part as
  zero.

Ordering is still enforced, which is what separates a correct two-part result
from the interleaved concatenation the grand-staff bug produced.
"""
from __future__ import annotations

import difflib
from dataclasses import dataclass, field
from pathlib import Path


def load_pitches(path: str | Path) -> list[int]:
    """All pitches of a MIDI file, onset-ordered, chords expanded.

    Ties in onset are ordered by pitch so the result is deterministic.
    """
    from music21 import converter, chord

    score = converter.parse(str(path))
    events: list[tuple[float, int]] = []
    for note in score.flatten().notes:
        if isinstance(note, chord.Chord):
            events += [(float(note.offset), p.midi) for p in note.pitches]
        elif note.pitch is not None:
            events.append((float(note.offset), note.pitch.midi))
    events.sort(key=lambda e: (e[0], e[1]))
    return [p for _, p in events]


def part_pitches(score, index: int) -> list[int]:
    """Onset-ordered pitches of one part of a parsed MusicXML score."""
    if index >= len(score.parts):
        return []
    part = score.parts[index]
    events: list[tuple[float, int]] = []
    for note in part.flatten().notes:
        offset = float(note.getOffsetInHierarchy(part))
        if hasattr(note, "pitches"):
            events += [(offset, p.midi) for p in note.pitches]
        elif note.pitch is not None:
            events.append((offset, note.pitch.midi))
    events.sort(key=lambda e: (e[0], e[1]))
    return [p for _, p in events]


@dataclass
class PartScore:
    notes: int = 0
    matched: int = 0
    # Reference index where the matched run begins. Diagnostic only.
    window_start: int = 0


@dataclass
class PageScore:
    parts: list[PartScore] = field(default_factory=list)
    reference_notes: int = 0

    @property
    def notes(self) -> int:
        return sum(p.notes for p in self.parts)

    @property
    def matched(self) -> int:
        return sum(p.matched for p in self.parts)

    @property
    def precision(self) -> float:
        """Fraction of our own notes that are correct and in order.

        This is the headline number. Recall against the reference is not
        meaningful here: a page holds a few measures of a whole piece, so most
        of the reference is correctly *absent* from the output.
        """
        return self.matched / self.notes if self.notes else 0.0

    def describe(self) -> str:
        parts = " ".join(
            f"p{i}:{p.matched}/{p.notes}@{p.window_start}" for i, p in enumerate(self.parts))
        return (f"parts={len(self.parts)} notes={self.notes} "
                f"matched={self.matched} precision={self.precision:.1%} | {parts}")


def lcs_match(part: list[int], reference: list[int]) -> tuple[int, int]:
    """Longest common subsequence length and where it starts in `reference`.

    A real LCS is required here. ``difflib.SequenceMatcher`` reports
    *contiguous* matching blocks, so against a reference that interleaves both
    hands it undercounts a correct single-hand line badly -- and it undercounts
    an interleaved one just as badly, so it cannot tell them apart at all. That
    is the exact distinction this metric has to make.
    """
    n, r = len(part), len(reference)
    if not n or not r:
        return 0, 0
    # Guard against pathological inputs; a page is far smaller than this.
    if n * r > 4_000_000:
        matched = sum(b.size for b in difflib.SequenceMatcher(
            a=reference, b=part, autojunk=False).get_matching_blocks())
        return matched, 0
    table = [[0] * (n + 1) for _ in range(r + 1)]
    for i in range(r - 1, -1, -1):
        row, nxt = table[i], table[i + 1]
        pitch = reference[i]
        for j in range(n - 1, -1, -1):
            row[j] = nxt[j + 1] + 1 if part[j] == pitch else max(nxt[j], row[j + 1])
    # table[i][j] is the LCS of the *suffixes* ref[i:], part[j:], so the answer is
    # table[0][0] and the path has to be walked forward from the top-left. The
    # matched length does not depend on the walk, but the reported position does:
    # walking backwards from (r, n) always reports len(reference).
    first = 0
    i = j = 0
    seen = False
    while i < r and j < n:
        if part[j] == reference[i]:
            if not seen:
                first = i
                seen = True
            i += 1
            j += 1
        elif table[i + 1][j] >= table[i][j + 1]:
            i += 1
        else:
            j += 1
    return table[0][0], (first if seen else 0)


def score_part(part: list[int], reference: list[int]) -> PartScore:
    """Best ordered match for one part against the whole reference.

    There is deliberately no "start after the previous part" cursor. An LCS is
    already a subsequence, so a reference note can never be matched twice and
    the cursor bought nothing against repeated material -- but it broke
    multi-part scores, because a piano's hands are simultaneous rather than
    sequential. Advancing past where the treble matched pushed the cursor past
    the end of the reference and scored a correct bass part as zero.
    """
    result = PartScore(notes=len(part))
    if not part:
        return result
    matched, first = lcs_match(part, reference)
    result.matched = matched
    result.window_start = first
    return result


def score_page(our_parts: list[list[int]], reference: list[int]) -> PageScore:
    """Score every part of a page against one reference.

    Parts are scored independently because they sound together: the treble and
    bass of one system occupy the same stretch of the piece, and each is a
    correct ordered subsequence of it once the other hand's notes are skipped.
    """
    page = PageScore(reference_notes=len(reference))
    for pitches in our_parts:
        page.parts.append(score_part(pitches, reference))
    return page


def multiset_recall(part: list[int], reference: list[int]) -> float:
    """Fraction of our pitches present in the reference, ignoring order.

    Separates 'read the wrong notes' from 'read the right notes in the wrong
    order'; the two failures need different fixes.
    """
    if not part:
        return 0.0
    pool = {}
    for pitch in reference:
        pool[pitch] = pool.get(pitch, 0) + 1
    hits = 0
    for pitch in part:
        if pool.get(pitch, 0) > 0:
            pool[pitch] -= 1
            hits += 1
    return hits / len(part)


def octave_shift(part: list[int], reference: list[int]) -> int | None:
    """The octave correction that would best fix `part`, or None.

    Returns the correction to add to our own pitches to bring them into the
    reference's register. Audiveris sometimes places a whole system an octave
    off -- measured here as every note on one system of c_scale landing exactly
    12 semitones away, with a perfect note count. A pure accuracy number hides
    that completely and makes a correct-looking 48/48 out of a 70% result, so
    the shift is reported separately: None means the reading is genuinely
    pitch-wrong, an integer means the notes are right and only the register is
    not.
    """
    if not part or not reference:
        return None
    # Compare against the unshifted reading as well. A shift is only worth
    # reporting if it actually beats leaving the pitches alone, otherwise every
    # correct reading looks octave-wrong.
    best, best_score = 0, multiset_recall(part, reference)
    for shift in (-24, -12, 12, 24):
        # multiset_recall consumes reference occurrences, so a pitch that exists
        # in both hands cannot satisfy the same reference note twice. Plain `in`
        # testing ignored multiplicity and reported a bogus shift for every
        # grand-staff reading.
        score = multiset_recall([p + shift for p in part], reference)
        if score > best_score:
            best, best_score = shift, score
    # None keeps its original meaning: no octave correction is warranted.
    if best_score <= 0.5 or best == 0:
        return None
    return best