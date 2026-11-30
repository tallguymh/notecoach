"""Round-trip and edge-case tests for the MIDI span/tempo reader.

``prototype/smf.py`` is load-bearing: it converts a MIDI file into the absolute
timestamps the practising engine follows, and it is the only place a file's
tempo map is expanded. When it is wrong, every note after a tempo change is
placed at the wrong instant and the app waits at the wrong bar -- silently, with
no error. These tests pin the tick->millisecond contract and the parsing edge
cases directly, rather than trusting a note-perfect file to expose them.

The files are built byte-by-byte here so each test states the exact MIDI it is
asserting on, independent of whatever a notation program happens to emit.

Run with:

    omr-service/.venv/bin/python -m unittest discover -s omr-service/tests
"""
from __future__ import annotations

import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent.parent / "prototype"))

import smf  # noqa: E402


def _varlen(n: int) -> bytes:
    out = [n & 0x7F]
    n >>= 7
    while n:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    return bytes(reversed(out))


def _track(events: list[tuple[int, bytes]]) -> bytes:
    body = bytearray()
    prev = 0
    for tick, raw in events:
        body += _varlen(tick - prev)
        prev = tick
        body += raw
    body += _varlen(0) + bytes([0xFF, 0x2F, 0x00])
    return bytes(body)


def _midi(div: int, events: list[tuple[int, bytes]], fmt: int = 0) -> bytes:
    track = _track(events)
    header = (b"MThd" + struct.pack(">IHHH", 6, fmt, 1, div))
    return header + b"MTrk" + struct.pack(">I", len(track)) + track


def _write(tmp: Path, name: str, data: bytes) -> Path:
    p = tmp / name
    p.write_bytes(data)
    return p


def _tempo(uspq: int) -> bytes:
    return bytes([0xFF, 0x51, 0x03]) + uspq.to_bytes(3, "big")


def _meter(beats: int, denom_pow: int) -> bytes:
    return bytes([0xFF, 0x58, 0x04, beats, denom_pow, 24, 8])


def _on(pitch: int, vel: int = 70) -> bytes:
    return bytes([0x90, pitch, vel])


def _off(pitch: int, vel: int = 0) -> bytes:
    return bytes([0x80, pitch, vel])


class SpanTest(unittest.TestCase):
    """The tick -> millisecond expansion, with and without a tempo map."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())

    def test_single_note_lands_at_expected_time(self):
        # 480 ppq, default 120 BPM, quarter note: one beat = 0.5 s.
        p = _write(self.tmp, "one.mid",
                   _midi(480, [(0, _on(60)), (480, _off(60))]))
        self.assertEqual(smf.midi_spans(p), [(0.0, 0.5, 60)])

    def test_scale_spacing_follows_the_beat(self):
        evs = []
        for i in range(4):
            evs.append((i * 480, _on(60 + i)))
            evs.append(((i + 1) * 480, _off(60 + i)))
        p = _write(self.tmp, "scale.mid", _midi(480, evs))
        spans = smf.midi_spans(p)
        self.assertEqual([round(t, 3) for t, _d, _n in spans],
                         [0.0, 0.5, 1.0, 1.5])
        self.assertEqual([n for _t, _d, n in spans], [60, 61, 62, 63])

    def test_tempo_change_is_charged_from_its_own_tick(self):
        # 120 BPM for the first two beats, then 60 BPM. A note on tick 960 sits
        # exactly on the change: 960 ticks at 120 BPM = 1.0 s. The following note
        # must be charged at 60 BPM (480 ticks = 1.0 s), not repriced at the old
        # rate -- this is the "last tempo wins" bug that put a real note at 358 s
        # instead of 162 s.
        p = _write(self.tmp, "tempo.mid",
                   _midi(480, [(0, _tempo(500000)),
                               (0, _on(60)), (480, _off(60)),
                               (960, _tempo(1000000)),
                               (960, _on(64)), (1440, _off(64))]))
        spans = smf.midi_spans(p)
        self.assertEqual([(round(t, 3), round(d, 3), n) for t, d, n in spans],
                         [(0.0, 0.5, 60), (1.0, 1.0, 64)])

    def test_tempo_before_first_note_sets_the_initial_rate(self):
        # A tempo event at tick 0 at 60 BPM: the note lasts a full second, not
        # half.
        p = _write(self.tmp, "slow.mid",
                   _midi(480, [(0, _tempo(1000000)),
                               (0, _on(60)), (480, _off(60))]))
        self.assertEqual(smf.midi_spans(p), [(0.0, 1.0, 60)])

    def test_explicit_tempo_sets_the_rate_before_the_first_event(self):
        # ``tempo_uspq`` is the rate assumed *before* the first tempo event (and
        # when the file carries none). Here there is no tempo event, so a 250000
        # uspq override means a quarter note lasts 0.25 s.
        p = _write(self.tmp, "noevt.mid",
                   _midi(480, [(0, _on(60)), (480, _off(60))]))
        self.assertEqual(smf.midi_spans(p, tempo_uspq=250000.0),
                         [(0.0, 0.25, 60)])

    def test_tempo_event_overrides_the_initial_rate(self):
        # An explicit tempo event always wins over tempo_uspq from its tick on;
        # the override is only the pre-event default.
        p = _write(self.tmp, "witht.mid",
                   _midi(480, [(0, _tempo(1000000)),
                               (0, _on(60)), (480, _off(60))]))
        self.assertEqual(smf.midi_spans(p, tempo_uspq=500000.0),
                         [(0.0, 1.0, 60)])

    def test_ppq_other_than_480(self):
        # 96 ppq, 120 BPM: 96 ticks = one beat = 0.5 s.
        p = _write(self.tmp, "ppq96.mid",
                   _midi(96, [(0, _on(60)), (96, _off(60))]))
        self.assertEqual(smf.midi_spans(p), [(0.0, 0.5, 60)])


class EdgeCaseTest(unittest.TestCase):
    """Malformed or unusual files a real export can contain."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())

    def test_note_without_an_off_reports_zero_duration(self):
        # An unterminated note is ambiguous; callers must substitute their own
        # default, so the duration is explicitly 0.0 rather than fabricated.
        p = _write(self.tmp, "nooff.mid", _midi(480, [(0, _on(60))]))
        self.assertEqual(smf.midi_spans(p), [(0.0, 0.0, 60)])

    def test_same_pitch_retrigger_closes_the_latest_first(self):
        # Two overlapping note-ons on the same pitch, one off: the off closes the
        # most recently opened note (LIFO). The earlier one stays unterminated.
        p = _write(self.tmp, "overlap.mid",
                   _midi(480, [(0, _on(60, 70)), (100, _on(60, 80)),
                               (300, _off(60))]))
        spans = dict((n, (t, d)) for t, d, n in smf.midi_spans(p))
        self.assertEqual(round(spans[60][1], 4), round(200 / 480 * 0.5, 4))

    def test_running_status_parses(self):
        # After 0x90, a data-only <pitch><vel> pair is a note-on. Both the on and
        # the off must be read without repeating the status byte.
        p = _write(self.tmp, "run.mid",
                   _midi(480, [(0, _on(60)), (100, bytes([62, 70])),
                               (200, _off(62)), (300, bytes([60, 0]))]))
        spans = smf.midi_spans(p)
        self.assertEqual([(round(t, 4), round(d, 4), n) for t, d, n in spans],
                         [(0.0, 0.3125, 60),
                          (round(100 / 480 * 0.5, 4), round(100 / 480 * 0.5, 4), 62)])

    def test_velocity_zero_note_on_is_a_note_off(self):
        # Some programs encode note-off as 0x90 with velocity 0.
        p = _write(self.tmp, "vel0.mid",
                   _midi(480, [(0, _on(60, 70)), (480, _on(60, 0))]))
        self.assertEqual(smf.midi_spans(p), [(0.0, 0.5, 60)])

    def test_non_midi_file_is_rejected_loudly(self):
        p = _write(self.tmp, "bad.mid", b"NOTMIDI")
        with self.assertRaises(ValueError):
            smf.midi_spans(p)


