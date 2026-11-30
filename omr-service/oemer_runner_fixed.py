"""Entry point that runs Oemer's CLI with a guard against an upstream bug."""

import os
import sys
from pathlib import Path
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
try:
    import sitecustomize  # noqa: F401
except Exception:
    pass

# Patch onnxruntime immediately
try:
    import onnxruntime as ort
    _orig = ort.InferenceSession
    def _patched(*a, **k):
        opts = ort.SessionOptions()
        try:
            opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
        except Exception:
            pass
        k['providers'] = ["CPUExecutionProvider"]
        k['sess_options'] = opts
        return _orig(*a, **k)
    ort.InferenceSession = _patched
    # Also patch oemer.inference if loaded later
    try:
        import oemer.inference as inf
        inf.rt.InferenceSession = _patched
    except Exception:
        pass
except Exception:
    pass

from oemer.ete import main

if __name__ == "__main__":
    sys.exit(main())
