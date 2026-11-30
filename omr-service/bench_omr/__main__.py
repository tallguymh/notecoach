from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from .corpus import all_cases
from .metrics import score
from .render import render_png
from .transcribe import flatten_notes, run_oemer


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="bench_omr",
        description="Benchmark the NoteCoach OMR pipeline against known scores.",
    )
    parser.add_argument("--workdir", default="bench_out", help="output dir (default: bench_out)")
    parser.add_argument("--only", nargs="*", help="run only named cases")
    parser.add_argument("--threshold", type=float, default=80.0, help="min pitch_lcs_pct to pass")
    parser.add_argument("--reuse", action="store_true", help="keep existing renders/jobs")
    parser.add_argument("--omr-args", default="",
                        help="extra flags to oemer as one quoted string, e.g. \"--without-deskew\"")
    parser.add_argument("--scale", type=int, default=100,
                        help="verovio render scale (note spacing), default 100")
    parser.add_argument("--json", help="also write results as JSON to this path")
    args = parser.parse_args(argv)

    import shlex
    omr_args = shlex.split(args.omr_args)

    workdir = Path(args.workdir)
    assets = workdir / "assets"
    jobs = workdir / "jobs"
    assets.mkdir(parents=True, exist_ok=True)

    cases = [c for c in all_cases() if not args.only or c.name in args.only]
    if not cases:
        print("no matching cases", file=sys.stderr)
        return 2

    results = []
    ok = True
    for case in cases:
        print(f"\n=== {case.name} ===")
        xml = assets / f"{case.name}.musicxml"
        png = assets / f"{case.name}.png"
        if not png.exists() or not xml.exists() or not args.reuse:
            case.build_musicxml(xml)
            if not render_png(xml, png, assets, scale=args.scale):
                results.append({"name": case.name, "error": "render failed"})
                ok = False
                continue

        case_dir = jobs / case.name
        existing = [p for p in case_dir.glob("*.musicxml")]
        out = existing[0] if (args.reuse and existing) else run_oemer(png, case_dir, extra_args=omr_args)
        if out is None:
            results.append({"name": case.name, "error": "omr failed"})
            ok = False
            continue

        events = flatten_notes(out)
        omr = [m for _, m in events]
        m = score(case.ground_truth, omr)
        passed = m["pitch_lcs_pct"] >= args.threshold
        ok = ok and passed
        print(f"  GT {len(case.ground_truth)} notes | OMR {len(omr)} notes")
        print(f"  pitch LCS (ordered) : {m['pitch_lcs_pct']}%  ({m['pitch_ordered_lcs']}/{m['gt_notes']})")
        print(f"  pitch multiset      : {m['pitch_multiset_pct']}%")
        print(f"  mean abs semitone   : {m['mean_semitone_diff']}")
        print(f"  RESULT: {'PASS' if passed else 'FAIL'} (need >= {args.threshold}%)")
        m.update({"name": case.name, "passed": passed, "omr_args": omr_args})
        results.append(m)

    print("\n===== SUMMARY =====")
    for r in results:
        err = r.get("error")
        if err:
            print(f"  {r['name']:<26} ERROR ({err})")
        else:
            mark = "PASS" if r["passed"] else "FAIL"
            print(
                f"  {r['name']:<26} {mark}  "
                f"LCS {r['pitch_lcs_pct']:>5}%  multiset {r['pitch_multiset_pct']:>5}%  "
                f"omr {r['omr_notes']}/{r['gt_notes']} notes  mean {r['mean_semitone_diff']}"
            )
    if args.json:
        Path(args.json).write_text(json.dumps(results, indent=2))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())