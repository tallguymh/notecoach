from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from music21 import converter, meter, note as n21, stream


REPO_ROOT = Path(__file__).resolve().parents[2]


@dataclass
class BenchCase:
    name: str
    ground_truth: list[int]
    build_musicxml: callable


def _c_major_run(start: int, count: int) -> list[int]:
    steps = [0, 2, 4, 5, 7, 9, 11]
    return [start + steps[i % 7] + 12 * (i // 7) for i in range(count)]


def _scale_case() -> BenchCase:
    systems = [
        _c_major_run(60, 16),
        list(reversed(_c_major_run(60, 16))),
        _c_major_run(60, 16),
    ]
    ground_truth = [p for s in systems for p in s]

    def build(xml_path: Path) -> None:
        s = stream.Stream()
        s.append(meter.TimeSignature("4/4"))
        for rep, motif in enumerate(systems):
            for i, midi in enumerate(motif):
                n = n21.Note(midi=midi, quarterLength=1.0)
                n.offset = rep * 16.0 + i
                s.append(n)
        s.write("musicxml", fp=str(xml_path))

    return BenchCase(name="c_scale", ground_truth=ground_truth, build_musicxml=build)


def _chihiro_page() -> BenchCase:
    src = REPO_ROOT / "prototype" / "fixtures" / "chihiro.mid"
    score = converter.parse(str(src))
    part = score.parts[0]
    events = []
    for n in part.recurse().notes:
        events.append((n.offset, max(p.midi for p in n.pitches), n.quarterLength))
    base = events[0][0]
    excerpt = [(o - base, m, d) for (o, m, d) in events if o - base < 24.0]
    ground_truth = [m for _ in range(4) for (_, m, _) in excerpt]

    def build(xml_path: Path) -> None:
        out = stream.Stream()
        out.append(meter.TimeSignature("3/4"))
        for rep in range(4):
            for (o, m, d) in excerpt:
                n = n21.Note(midi=m, quarterLength=max(d, 1.0))
                n.offset = o + rep * 24.0
                out.append(n)
        out.write("musicxml", fp=str(xml_path))

    return BenchCase(name="chihiro_melody_page", ground_truth=ground_truth, build_musicxml=build)


def _twinkle() -> BenchCase:
    motif = [60, 60, 67, 67, 69, 69, 67, 65, 65, 64, 64, 62, 62, 60]
    ground_truth = motif * 4

    def build(xml_path: Path) -> None:
        s = stream.Stream()
        s.append(meter.TimeSignature("4/4"))
        for rep in range(4):
            for i, midi in enumerate(motif):
                n = n21.Note(midi=midi, quarterLength=1.0)
                n.offset = rep * 14.0 + i
                s.append(n)
        s.write("musicxml", fp=str(xml_path))

    return BenchCase(name="twinkle_monophonic", ground_truth=ground_truth, build_musicxml=build)


def all_cases() -> list[BenchCase]:
    return [_scale_case(), _twinkle(), _chihiro_page()]