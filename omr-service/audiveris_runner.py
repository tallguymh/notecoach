"""Audiveris execution for NoteCoach.

Audiveris is the stronger of the two engines available here: on rendered test
pages it transcribes essentially every note, where Oemer is markedly worse.
It is a Java application, so it is treated as an *optional* runtime dependency
and discovered at call time. Three ways to provide it, in priority order:

1. ``NOTECOACH_AUDIVERIS_CMD`` - an explicit command, e.g. a path to the jar.
2. A local install at ``/opt/audiveris/bin/Audiveris`` (or ``$AUDIVERIS_HOME``).
3. The ``audiveris:5.11.0`` Docker image, if a usable Docker daemon is present.

When none of those are available the caller falls back to Oemer, so the service
still works on a machine that only has the Python stack installed.
"""

from __future__ import annotations

import copy
import os
import shutil
import subprocess
from dataclasses import dataclass
from pathlib import Path

# Audiveris fails on very large images in the curve-tracking stage unless this
# is lifted, and it refuses to build a staff whose interline is under 2px.
CONSTANTS = (
    "org.audiveris.omr.step.LoadStep.maxPixelCount=0",
    "org.audiveris.omr.sheet.ScaleBuilder.minInterline=2",
)

DOCKER_IMAGE = "audiveris:5.11.0"
DEFAULT_JAR = "/opt/audiveris/lib/audiveris.jar"

# Audiveris ships as a jpackage "app image": a self-contained directory holding
# `bin/Audiveris` plus a bundled JRE. The official builds are per-OS and
# per-architecture, and the Linux x86-64 one cannot run on an Apple Silicon Mac
# directly, so on macOS we mount a copy into the container. Point this at the
# directory that contains `bin/Audiveris`:
#
#     NOTECOACH_AUDIVERIS_HOST_DIR=/path/to/audiveris
#
# In a container image, bake the distribution to /opt/audiveris instead and no
# configuration is needed.
CONTAINER_MOUNTPOINT = "/opt/audiveris"


def _host_distribution() -> Path | None:
    raw = os.environ.get("NOTECOACH_AUDIVERIS_HOST_DIR")
    if not raw:
        return None
    path = Path(raw)
    if (path / "bin" / "Audiveris").exists():
        return path
    return None


@dataclass
class Result:
    available: bool
    musicxml: Path | None
    detail: str
    musicxmls: list[Path] | None = None


def _local_cmd() -> list[str] | None:
    explicit = os.environ.get("NOTECOACH_AUDIVERIS_CMD")
    if explicit:
        return explicit.split()
    home = os.environ.get("AUDIVERIS_HOME", "/opt/audiveris")
    for candidate in (Path(home) / "bin" / "Audiveris", Path(home) / "bin" / "audiveris.sh"):
        if candidate.exists() and os.access(candidate, os.X_OK):
            return [str(candidate)]
    jar = Path(os.environ.get("NOTECOACH_AUDIVERIS_JAR", DEFAULT_JAR))
    if jar.exists():
        java = shutil.which("java")
        if java:
            return [java, "-jar", str(jar)]
    return None


def _docker_cmd() -> list[str] | None:
    docker = shutil.which("docker")
    if not docker:
        return None
    # Either a baked-in distribution inside the image, or a host copy mounted
    # in. The stock audiveris image on its own contains no Audiveris at all, so
    # without one of these there is nothing to execute.
    if not _host_distribution() and not Path(CONTAINER_MOUNTPOINT, "bin", "Audiveris").exists():
        return None
    try:
        probe = subprocess.run([docker, "image", "inspect", DOCKER_IMAGE],
                               capture_output=True, timeout=20)
    except (OSError, subprocess.SubprocessError):
        return None
    if probe.returncode != 0:
        return None
    return [docker]


def available() -> bool:
    return _local_cmd() is not None or _docker_cmd() is not None


def _run_local(cmd: list[str], images: list[Path], out_dir: Path, timeout: int) -> Result:
    argv = cmd + [
        "-batch", "-export",
        *[a for c in CONSTANTS for a in ("-constant", c)],
        "-output", str(out_dir),
        *images,
    ]
    proc = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
    return _collect(proc, out_dir)


def _run_docker(docker: list[str], images: list[Path], out_dir: Path, timeout: int) -> Result:
    in_dir = out_dir.parent / "audiveris_in"
    in_dir.mkdir(parents=True, exist_ok=True)
    for src in images:
        shutil.copy2(src, in_dir / src.name)
    # Patterns are expanded inside the container: a host-side glob would not
    # expand through `sh -c` and would otherwise be passed through literally.
    # The glob must be absolute in container space. `in_dir` is mounted *as*
    # /input, so the images sit directly in /input.
    inner = (
        f"{CONTAINER_MOUNTPOINT}/bin/Audiveris -batch -export "
        + " ".join(f"-constant {c}" for c in CONSTANTS)

        + " -output /output /input/*.png"
    )
    argv = docker + [
        "run", "--rm", "--platform", "linux/amd64", "--memory=6g",
        "-v", f"{in_dir}:/input", "-v", f"{out_dir}:/output",
    ]
    host_dist = _host_distribution()
    if host_dist is not None:
        argv += ["-v", f"{host_dist}:{CONTAINER_MOUNTPOINT}:ro"]
    argv += ["--entrypoint", "sh", DOCKER_IMAGE, "-c", inner]
    proc = subprocess.run(argv, capture_output=True, text=True, timeout=timeout)
    return _collect(proc, out_dir)


