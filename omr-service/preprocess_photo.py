"""Command-line front end for the sheet-music preparation pipeline.

Thin wrapper around :mod:`sheet_prep` and :mod:`quality_gate` so a photo can be
prepared and assessed without starting the service:

    python preprocess_photo.py page.jpg out_dir
    python preprocess_photo.py page.jpg out_dir --json

The previous implementation thresholded with CLAHE + Otsu on the raw photo and
auto-cropped. That could not handle a page that was skewed, unevenly lit, or
had faint staff lines, which is the normal case for a phone photo. The pipeline
now lives in :mod:`sheet_prep`; this file remains as the CLI entry point.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import quality_gate
import sheet_prep


def main() -> int:
    parser = argparse.ArgumentParser(description="Prepare a sheet-music photo for OMR")
    parser.add_argument("input", type=Path, help="photo or scan of a music page")
    parser.add_argument("output", type=Path, help="directory for per-system PNGs")
    parser.add_argument("--target-interline", type=float,
                        default=sheet_prep.TARGET_INTERLINE,
                        help="interline spacing (px) to normalize systems to")
    parser.add_argument("--threshold", type=int, default=sheet_prep.SYMBOL_THRESHOLD,
                        help="ink threshold on the flattened page (lower keeps faint ink)")
    parser.add_argument("--working-long-edge", type=int, default=sheet_prep.WORKING_LONG_EDGE,
                        help="downscale long edge before processing")
    parser.add_argument("--json", action="store_true", help="emit machine-readable output")
    args = parser.parse_args()

    if not args.input.exists():
        print(f"input not found: {args.input}", file=sys.stderr)
        return 2

    prepared = sheet_prep.prepare_page(
        args.input, args.output,
        working_long_edge=args.working_long_edge,
        target_interline=args.target_interline,
        threshold=args.threshold,
    )
    verdict = quality_gate.assess(args.input, prepared=prepared)

    if args.json:
        print(json.dumps({
            "systems": len(prepared.systems),
            "notes": prepared.notes,
            "quality": verdict.to_dict(),
            "files": sorted(p.name for p in args.output.glob("system_*.png")),
        }, indent=2))
    else:
        for line in prepared.notes:
            print(f"  {line}")
        print(f"systems detected: {len(prepared.systems)}")
        for system in prepared.systems:
            print(f"  system {system.index}: interline={system.interline:.1f}px "
                  f"rows={system.rows}")
        print(f"readable: {'yes' if verdict.ok else 'no'} (score {verdict.score:.2f})")
        if verdict.failures:
            print(f"  problems: {', '.join(verdict.failures)}")
        print(f"  {verdict.message}")
    return 0 if verdict.ok else 1


if __name__ == "__main__":
    sys.exit(main())
