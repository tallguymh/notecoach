"""Export the trained NoteNet to ONNX and verify ORT parity."""

from __future__ import annotations

import argparse

import numpy as np
import onnxruntime as ort
import torch

from model import NoteNet, N_MELS, N_NOTES


def run() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--ckpt", default="note_model.pt")
    ap.add_argument("--out", default="note_model.onnx")
    args = ap.parse_args()

    net = NoteNet()
    net.load_state_dict(torch.load(args.ckpt, weights_only=True))
    net.eval()

    dummy = torch.randn(1, 1, N_MELS, dtype=torch.float32)
    torch.onnx.export(
        net, (dummy,),
        args.out,
        input_names=["feats"], output_names=["note_probs"],
        dynamic_axes={"feats": {0: "B", 1: "T"}, "note_probs": {0: "B", 1: "T"}},
        opset_version=17,
    )
    print(f"exported {args.out}")

    sess = ort.InferenceSession(args.out, providers=["CPUExecutionProvider"])
    inp = torch.randn(2, 5, N_MELS, dtype=torch.float32)
    with torch.no_grad():
        ref = net(inp)
    got = sess.run(["note_probs"], {"feats": inp.numpy()})[0]
    err = float(np.abs(got - ref.numpy()).max())
    print(f"max |ort - torch| = {err:.6f}")
    assert err < 1e-4, "ONNX/Torch mismatch"


if __name__ == "__main__":
    run()