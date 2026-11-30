"""Train NoteNet on synthetic two-hand polyphonic data.

Samples are generated fresh every step, so overfitting to a fixed dataset isn't
possible and variety effectively augments. Frame-level BCE with a positive-class
weight keeps rare simultaneous notes from being ignored.
"""

from __future__ import annotations

import argparse
import time

import numpy as np
import torch
from torch import nn

import data as D
from model import NoteNet, count_params

DEV = "cpu"   # MPS is faster but hits NaN in GRU backward on this torch build


def run() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--steps", type=int, default=6000)
    ap.add_argument("--batch", type=int, default=8)
    ap.add_argument("--lr", type=float, default=1e-3)
    ap.add_argument("--chunk", type=int, default=160)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", default="note_model.pt")
    args = ap.parse_args()

    torch.manual_seed(args.seed)
    np.random.seed(args.seed)
    model = NoteNet().to(DEV)
    print(f"params={count_params(model)} device={DEV}", flush=True)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=args.steps, eta_min=1e-5)
    if DEV == "cpu":
        torch.set_num_threads(max(1, (torch.get_num_threads() // 2)))

    pos_w = torch.tensor([20.0], device=DEV)

    def sample_batch_dev(b: int):
        xs = np.zeros((b, args.chunk, D.N_MELS), dtype=np.float32)
        ys = np.zeros((b, args.chunk, D.N_NOTES), dtype=np.float32)
        mask = np.zeros((b, args.chunk), dtype=np.float32)
        got = 0
        while got < b:
            audio, labels = D.make_sample(seconds=args.chunk * D.HOP / D.SR + 1.5)
            chunks = D.chunkify(audio, labels, chunk=args.chunk)
            if not chunks:
                continue
            np.random.shuffle(chunks)
            for xx, yy in chunks:
                if got >= b:
                    break
                t = xx.shape[0]
                if not np.isfinite(xx).all() or not np.isfinite(yy).all():
                    bad = ~np.isfinite(yy)
                    cols = np.flatnonzero(bad.any(axis=0))[:6]
                    rows = np.flatnonzero(bad.any(axis=1))[:6]
                    print(f"    !BAD yy={yy.shape} badcols={cols.tolist()} rows={rows.tolist()} "
                          f"aud_min={audio.min():.3f} aud_max={audio.max():.3f} "
                          f"audio_nan={np.isnan(audio).any()}", flush=True)
                    print(f"    debug xx={xx.shape} min={xx.min():.4f} max={xx.max():.4f} "
                          f"finite={np.isfinite(xx).all()} audio_max={audio.max():.4f} "
                          f"chunks={len(chunks)}", flush=True)
                xs[got, :t] = xx
                ys[got, :t] = yy
                mask[got, :t] = 1.0
                got += 1
        return (torch.tensor(xs, device=DEV),
                torch.tensor(ys, device=DEV),
                torch.tensor(mask, device=DEV))

    t_run = 0.0
    for step in range(args.steps):
        t0 = time.time()
        x, y, mask = sample_batch_dev(args.batch)
        logits = model(x)                                  # (B,T,88)
        bce = nn.functional.binary_cross_entropy_with_logits(
            logits, y, pos_weight=pos_w, reduction="none")
        note_frames = y.any(dim=-1).float()                # (B,T) frames with sound
        w = mask * (1.0 + 3.0 * note_frames)               # up-weight active frames
        loss = (bce.mean(dim=-1) * w).sum() / w.sum().clamp(min=1.0)
        opt.zero_grad()
        loss.backward()
        nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step()
        sched.step()
        t_run += time.time() - t0
        if step == 0:
            print(f"      loss_nan_calc={bool(torch.isnan(loss).any())} "
                  f"bce_nan={bool(torch.isnan(bce).any())} "
                  f"mask_sum={float(mask.sum()):.1f} y_sum={float(y.sum()):.1f}", flush=True)
        if step % 200 == 0:
            p = torch.sigmoid(logits)
            pred = (p > 0.5).float()
            acc = (pred == y).float().mean().item()
            tp = (pred * y).sum().item()
            fp = (pred * (1 - y)).sum().item()
            fn = ((1 - pred) * y).sum().item()
            print(f"step {step:5d} loss={loss.item():.3f} acc={acc:.3f} "
                  f"pr={(tp/(tp+fp+1e-9)):.3f} re={(tp/(tp+fn+1e-9)):.3f} "
                  f"pmax={float(p.max()):.3f} ({t_run/args.batch:.3f}s/sample)", flush=True)
            t_run = 0.0

    torch.save(model.state_dict(), args.out)
    print(f"saved {args.out}")


if __name__ == "__main__":
    run()