def _collect(proc: subprocess.CompletedProcess, out_dir: Path) -> Result:
    xmls = sorted(out_dir.rglob("*.mxl")) + sorted(out_dir.rglob("*.musicxml"))
    # Audiveris logs to stdout, not stderr.
    log = (proc.stdout or "") + (proc.stderr or "")
    if proc.returncode != 0 or not xmls:
        return Result(False, None, (log or "no MusicXML produced")[-1200:])
    return Result(True, xmls[0], log[-1200:], xmls)


def _minimal_score(parsed: list, depth: int):
    """Last-resort reconstruction: keep pitches and rhythms, drop the rest.

    The full MusicXML exporter also walks voices, ties, clefs and print hints,
    and one structural quirk in a dense piano page can abort it mid-write. A page
    of plain notes in the right order is worth far more to a practice session
    than no page at all.
    """
    from music21 import stream

    out = stream.Score()
    for part_index in range(depth):
        part = stream.Part()
        cursor = 0.0
        for score in parsed:
            if part_index >= len(score.parts):
                continue
            for measure in score.parts[part_index].getElementsByClass(stream.Measure):
                for element in measure.notesAndRests:
                    element = copy.deepcopy(element)
                    element.offset = cursor
                    part.append(element)
                    cursor += float(element.quarterLength)
        if len(part.notes):
            out.append(part)
    return out


def merge_systems(paths: list[Path]) -> Path | None:
    """Stitch per-system MusicXML into one continuous score.

    Audiveris in batch mode treats each input image as its own book and emits
    one file per system, so taking the first file would silently transcribe only
    the top line of the page. Passing the whole directory instead does not work
    either -- Audiveris reports "Created scores: []" and writes an empty book.

    Each system is one line of the same piece, so the systems are concatenated
    measure by measure. Systems are merged *by part index* rather than
    flattened, so a two-staff system keeps its upper and lower parts as two
    parts instead of interleaving them into one staff.
    """
    from music21 import converter, stream

    if not paths:
        return None
    parsed = []
    for path in paths:
        try:
            parsed.append(converter.parse(str(path)))
        except Exception:  # noqa: BLE001 - skip an unreadable system
            continue
    if not parsed:
        return None
    if len(parsed) == 1:
        return paths[0]

    depth = max(len(s.parts) for s in parsed)
    merged = stream.Score()
    for part_index in range(depth):
        out_part = stream.Part()
        number = 0
        pending_pickup = True
        for score in parsed:
            if part_index >= len(score.parts):
                continue
            for measure in score.parts[part_index].getElementsByClass(stream.Measure):
                # Deep-copy: a MusicXML element cannot be reparented, so
                # appending the original would mutate the parsed source.
                copy_of = copy.deepcopy(measure)
                # Every system numbers its own measures from 1. Carried into the
                # merged part verbatim, the result has duplicate and
                # out-of-order numbers, and music21 then derives inconsistent
                # measure offsets while exporting and can abort. Renumber the
                # page as one continuous run, keeping only a leading pickup.
                if pending_pickup and str(copy_of.number) == "0":
                    pending_pickup = False
                else:
                    number += 1
                    copy_of.number = number
                out_part.append(copy_of)
        if len(out_part.getElementsByClass(stream.Measure)):
            merged.append(out_part)
    if not merged.parts:
        return None
    out_path = paths[0].parent / "merged.musicxml"
    try:
        merged.write("musicxml", fp=str(out_path))
    except Exception:  # noqa: BLE001 - degrade instead of losing the page
        fallback = _minimal_score(parsed, depth)
        if not fallback.parts:
            return None
        fallback.write("musicxml", fp=str(out_path))
    return out_path


def default_timeout() -> int:
    """Per-page OMR budget, overridable for slow runners.

    Cost scales with systems per page, and under amd64 emulation a busy system
    can take minutes, so the default leaves headroom rather than failing a page
    that would have finished.
    """
    try:
        return max(60, int(os.environ.get("NOTECOACH_AUDIVERIS_TIMEOUT", "1800")))
    except ValueError:
        return 1800


def transcribe(images: list[Path], out_dir: Path, timeout: int | None = None) -> Result:
    """Transcribe prepared per-system images. Never raises."""
    if timeout is None:
        timeout = default_timeout()
    out_dir.mkdir(parents=True, exist_ok=True)
    if not images:
        return Result(False, None, "no prepared system images")
    try:
        cmd = _local_cmd()
        if cmd is not None:
            return _run_local(cmd, images, out_dir, timeout)
        docker = _docker_cmd()
        if docker is not None:
            return _run_docker(docker, images, out_dir, timeout)
    except subprocess.TimeoutExpired:
        return Result(False, None, f"Audiveris timed out after {timeout}s")
    except (OSError, subprocess.SubprocessError) as exc:
        return Result(False, None, f"Audiveris could not run: {exc}")
    return Result(False, None, "Audiveris runtime not available")
