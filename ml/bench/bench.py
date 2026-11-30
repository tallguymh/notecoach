"""Bench: how well does each pipeline hear the melody of a real song?

Renders the actual "River Flows in You" MIDI (the user's practice piece) in
three scenarios — melody only, both hands, both hands with pedal — and scores
the emitted melody strikes against ground truth: a strike counts as correct
when its pitch equals the melody note of the nearest grouped onset within a
+-150 ms one-to-one window. Also reports spurious strikes (nothing sounding
that pitch anywhere near) and missed melody onsets.
"""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).parent))
sys.path.insert(0, str(Path(__file__).parent.parent.parent / "prototype"))

import smf
import renderer2 as R
import twin as T

RIVER = Path(__file__).parent.parent.parent / "app/src/test/resources/river_flows_tempo_map.mid"


def load_river(limit_s=None):
    groups = smf.midi_events(RIVER)
    groups = [g for g in groups if g.time < (limit_s or 1e9)]
    melody = [(g.time, max(g.pitches)) for g in groups]
    return groups, melody


def pedal_schedule(times, bar_s=3.69, prob=0.75, rng=None):
    """Down at bar start, lift 90% through the bar — typical pedalling."""
    rng = rng or np.random.default_rng(0)
    pedal = []
    t = 0.0
    while t < times[-1] + bar_s:
        if rng.random() < prob:
            pedal.append((t, t + bar_s * 0.9))
        t += bar_s
    return pedal


def render_scenario(groups, seconds, rng, mode="both", pedal=None, mech=True):
    piano = R.make_piano(rng)
    events = []
    for g in groups:
        top = max(g.pitches)
        for m in g.pitches:
            if mode == "melody" and m != top:
                continue
            vel = rng.uniform(0.55, 1.0) if m == top else rng.uniform(0.35, 0.8)
            jit = rng.uniform(-0.008, 0.008)
            events.append((max(0.0, g.time + jit), m, vel, max(g.duration, 0.12)))
    return R.render(events, seconds, piano, rng, pedal=pedal, mech=mech)


def score(strikes, melody_onsets, tol_s=0.15, all_onsets=None):
    """One-to-one (time, pitch) matching of strikes to melody onsets."""
    used = np.zeros(len(melody_onsets), dtype=bool)
    correct = 0
    matched_melody = np.zeros(len(strikes), dtype=bool)
    for si, (ts, midi) in enumerate(strikes):
        best, bi = 1e9, -1
        for i, (tg, mg) in enumerate(melody_onsets):
            if used[i] or abs(tg - ts) > tol_s or mg != midi:
                continue
            if abs(tg - ts) < best:
                best, bi = abs(tg - ts), i
        if bi >= 0:
            used[bi] = True
            correct += 1
            matched_melody[si] = True
    # Harmful spurious = strikes matching no score note at all (any voice);
    # bass/accompaniment picks are ignored by the follower by design.
    offscore = 0
    if all_onsets is not None:
        used2 = np.zeros(len(all_onsets), dtype=bool)
        in_score = 0
        for si, (ts, midi) in enumerate(strikes):
            if matched_melody[si]:
                continue
            for q, (tg, mg) in enumerate(all_onsets):
                if used2[q] or abs(tg - ts) > tol_s:
                    continue
                if mg == midi or mg == midi - 12 or mg == midi + 12:
                    used2[q] = True
                    in_score += 1
                    break
        offscore = len(strikes) - correct - in_score
    return {
        "recall": correct / max(1, len(melody_onsets)),
        "strikes": len(strikes),
        "correct": correct,
        "offscore": offscore,
        "gt": len(melody_onsets),
    }


def run(limit_s=40.0, seeds=(1, 2, 3)):
    groups_all, _ = load_river()
    groups = [g for g in groups_all if g.time < limit_s]
    melody_gt = [(g.time, max(g.pitches)) for g in groups]
    seconds = limit_s + 2.0
    pedal = pedal_schedule([g.time for g in groups])

    rows = []
    for mode, use_pedal in (("melody", False), ("both", False), ("both", True)):
        for name, fn in (("current", T.twin_current), ("v2-stretch+flux", T.twin_v2)):
            per = []
            for s in seeds:
                rng = np.random.default_rng(s)
                pedal_used = pedal if use_pedal else None
                audio = render_scenario(groups, seconds, rng, mode=mode, pedal=pedal_used, mech=True)
                # score-informed rescue: the expected note emulates the follower —
                # the note currently being waited on, i.e. the onset this strike
                # belongs to (gate frames fire up to ~90 ms early or late, so
                # look in a window, not backwards in time).
                gt_map = sorted(melody_gt)

                def provider(t, gt_map=gt_map):
                    best = None
                    for (tg, m) in gt_map:
                        if t - 0.10 <= tg <= t + 0.30:
                            best = m
                            break
                    if best is None:
                        upcoming = [m for (tg, m) in gt_map if tg > t]
                        best = upcoming[0] if upcoming else None
                    return best

                strikes = fn(audio, prefer_provider=provider)
                all_ons = [(g.time, m) for g in groups for m in g.pitches]
                per.append(score(strikes, melody_gt, all_onsets=all_ons))
            agg = {k: np.mean([p[k] for p in per]) for k in per[0]}
            rows.append((mode + ("+pedal" if use_pedal else ""), name, agg))
    print(f"{'scenario':<14} {'pipeline':<18} {'melody recall':>13} {'offscore':>9} {'(gt onsets)':>11}")
    for mode, name, a in rows:
        print(f"{mode:<14} {name:<18} {a['recall']:>12.0%} {a['offscore']:>9.0f} {a['gt']:>11.0f}")


if __name__ == "__main__":
    run(limit_s=float(sys.argv[1]) if len(sys.argv) > 1 else 40.0)
