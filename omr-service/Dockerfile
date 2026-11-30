# NoteCoach OMR service — self-hosted, or a single container on any cloud
# provider that serves Docker images (Oracle Always Free / Railway / Fly.io).
#
# The image is linux/amd64 and always will be: Audiveris, the primary OCR
# engine, ships only as an x86-64 Linux binary. On Apple Silicon Docker still
# runs it, under emulation, just slowly (see NOTECOACH_AUDIVERIS_TIMEOUT).
#
# Oemer requires CPython 3.9–3.11 and its PyPI metadata hard-depends on
# onnxruntime-gpu, so it is installed with --no-deps on top of the CPU stack
# in requirements.txt (same approach as setup.sh).

# Stage 1: fetch the pinned Audiveris app-image and unpack it.
#
# Audiveris publishes a self-contained jpackage app-image: the JRE ships inside
# it (lib/runtime), so the container needs no system Java and no extra runtime
# packages. The checksum is pinned so a retagged or replaced release cannot
# silently change what the service recognises music with.
#
# No platform pin here: dpkg-deb only unpacks files, so this stage is cheap on
# a native arm64 builder and the amd64 binary is carried over by COPY.
FROM debian:bookworm-slim AS audiveris
ARG AUDIVERIS_VERSION=5.11.0
ARG AUDIVERIS_SHA256=ae714594f40e54b1a4951fc3f914f08ae38fe5d07b7f2283b1a904fdb6e0a318
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL -o /tmp/audiveris.deb \
        "https://github.com/Audiveris/audiveris/releases/download/${AUDIVERIS_VERSION}/Audiveris-${AUDIVERIS_VERSION}-ubuntu22.04-x86_64.deb" \
    && echo "${AUDIVERIS_SHA256}  /tmp/audiveris.deb" | sha256sum -c - \
    && dpkg-deb -x /tmp/audiveris.deb /tmp/aud \
    && rm /tmp/audiveris.deb

FROM --platform=linux/amd64 python:3.11-slim

WORKDIR /app

# scipy/scikit-learn 1.x wheels may need a compiler on slim images; libgl
# is only needed if someone swaps in opencv-python over the headless build.
#
# libgtk-3-0 looks wrong for a headless service but is required: Audiveris
# registers its GTK toolkit through JNA during start-up even under -batch, and
# exits immediately with UnsatisfiedLinkError if the library is absent. Headless
# AWT does not prevent it. This is the one GUI library it needs; no display or
# X server is involved.
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        build-essential \
        libgtk-3-0 \
    && rm -rf /var/lib/apt/lists/*

# Installed at the mountpoint audiveris_runner already looks for, so the service
# finds Audiveris with no extra environment configuration.
COPY --from=audiveris /tmp/aud/opt/audiveris /opt/audiveris

COPY omr-service/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt \
    && pip install --no-cache-dir oemer==0.1.8 --no-deps
COPY omr-service/patch_inference.py /tmp/patch_inference.py
RUN python3 /tmp/patch_inference.py


COPY omr-service/server.py omr-service/oemer_runner.py omr-service/oemer_runner_fixed.py omr-service/sitecustomize.py ./
COPY omr-service/sheet_prep.py omr-service/quality_gate.py omr-service/audiveris_runner.py ./
# validation.py is imported by server.py: it is what lets a structurally
# impossible reading (a staff with no clef) be detected and the other engine tried.
COPY omr-service/validation.py ./
COPY omr-service/consensus.py ./
COPY omr-service/sitecustomize.py ./

ENV PORT=8787
ENV NOTECOACH_JOB_DIR=/data/jobs
# Generous by default: OMR cost scales with systems per page, and under amd64
# emulation each system can take minutes. Raise further on slow runners.
ENV NOTECOACH_AUDIVERIS_TIMEOUT=1800
EXPOSE 8787

CMD ["sh", "-c", "uvicorn server:app --host 0.0.0.0 --port $PORT"]