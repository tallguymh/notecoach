# Patch oemer.inference to force CPU and no graph optimization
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
except Exception:
    pass
