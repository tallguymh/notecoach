"""One-at-a-time constant sweep against the MECHANICAL bench (renders once,
then evaluates variants). Baseline = the shipped constants. A variant is only
interesting if it is Pareto-better: higher recall without more offscore, on
this harder bench AND the plain one.

    ml/.venv/bin/python ml/bench/sweep.py
"""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
sys.path.insert(0, str(Path(__file__).parent.parent.parent / "prototype"))

import renderer2 as R
import twin as T
import bench as B

SEEDS = (1, 2, 3)
LIMIT_S = 40.0


def build_corpus():
    groups_all, _ = B.load_river()
    groups = [g for g in groups_all if g.time < LIMIT_S]
    melody_gt = [(g.time, max(g.pitches)) for g in groups]
    all_ons = [(g.time, m) for g in groups for m in g.pitches]
    pedal = B.pedal_schedule([g.time for g in groups])
    corpus = []
    seconds = LIMIT_S + 2.0
    for mode, use_pedal in (("melody", False), ("both", False), ("both", True)):
        for mech in (True, False):
            for s in SEEDS:
                rng = np.random.default_rng(s)
                audio = B.render_scenario(
                    groups, seconds, rng, mode=mode,
                    pedal=pedal if use_pedal else None, mech=mech,
                )
                corpus.append((mode, use_pedal, mech, s, audio))
    return corpus, melody_gt, all_ons


def evaluate(corpus, melody_gt, all_ons, provider):
    rec, off = [], []
    for (mode, use_pedal, mech, s, audio) in corpus:
        strikes = T.TwinV2().run(audio, prefer_provider=provider)
        sc = B.score(strikes, melody_gt, all_onsets=all_ons)
        rec.append(sc["recall"])
        off.append(sc["offscore"])
    return float(np.mean(rec)), float(np.mean(off))


def windows_for(tol_per_h, tol_c=20.0, stretch=3e-4, n_harm=12):
    wins = []
    for n in range(T.N_NOTES):
        f0 = T.NOTE_HZ[n]
        w = []
        for h in range(1, n_harm + 1):
            hz = f0 * h * np.sqrt(1.0 + stretch * h * h)
            if hz >= 0.47 * T.SR:
                break
            tol = (tol_c + tol_per_h * h) / 1200.0
            lo, hi = hz * 2.0 ** -tol, hz * 2.0 ** tol
            b0, b1 = int(lo / T.BIN_HZ), min(T.BINS - 1, int(hi / T.BIN_HZ) + 1)
            if b1 > b0:
                w.append((b0, b1, h))
        wins.append(w)
    return wins  # list of lists of (b0, b1, h) tuples, as _peak_per_partial expects


def gt_provider(melody_gt):
    import bisect
    gt_map = sorted(melody_gt)

    def provider(t):
        best = None
        for (tg, m) in gt_map:
            if t - 0.10 <= tg <= t + 0.30:
                best = m
                break
        if best is None:
            up = [m for (tg, m) in gt_map if tg > t]
            best = up[0] if up else None
        return best
    return provider


def main():
    corpus, melody_gt, all_ons = build_corpus()
    provider = gt_provider(melody_gt)
    print(f"corpus: {len(corpus)} renders "
          f"(3 scenarios x mech on/off x {len(SEEDS)} seeds, {LIMIT_S:.0f}s each)\n")

    base_rec, base_off = evaluate(corpus, melody_gt, all_ons, provider)
    print(f"{'baseline (shipped)':<34} recall {base_rec:.1%}  offscore {base_off:.1f}")

    variants = [
        ("PICK_CONCENTRATION", 2.5), ("PICK_CONCENTRATION", 4.0),
        ("RESCUE_FLUX_FRACTION", 0.20), ("RESCUE_FLUX_FRACTION", 0.30),
        ("FLUX_K", 2.5), ("FLUX_K", 3.5),
        ("GHOST_FLUX_RATIO", 0.5), ("GHOST_FLUX_RATIO", 0.7),
        ("_TOL_C_PER_H", 3.0), ("_TOL_C_PER_H", 5.0),
    ]
    saved = {k: getattr(T, k) for k, _ in variants}
    for name, val in variants:
        setattr(T, name, val)
        if name == "_TOL_C_PER_H":
            T._WINDOWS = windows_for(val)
        rec, off = evaluate(corpus, melody_gt, all_ons, provider)
        mark = "  <-- better" if (rec > base_rec and off <= base_off + 1) else ""
        print(f"{name}={val:<28} recall {rec:.1%}  offscore {off:.1f}{mark}")
        setattr(T, name, saved[name])
        if name == "_TOL_C_PER_H":
            T._WINDOWS = windows_for(4.0)

    # refractory is a constructor arg, not a module constant
    for gap in (0.16,):
        T.TwinV2.__init__.__defaults__ = (gap, 0.02)
        rec, off = evaluate(corpus, melody_gt, all_ons, provider)
        T.TwinV2.__init__.__defaults__ = (0.12, 0.02)
        print(f"{'REFRACTORY_S=' + str(gap):<34} recall {rec:.1%}  offscore {off:.1f}")


if __name__ == "__main__":
    main()
