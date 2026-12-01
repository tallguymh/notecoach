"""Rewrite Oemer's onnxruntime session setup to be CPU-friendly and robust.

Upstream ``oemer/inference.py`` builds the session with the default providers,
which on this image means it tries CUDA first and can enable graph
optimizations / the CPU memory arena that make a short-lived batch process
allocate far more memory than it needs.

The target line lives *inside* the ``else:`` branch and is indented eight
spaces::

        sess = rt.InferenceSession(onnx_path, providers=providers)

An earlier version of this script used a four-space ``old`` string. Because
``str.replace`` is not line-aware, that matched the trailing four spaces of the
eight-space indent and spliced the replacement in at the wrong column, turning
the file into an ``IndentationError`` that made every Oemer run crash on import
(the service then fell back to the slower Audiveris for every page).

We now anchor on whole lines and reuse the captured indentation, so the
replacement can never shift the surrounding block.
"""

import importlib.util
import os
import re
import sys

# Resolve the installed oemer package instead of hardcoding a site-packages
# path: the Docker image uses /usr/local, GitHub's setup-python uses the
# toolcache, a local venv uses its own lib dir.
_spec = importlib.util.find_spec("oemer")
if _spec is None or not _spec.submodule_search_locations:
    print("patch_inference: oemer is not installed in this interpreter", file=sys.stderr)
    sys.exit(1)
path = os.path.join(list(_spec.submodule_search_locations)[0], "inference.py")
try:
    with open(path) as f:
        source = f.read()
except OSError as exc:
    print(f"patch_inference: cannot read {path}: {exc}", file=sys.stderr)
    sys.exit(1)

pattern = re.compile(
    r"^(?P<indent>[ \t]+)sess = rt\.InferenceSession\(onnx_path, providers=providers\)[ \t]*$",
    re.MULTILINE,
)


def _replacement(match: "re.Match[str]") -> str:
    ind = match.group("indent")
    return (
        f"{ind}_ort = rt\n"
        f"{ind}opts = _ort.SessionOptions()\n"
        f"{ind}try:\n"
        f"{ind}    opts.graph_optimization_level = _ort.GraphOptimizationLevel.ORT_DISABLE_ALL\n"
        f"{ind}    opts.execution_mode = _ort.ExecutionMode.ORT_SEQUENTIAL\n"
        f"{ind}    opts.enable_mem_pattern = False\n"
        f"{ind}    opts.enable_cpu_mem_arena = False\n"
        f"{ind}except Exception:\n"
        f"{ind}    pass\n"
        f"{ind}sess = rt.InferenceSession(onnx_path, sess_options=opts, providers=['CPUExecutionProvider'])"
    )


patched, count = pattern.subn(_replacement, source)
if count:
    with open(path, "w") as f:
        f.write(patched)
    print(f"patch_inference: patched {count} site(s)")
else:
    # Either applied already, or upstream changed the line. Fail loudly only if
    # the file is not in a state we recognise, so a broken build cannot ship a
    # silently-crippled Oemer again.
    if "sess_options=opts" not in source:
        print("patch_inference: target line not found; upstream changed", file=sys.stderr)
        sys.exit(1)
    print("patch_inference: already patched")

# Guard rail: refuse to let the build finish with a syntactically broken
# inference.py. This is exactly the failure that shipped once already (an
# IndentationError that made every Oemer run die on import).
import py_compile  # noqa: E402

try:
    py_compile.compile(path, doraise=True)
except py_compile.PyCompileError as exc:
    print(f"patch_inference: patched file does not compile: {exc}", file=sys.stderr)
    sys.exit(1)
print("patch_inference: inference.py compiles cleanly")
