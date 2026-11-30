"""Direct Standard MIDI File reader (no music21 needed).

Implements the same tick/tempo arithmetic the app's Kotlin MidiParser uses, so
the prototype and the app agree on timestamps. Returns chord events with
absolute times in seconds, grouping simultaneous note-ons into chords, with
each chord's duration taken from its members' note-offs.

``midi_spans`` exposes the same data ungrouped, one exact (start, duration,
pitch) triple per note, for callers that need per-voice lengths.
"""

from __future__ import annotations

import struct
from pathlib import Path

import numpy as np

from matcher import RefEvent


def _read_varlen(data: bytes, i: int) -> tuple[int, int]:
    v = 0
    while True:
        c = data[i]
        i += 1
        v = (v << 7) | (c & 0x7F)
        if not c & 0x80:
            return v, i


def _parse(path: str | Path) -> tuple[int, dict[int, float], list[tuple[int, int | None, int]]]:
    """Read a SMF into ``(ppq, tempo_map, note_spans)``.

    Each span is ``(start_tick, end_tick | None, pitch)``. Note-offs close the
    most recently started note of that pitch (LIFO), which is the MIDI
    convention and the only unambiguous rule once same-pitch notes overlap;
    an off with nothing open is ignored and an on with no off keeps
    ``end=None`` so callers can fall back to a default length.
    """
    data = open(path, "rb").read()
    if data[:4] != b"MThd":
        raise ValueError("not a MIDI file")
    fmt, ntrk, ppq = struct.unpack(">HHH", data[4 + 4: 4 + 4 + 6])
    if fmt > 1:
        raise ValueError(f"unsupported format {fmt}")
    if ppq == 0:
        raise ValueError("SMPTE timing unsupported")

    i = 4 + 4 + 6
    on_ticks: list[tuple[int, int]] = []      # (tick, midi)
    off_ticks: dict[int, list[int]] = {}      # midi -> pending off ticks
    tempo_map: dict[int, float] = {}
    for _ in range(ntrk):
        if data[i:i + 4] != b"MTrk":
            break
        ln = struct.unpack(">I", data[i + 4: i + 8])[0]
        end = i + 8 + ln
        i += 8
        tick = 0
        running = 0
        while i < end:
            delta, i = _read_varlen(data, i)
            tick += delta
            st = data[i]
            if st & 0x80:
                i += 1
                running = st
            else:
                st = running
            hi = st & 0xF0
            if st == 0xFF:
                mtype = data[i]
                i += 1
                ln2, i = _read_varlen(data, i)
                if mtype == 0x51 and ln2 >= 3:
                    tempo_map[tick] = int.from_bytes(data[i:i + 3], "big")
                i += ln2
            elif hi in (0x90, 0x80):
                note, vel = data[i], data[i + 1]
                i += 2
                if hi == 0x90 and vel > 0:
                    on_ticks.append((tick, note))
                else:
                    off_ticks.setdefault(int(note), []).append(tick)
            elif hi in (0xA0, 0xB0, 0xE0):
                i += 2
            else:
                i += 1

    spans: list[tuple[int, int | None, int]] = []
    open_notes: dict[int, list[tuple[int, int]]] = {}   # pitch -> [(tick, idx)]
    ends: dict[int, int] = {}                            # on-index -> end tick
    ordered = ([(t, 0, n) for t, n in on_ticks]
               + [(t, 1, n) for n, ts in off_ticks.items() for t in ts])
    ordered.sort(key=lambda x: (x[0], x[1], x[2]))
    for tick, kind, n in ordered:
        if kind == 0:
            idx = len(spans)
            spans.append((tick, None, int(n)))
            open_notes.setdefault(int(n), []).append((tick, idx))
        else:
            stack = open_notes.get(int(n))
            if stack:
                _t, idx = stack.pop()
                ends[idx] = tick
    return ppq, tempo_map, [(s, ends.get(i), p) for i, (s, _e, p) in enumerate(spans)]


