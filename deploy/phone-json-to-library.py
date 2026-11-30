#!/usr/bin/env python3
"""Convert phone-backup song JSON (adb pull .../files/references/<id>.json)
into server-library entries (<id>.mid + <id>.json meta), ready to load into a
running compose stack with `docker cp`.

Usage:
    python3 deploy/phone-json-to-library.py ~/Downloads/phone-library-backup/29e1001ad3af.json /tmp/lib-out
    docker cp /tmp/lib-out/29e1001ad3af.mid deploy-api-service-1:/data/library/
    docker cp /tmp/lib-out/29e1001ad3af.json deploy-api-service-1:/data/library/

Phone JSON format (shared Kotlin serializer): {"title", "bpm", "beats_per_bar",
"beat_unit", "ppq", "notes": [{"midi", "start" (ms), "dur" (ms), "vel"}]}.
"""
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "prototype"))
from matcher import RefEvent  # noqa: E402
import synth  # noqa: E402


def convert(src: Path, out_dir: Path) -> tuple[str, str]:
    d = json.loads(src.read_text())
    song_id = src.stem
    events = [
        RefEvent(time=n["start"] / 1000.0, pitches={int(n["midi"])},
                 duration=n["dur"] / 1000.0)
        for n in d["notes"]
    ]
    out_dir.mkdir(parents=True, exist_ok=True)
    mid = out_dir / f"{song_id}.mid"
    synth.write_midi(mid, events, bpm=float(d.get("bpm", 120)))
    meta = {
        "id": song_id,
        "title": d.get("title", "Untitled"),
        "bpm": int(d.get("bpm", 120)),
        "notes": len(events),
        "source": "phone-backup",
        "page_count": 0,
        "created_at": time.time(),
    }
    (out_dir / f"{song_id}.json").write_text(json.dumps(meta))
    return song_id, meta["title"]


if __name__ == "__main__":
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    out = Path(sys.argv[-1])
    for arg in sys.argv[1:-1]:
        p = Path(arg)
        if p.suffix != ".json" or p.stem.endswith(".cloud"):
            continue
        sid, title = convert(p, out)
        print(f"{sid}: '{title}' -> {out}/{sid}.mid + {out}/{sid}.json")
