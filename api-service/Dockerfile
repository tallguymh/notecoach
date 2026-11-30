# NoteCoach cloud backend (songs library + transcription/grading).
# Run alongside omr-service with docker-compose; see deploy/README.md.
# Heavy CPU (Basic Pitch, faster-whisper) but no GPU required.
FROM python:3.11-slim

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        build-essential \
        libsndfile1 \
        ffmpeg \
    && rm -rf /var/lib/apt/lists/*

COPY api-service/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# prototype/ (synth, matcher, smf, speech_matcher) is imported at runtime.
COPY prototype/ ./prototype/
COPY api-service/server.py ./server.py

ENV PYTHONPATH=/app/prototype:/app
ENV PORT=8788
# Path the omr-service container answers on inside the compose network.
ENV NOTECOACH_OMR_URL=http://omr-service:8787
ENV NOTECOACH_LIBRARY_DIR=/data/library

VOLUME /data

EXPOSE 8788

CMD ["sh", "-c", "uvicorn server:app --host 0.0.0.0 --port $PORT"]