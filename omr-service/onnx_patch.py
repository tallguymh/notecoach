# Patch applied at import time
import os
import sys

os.environ["ORT_DISABLE_ALL"] = "1"

try:
    import onnxruntime as ort
    _orig = ort.InferenceSession

    def _patched(*args, **kwargs):
        opts = ort.SessionOptions()
        try:
            opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
        except Exception:
            pass
        try:
            opts.enable_mem_pattern = False
            opts.enable_cpu_mem_arena = False
        except Exception:
            pass
        # Force CPU providers
        kwargs['providers'] = ["CPUExecutionProvider"]
        kwargs['sess_options'] = opts
        return _orig(*args, **kwargs)

    ort.InferenceSession = _patched
except Exception:
    pass
