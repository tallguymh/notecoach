from __future__ import annotations

from PIL import Image
import numpy as np


def measure_staff_unit_size(png: str) -> float | None:
    """Median pixel distance between adjacent staff lines across the page."""
    a = np.asarray(Image.open(png).convert("L"))
    rows_dark = (a < 128).sum(axis=1)
    thin = rows_dark > max(40, a.shape[1] * 0.2)
    lines = []
    in_line = False
    for y, on in enumerate(thin):
        if on and not in_line:
            start = y
            in_line = True
        elif not on and in_line:
            lines.append((start + y) / 2)
            in_line = False
    if len(lines) < 5:
        return None
    gaps = [lines[i + 1] - lines[i] for i in range(len(lines) - 1)]
    gaps = sorted(g for g in gaps if 1 <= g <= 120)
    if not gaps:
        return None
    return float(np.median(gaps))