"""Small CNN+GRU note-activity model: log-mel frames -> 88-way per-frame.

Directly consumes a variable-length chunk of frames (B, T, n_mels) -> (B, T, 88)
logits, so there is no per-frame context-window cost at train or inference time;
a causal GRU carries the temporal context. ~190k params, exportable to ONNX for
phones/desktop via ONNX Runtime.
"""

from __future__ import annotations

import torch
import torch.nn as nn

CONTEXT = 0  # legacy placeholder (no explicit context window)
N_MELS = 120
N_NOTES = 88


class NoteNet(nn.Module):
    def __init__(self, n_mels: int = N_MELS, n_notes: int = N_NOTES, hidden: int = 48):
        super().__init__()
        c = 32
        self.convs = nn.Sequential(
            nn.Conv2d(1, c, (3, 3), padding=(1, 1)), nn.BatchNorm2d(c), nn.ReLU(inplace=True),
            nn.Conv2d(c, c, (3, 3), padding=(1, 1)), nn.BatchNorm2d(c), nn.ReLU(inplace=True),
            nn.Conv2d(c, c, (3, 3), padding=(1, 1)), nn.BatchNorm2d(c), nn.ReLU(inplace=True),
        )
        self.mel_proj = nn.Conv1d(c, c, kernel_size=8, stride=8)
        pre = (n_mels // 8) * c
        self.rnn = nn.GRU(input_size=pre, hidden_size=hidden, batch_first=True)
        self.head = nn.Linear(hidden, n_notes)

    def forward(self, x: torch.Tensor, state=None):
        # x: (B, T, n_mels) log-mel frames.
        B, T, F = x.shape
        z = self.convs(x.view(B, 1, T, F))
        z = z.permute(0, 2, 1, 3).reshape(B * T, z.shape[1], F)
        z = self.mel_proj(z)
        z = z.reshape(B, T, -1)
        z, _ = self.rnn(z, state)
        return self.head(z)


def count_params(m: nn.Module) -> int:
    return sum(p.numel() for p in m.parameters())