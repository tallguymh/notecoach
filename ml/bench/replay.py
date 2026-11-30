"""One-command analysis of a diagnostics recording from the app.

    ml/.venv/bin/python ml/bench/replay.py ml/bench/real/session-<stamp>.wav \
                                              ml/bench/real/session-<stamp>.log

Repairs a WAV header left zero-sized by a hard process kill, replays the raw
mic audio through the offline twin (the same flux algorithm the app ships),
and compares the twin's strikes against what the app actually emitted live
(the log's S lines), plus a verdict histogram (the log's E lines). This is
the tuning loop for real-piano data: any disagreement between twin and log is
either a porting bug or an on-device factor (mic gain, room) to tune for.
"""
from __future__ import annotations

import sys
import wave
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
sys.path.insert(0, str(Path(__file__).parent.parent.parent / "prototype"))

import twin as T


def repair_wav(path: Path) -> Path:
    """If a process died mid-session, the header sizes stay zero — fix them."""
    size = path.stat().st_size
    with open(path, "r+b") as f:
        f.seek(4)
        riff = f.read(4)
        f.seek(40)
        data = f.read(4)
        import struct
        if struct.unpack("<I", riff)[0] < size - 8 or struct.unpack("<I", data)[0] < size - 44:
            f.seek(4); f.write(struct.pack("<I", size - 8))
            f.seek(40); f.write(struct.pack("<I", size - 44))
            print(f"repaired header: {size - 44} bytes of audio")
    return path


def load_wav(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 44100, f"expected 44100 Hz, got {w.getframerate()}"
        assert w.getnchannels() == 1
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


def main(wav_path: str, log_path: str) -> None:
    wav = repair_wav(Path(wav_path))
    audio = load_wav(wav)
    print(f"audio: {len(audio) / 44100:.1f}s")

    app_strikes = []
    verdicts = {}
    drifts = []
    for line in Path(log_path).read_text().splitlines():
        parts = line.split(",")
        if not parts or line.startswith("#"):
            continue
        if parts[0] == "S":
            app_strikes.append((int(parts[1]) / 1000.0, int(parts[2])))
        elif parts[0] == "E":
            verdicts[parts[4]] = verdicts.get(parts[4], 0) + 1
            if "Drift" in line or "Back on track" in line:
                drifts.append(line)

    twin_strikes = T.TwinV2().run(audio)
    matched = 0
    used = [False] * len(app_strikes)
    for (tt, tm) in twin_strikes:
        best, bi = 1e9, -1
        for i, (at, am) in enumerate(app_strikes):
            if used[i] or abs(at - tt) > 0.15 or am != tm:
                continue
            if abs(at - tt) < best:
                best, bi = abs(at - tt), i
        if bi >= 0:
            used[bi] = True
            matched += 1

    print(f"\napp strikes (live):   {len(app_strikes)}")
    print(f"twin strikes (replay): {len(twin_strikes)}")
    print(f"agreement: {matched} one-to-one matches "
          f"({matched / max(1, len(twin_strikes)):.0%} of twin, {matched / max(1, len(app_strikes)):.0%} of app)")
    print("\nverdict histogram (what the follower judged live):")
    for k, v in sorted(verdicts.items(), key=lambda kv: -kv[1]):
        print(f"  {k:<14} {v}")
    if drifts:
        print("\ndrift events:")
        for d in drifts:
            print(f"  {d}")

    # Rough playing tempo from the app's own strike spacing.
    if len(app_strikes) > 4:
        gaps = np.diff([s[0] for s in app_strikes])
        gaps = gaps[gaps < 2.0]
        if len(gaps):
            print(f"\nmedian strike spacing: {np.median(gaps):.2f}s "
                  f"(approx {60 / max(np.median(gaps), 0.05):.0f} notes/min)")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(1)
    main(sys.argv[1], sys.argv[2])
