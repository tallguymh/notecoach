"""Word-level speech matcher for recitation practice.

The reference is known (the memorized text), so -- exactly like the note
matcher -- we never grade in the open world. We align the spoken word stream
against the script with a longest-common-subsequence (difflib) and label every
script word correct / substituted / missing, plus extra spoken words. Pauses
are free; order is enforced.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from difflib import SequenceMatcher

_WORD_RE = re.compile(r"[a-z0-9']+")


def normalize(text: str) -> list[str]:
    """Lowercase word tokens, punctuation stripped (keeps internal apostrophes)."""
    return _WORD_RE.findall(text.lower().replace("\u2019", "'"))


@dataclass
class WordVerdict:
    ref_index: int          # -1 for extra (spoken-only) words
    ref_word: str
    spoken_word: str
    label: str              # correct | substituted | missing | extra
    line: int = 0


@dataclass
class ReciteSummary:
    total_ref_words: int
    correct: int
    substituted: int
    missing: int
    extra: int
    accuracy: float         # correct / total_ref_words
    transcript: str
    lines_total: int
    lines_complete: int = 0


@dataclass
class ReciteResult:
    verdicts: list[WordVerdict] = field(default_factory=list)
    summary: ReciteSummary | None = None


def align(reference: list[str], spoken: list[str]) -> list[WordVerdict]:
    """Align spoken words to reference words; label each reference word."""
    ref = [w for w in reference]
    hyp = [w for w in spoken]
    sm = SequenceMatcher(a=ref, b=hyp, autojunk=False)
    out: list[WordVerdict] = []

    for tag, i1, i2, j1, j2 in sm.get_opcodes():
        if tag == "equal":
            for k in range(i2 - i1):
                out.append(WordVerdict(i1 + k, ref[i1 + k], hyp[j1 + k], "correct"))
        elif tag == "replace":
            rn, hn = i2 - i1, j2 - j1
            paired = min(rn, hn)
            for k in range(paired):
                out.append(WordVerdict(i1 + k, ref[i1 + k], hyp[j1 + k], "substituted"))
            for k in range(paired, rn):
                out.append(WordVerdict(i1 + k, ref[i1 + k], "", "missing"))
            for k in range(paired, hn):
                out.append(WordVerdict(-1, "", hyp[j1 + k], "extra"))
        elif tag == "delete":
            for k in range(i2 - i1):
                out.append(WordVerdict(i1 + k, ref[i1 + k], "", "missing"))
        elif tag == "insert":
            for k in range(j2 - j1):
                out.append(WordVerdict(-1, "", hyp[j1 + k], "extra"))

    out.sort(key=lambda v: (v.ref_index if v.ref_index >= 0 else 10_000))
    return out


def assign_lines(verdicts: list[WordVerdict], lines: list[list[str]]) -> None:
    """Tag each verdict with the 0-based script line its reference word is on."""
    offset = 0
    for li, words in enumerate(lines):
        end = offset + len(words)
        for v in verdicts:
            if offset <= v.ref_index < end:
                v.line = li
        offset = end


def summarize(
    verdicts: list[WordVerdict],
    total_ref_words: int,
    transcript: str,
    lines: list[list[str]],
) -> ReciteSummary:
    counts = {"correct": 0, "substituted": 0, "missing": 0, "extra": 0}
    for v in verdicts:
        counts[v.label] = counts.get(v.label, 0) + 1

    lines_complete = 0
    for li, words in enumerate(lines):
        line_ref = [v for v in verdicts if v.ref_index >= 0 and v.line == li]
        if line_ref and all(v.label == "correct" for v in line_ref):
            lines_complete += 1

    return ReciteSummary(
        total_ref_words=total_ref_words,
        correct=counts["correct"],
        substituted=counts["substituted"],
        missing=counts["missing"],
        extra=counts["extra"],
        accuracy=counts["correct"] / total_ref_words if total_ref_words else 0.0,
        transcript=transcript,
        lines_total=len(lines),
        lines_complete=lines_complete,
    )


def match_recitation(
    text: str,
    transcript: str,
    *,
    lines: list[str] | None = None,
) -> ReciteResult:
    """End-to-end: reference text + STT transcript -> verdicts + summary."""
    line_texts = lines if lines is not None else [ln for ln in text.split("\n") if ln.strip()]
    ref_tokens = normalize(text)
    hyp_tokens = normalize(transcript)
    verdicts = align(ref_tokens, hyp_tokens)
    assign_lines(verdicts, [normalize(ln) for ln in line_texts])
    summary = summarize(verdicts, len(ref_tokens), transcript, [normalize(ln) for ln in line_texts])
    return ReciteResult(verdicts=verdicts, summary=summary)
