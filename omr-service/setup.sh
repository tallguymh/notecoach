#!/usr/bin/env bash
# One-command setup for the NoteCoach OMR service on macOS (Apple Silicon or Intel).
# Oemer requires CPython 3.9-3.11; the stock Homebrew python (3.13+/3.14) will NOT work.
set -euo pipefail
cd "$(dirname "$0")"

for bin in python3.11 "$HOME/.local/bin/python3.11"; do
    if [ -x "$bin" ]; then PY="$bin"; break; fi
done
if [ -z "${PY:-}" ]; then
    echo "Python 3.11 not found. Install it (e.g. 'brew install python@3.11' or 'uv python install 3.11')." >&2
    exit 1
fi
command -v uv >/dev/null 2>&1 || { echo "uv not found (https://docs.astral.sh/uv/)." >&2; exit 1; }

uv venv --python "$PY" .venv
uv pip install --python .venv/bin/python -r requirements.txt
uv pip install --python .venv/bin/python oemer==0.1.8 --no-deps

.venv/bin/python -c 'import onnxruntime, cv2, music21, fastapi; import oemer; print("deps OK")'