class TimeSignatureTest(unittest.TestCase):
    """``read_time_signature`` feeds the barline layout; a wrong meter is visible."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())

    def test_reads_three_four(self):
        p = _write(self.tmp, "m34.mid",
                   _midi(480, [(0, _meter(3, 2)), (0, _on(60)), (480, _off(60))]))
        self.assertEqual(smf.read_time_signature(p), (3, 4))

    def test_reads_six_eight(self):
        p = _write(self.tmp, "m68.mid", _midi(480, [(0, _meter(6, 3))]))
        self.assertEqual(smf.read_time_signature(p), (6, 8))

    def test_reads_common_time(self):
        p = _write(self.tmp, "m44.mid", _midi(480, [(0, _meter(4, 2))]))
        self.assertEqual(smf.read_time_signature(p), (4, 4))

    def test_returns_none_when_absent(self):
        p = _write(self.tmp, "nometer.mid", _midi(480, [(0, _on(60))]))
        self.assertIsNone(smf.read_time_signature(p))

    def test_returns_none_for_non_midi(self):
        p = _write(self.tmp, "bad.mid", b"NOTMIDI")
        self.assertIsNone(smf.read_time_signature(p))

    def test_out_of_range_meter_is_ignored(self):
        # A corrupt/overflowing numerator must not become a valid meter.
        p = _write(self.tmp, "weird.mid",
                   _midi(480, [(0, _meter(0, 2)), (0, _on(60))]))
        self.assertIsNone(smf.read_time_signature(p))


class ChordGroupingTest(unittest.TestCase):
    """``midi_events`` merges notes struck within ``group_ms`` into one chord."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())

    def three_note_chord(self) -> Path:
        # C-E-G all on at tick 0, off at tick 480.
        return _write(self.tmp, "chord.mid",
                      _midi(480, [(0, _on(60)), (0, _on(64)), (0, _on(67)),
                                  (480, _off(60)), (480, _off(64)),
                                  (480, _off(67))]))

    def test_simultaneous_notes_become_one_chord(self):
        events = smf.midi_events(self.three_note_chord())
        self.assertEqual(len(events), 1)
        self.assertEqual(events[0].pitches, {60, 64, 67})

    def test_chord_duration_is_its_longest_member(self):
        events = smf.midi_events(self.three_note_chord())
        self.assertEqual(round(events[0].duration, 3), 0.5)

    def test_arpeggio_beyond_group_window_stays_separate(self):
        # Three notes 100 ms apart, grouping window 30 ms: distinct events.
        p = _write(self.tmp, "arp.mid",
                   _midi(480, [(0, _on(60)), (48, _on(64)), (96, _on(67)),
                               (480, _off(60)), (480, _off(64)),
                               (480, _off(67))]))
        events = smf.midi_events(p, group_ms=30.0)
        self.assertEqual(len(events), 3)


if __name__ == "__main__":
    unittest.main()
