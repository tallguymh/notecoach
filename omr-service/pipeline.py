"""Transcribe a page, verifying each system and retrying the ones that fail.
UNUSED -- retained for reference, not wired into ``server.py``.

This was written on the assumption that Audiveris was worth salvaging system by
system. It no longer is. Against true page-1 ground truth Audiveris reached only
52.0% recall / 66.2% ordered, against Oemer's 98.4% / 91.6%, and every retry
ladder tried here failed for reasons outside our control:

    il120  Audiveris rejects the sheet as "too high interline (114)" and ignores it
    il90   dies on its own internal "Timeout 120 seconds for step BEAMS"
    il170/il240  same interline rejection, in both directions

Audiveris has no CLI flag to raise that internal timeout, so the timeouts that
matter cannot be configured from here. The code still runs and its logic is
sane; it simply has nothing to salvage on the pages we can measure.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

import audiveris_runner
import sheet_prep
import validation


@dataclass(frozen=True)
class Variant:
    """One way of rendering a system before handing it to Audiveris."""
    name: str
    target_interline: float
    threshold: int = sheet_prep.SYMBOL_THRESHOLD


# Ordered best-first. The first variant is the one whose output we trust with no
# further checking; later entries exist to rescue systems the first one got wrong.
# Bigger interlines are included because resolution genuinely helps Audiveris, and
# we have no reason to avoid the extra time.
#
# Deliberately no clef-stamping variants. Overwriting the clef with a rendered
# glyph does make Audiveris report a clef on every staff, but it costs far more
# than it gains: measured ordered accuracy fell to 72.8% at 1.12x and 67.0% at
# life size, against 81.5% untouched, because synthetic clefs also cost key
# signatures and notes. See `clefs.py`.
DEFAULT_VARIANTS: tuple[Variant, ...] = (
    Variant("il76", 76.0),
    Variant("il120", 120.0),
    Variant("il170", 170.0),
    Variant("il240", 240.0),
)


@dataclass
class SystemOutcome:
    index: int
    accepted: Variant | None
    musicxml: Path | None
    report: validation.SystemReport | None
    attempts: list[tuple[str, int]]  # (variant name, structural score)


@dataclass
class PageOutcome:
    musicxml: Path | None
    systems: list[SystemOutcome]
    variants_tried: int

    @property
    def all_valid(self) -> bool:
        return all(s.accepted is not None for s in self.systems)


def _transcribe_one(image: Path, out_dir: Path) -> Path | None:
    result = audiveris_runner.transcribe([image], out_dir)
    if not result.available or not result.musicxmls:
        return None
    return Path(result.musicxmls[0])


def transcribe_validated(image_path: Path, out_dir: Path,
                         variants: tuple[Variant, ...] = DEFAULT_VARIANTS,
                         verbose: bool = True) -> PageOutcome:
    out_dir.mkdir(parents=True, exist_ok=True)
    prep = sheet_prep.prepare_page(image_path, out_dir / "prep",
                                   render_groups=False)
    groups = prep.groups
    outcomes: list[SystemOutcome] = []
    tried = 0

    for i, group in enumerate(groups):
        attempts: list[tuple[str, int]] = []
        best: tuple[Variant, Path, validation.SystemReport] | None = None

        for variant in variants:
            tried += 1
            vdir = out_dir / f"sys{i}" / variant.name
            vdir.mkdir(parents=True, exist_ok=True)
            png = sheet_prep.render_group(
                prep.flat, group, vdir / "system.png",
                target_interline=variant.target_interline,
                threshold=variant.threshold)
            mxl = _transcribe_one(png, vdir / "aud")
            if mxl is None:
                attempts.append((variant.name, 99))
                continue
            report = validation.validate_system(
                mxl, index=i, image=png, n_staves=len(group))
            attempts.append((variant.name, report.score))
            if verbose:
                print(f"  sys{i} {variant.name:14} {report.summary()}", flush=True)
            if report.ok:
                best = (variant, mxl, report)
                break
            if best is None or report.score < best[2].score:
                best = (variant, mxl, report)

        if best is None:
            outcomes.append(SystemOutcome(i, None, None, None, attempts))
            if verbose:
                print(f"  sys{i}: every variant failed to transcribe", flush=True)
        else:
            variant, mxl, report = best
            outcomes.append(SystemOutcome(i, variant, mxl, report, attempts))
            if verbose and not report.ok:
                print(f"  sys{i}: keeping {variant.name} with problems "
                      f"{report.fatal + report.warnings}", flush=True)

    merged = None
    paths = [o.musicxml for o in outcomes if o.musicxml is not None]
    if paths:
        merged = audiveris_runner.merge_systems([Path(p) for p in paths])
    return PageOutcome(musicxml=merged, systems=outcomes, variants_tried=tried)