def _time_ms_fn(ppq: int, tempo_map: dict[int, float],
                tempo_uspq: float | None):
    """Milliseconds for a tick.

    Accumulates each tempo segment separately: a file at 65 BPM that slows to
    29 BPM for its last bars must charge those bars at 29 BPM, not reprice the
    whole tick range at the last tempo seen (which sent a note at tick 1743840
    to 358 s instead of 162 s on a real 3-page score). ``tempo_uspq`` sets the
    rate before the first tempo event, defaulting to 120 BPM.
    """
    base_us = tempo_uspq or 500_000.0
    segments: list[tuple[int, float, float]] = []   # (start_tick, us, ms_at_start)
    last_tick, last_us, ms = 0, base_us, 0.0
    for t, u in sorted(tempo_map.items()):
        ms += (t - last_tick) * last_us / (ppq * 1000.0)
        segments.append((t, u, ms))
        last_tick, last_us = t, u

    def time_ms(tick: int) -> float:
        i = len(segments) - 1
        while i > 0 and segments[i][0] > tick:
            i -= 1
        if not segments or segments[0][0] > tick:
            return tick * base_us / (ppq * 1000.0)
        t0, us, ms0 = segments[i]
        return ms0 + (tick - t0) * us / (ppq * 1000.0)

    return time_ms


def read_time_signature(path: str | Path) -> tuple[int, int] | None:
    """First time signature in the file as ``(beats_per_bar, beat_unit)``.

    Notation programs write the meter on the conductor track, and music21's
    MIDI export (what omr-service produces from the recognized MusicXML) keeps
    it as a ``FF 58`` meta event: ``numerator, 2^denominator_power``. Returns
    ``None`` when the file carries no time signature, so callers can keep a
    4/4 default.
    """
    data = open(path, "rb").read()
    if data[:4] != b"MThd":
        return None
    _fmt, ntrk, ppq = struct.unpack(">HHH", data[8:14])
    if ppq == 0:
        return None

    i = 4 + 4 + 6
    for _ in range(ntrk):
        if data[i:i + 4] != b"MTrk":
            break
        ln = struct.unpack(">I", data[i + 4: i + 8])[0]
        end = i + 8 + ln
        i += 8
        running = 0
        while i < end:
            _delta, i = _read_varlen(data, i)
            st = data[i]
            if st & 0x80:
                i += 1
                running = st
            else:
                st = running
            hi = st & 0xF0
            if st == 0xFF:
                mtype = data[i]
                i += 1
                ln2, i = _read_varlen(data, i)
                if mtype == 0x58 and ln2 >= 2:
                    beats, denom_pow = data[i], data[i + 1]
                    if 1 <= beats <= 32 and 0 <= denom_pow <= 7:
                        return int(beats), 2 ** int(denom_pow)
                i += ln2
            elif hi in (0x80, 0x90, 0xA0, 0xB0, 0xE0):
                i += 2
            else:
                i += 1
        i = end
    return None


def midi_events(path: str | Path, group_ms: float = 30.0,
                tempo_uspq: float | None = None) -> list[RefEvent]:
    """Grouped chord events; a chord's duration spans its longest member."""
    ppq, tempo_map, spans = _parse(path)
    time_ms = _time_ms_fn(ppq, tempo_map, tempo_uspq)
    ons = sorted(((time_ms(st), time_ms(en) if en is not None else None, n)
                  for st, en, n in spans), key=lambda x: (x[0], x[2]))
    events: list[RefEvent] = []
    for t_ms, end_ms, n in ons:
        t = t_ms / 1000.0
        if events and t_ms - events[-1].time * 1000 < group_ms:
            ev = events[-1]
            ev.pitches.add(n)
            if end_ms is not None:
                ev.duration = max(ev.duration, end_ms / 1000.0 - ev.time)
        else:
            d = (end_ms / 1000.0 - t) if end_ms is not None else 0.0
            events.append(RefEvent(t, {n}, max(d, 0.0)))
    return events


def midi_spans(path: str | Path,
               tempo_uspq: float | None = None) -> list[tuple[float, float, int]]:
    """Exact per-note ``(start_s, duration_s, pitch)`` triples, ungrouped.

    Notes whose off was never written keep a duration of ``0.0`` so callers can
    substitute their own default instead of trusting a fabricated length.
    """
    ppq, tempo_map, spans = _parse(path)
    time_ms = _time_ms_fn(ppq, tempo_map, tempo_uspq)
    out = []
    for st, en, n in spans:
        t_ms = time_ms(st)
        d = (time_ms(en) - t_ms) / 1000.0 if en is not None else 0.0
        out.append((t_ms / 1000.0, max(d, 0.0), int(n)))
    out.sort(key=lambda x: (x[0], x[2]))
    return out
