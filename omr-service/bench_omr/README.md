# OMR benchmark harness

Renders known scores to clean page images, runs the *production* OMR pipeline
(`oemer_runner.py`, exactly as the server does), and scores the transcription
against the ground-truth pitches.

## Run

    source .venv/bin/activate          # must have oemer + music21 + verovio
    pip install -r requirements-bench.txt
    python -m bench_omr --workdir bench_out

On macOS, SVG->PNG rasterization uses Quick Look (`qlmanage`); if `cairosvg`
is importable it is used instead.

## Metrics

- `pitch_lcs_pct` - ordered pitch accuracy as LCS ratio vs the ground-truth
  note sequence (the headline number).
- `pitch_multiset_pct` - pitch multiset match: whether the same notes exist
  anywhere on the page (isolates ordering misreads).
- `mean_semitone_diff` - mean |GT - OMR| pitch difference on aligned notes.

## Exit status / CI

Exit code is 0 only if every listed case reaches `--threshold` (default 80%)
on `pitch_lcs_pct`. Pass `--json results.json` for machine-readable output.

## Options

    --workdir DIR    artifacts (renders, oemer jobs) land here
    --reuse          reuse previously rendered pages and oemer outputs
    --only name...   run a subset of cases
    --threshold N    pass threshold (percent), default 80

## Adding a case

Add a `BenchCase` in `corpus.py`: a name, the ground-truth pitch list, and a
builder that writes the MusicXML (or point at an existing score file). New
pages and their oemer runs are then produced automatically.