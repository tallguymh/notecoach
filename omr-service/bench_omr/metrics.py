from __future__ import annotations

import difflib


def align(gt: list[int], omr: list[int]) -> list[tuple[int, int, bool]]:
    matcher = difflib.SequenceMatcher(a=gt, b=omr, autojunk=False)
    pairs: list[tuple[int, int, bool]] = []
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == "equal":
            pairs += [(gt[k], omr[j1 + (k - i1)], True) for k in range(i1, i2)]
        elif tag == "replace":
            # The two sides of a replacement need not be the same length.
            # Pairing by ground-truth index alone runs off the end of `omr`
            # whenever the OMR side is shorter, so pair only what overlaps
            # and book the remainder as a deletion or an insertion.
            n = min(i2 - i1, j2 - j1)
            pairs += [(gt[i1 + t], omr[j1 + t], False) for t in range(n)]
            pairs += [(gt[i1 + t], None, False) for t in range(n, i2 - i1)]
            pairs += [(None, omr[j1 + t], False) for t in range(n, j2 - j1)]
        elif tag == "insert":
            pairs += [(None, omr[k], False) for k in range(j1, j2)]
        elif tag == "delete":
            pairs += [(gt[k], None, False) for k in range(i1, i2)]
    return pairs


def score(gt: list[int], omr: list[int]) -> dict:
    gt_sorted = sorted(gt)
    omr_sorted = sorted(omr)
    sm = difflib.SequenceMatcher(a=gt, b=omr, autojunk=False)
    ordered_matches = sum(b.size for b in sm.get_matching_blocks())
    sm2 = difflib.SequenceMatcher(a=gt_sorted, b=omr_sorted, autojunk=False)
    multiset_matches = sum(b.size for b in sm2.get_matching_blocks())

    semitone_diffs = []
    for g, o, _ in align(gt, omr):
        if g is not None and o is not None and abs(g - o) <= 24:
            semitone_diffs.append(abs(g - o))

    return {
        "gt_notes": len(gt),
        "omr_notes": len(omr),
        "pitch_ordered_lcs": ordered_matches,
        "pitch_lcs_pct": round(100 * ordered_matches / len(gt), 1) if gt else 0.0,
        "pitch_multiset_pct": round(100 * multiset_matches / len(gt), 1) if gt else 0.0,
        "mean_semitone_diff": round(sum(semitone_diffs) / len(semitone_diffs), 2)
        if semitone_diffs
        else None,
    }