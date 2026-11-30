import os
os.environ["ORT_DISABLE_ALL"] = "1"
os.environ["OMP_NUM_THREADS"] = "1"
os.environ["OPENBLAS_NUM_THREADS"] = "1"

try:
    import onnxruntime as ort
    _orig = ort.InferenceSession
    def _patched(*args, **kwargs):
        opts = ort.SessionOptions()
        try:
            opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
            opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
            opts.enable_mem_pattern = False
            opts.enable_cpu_mem_arena = False
        except Exception:
            pass
        kwargs['providers'] = ["CPUExecutionProvider"]
        kwargs['sess_options'] = opts
        return _orig(*args, **kwargs)
    ort.InferenceSession = _patched
except Exception:
    pass
