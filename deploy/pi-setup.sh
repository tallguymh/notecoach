#!/usr/bin/env bash
# Runs ON the Raspberry Pi (over SSH). Installs a lean venv and a systemd
# service that serves the NoteCoach api on 0.0.0.0:8788.
# Prereq on the Pi: sudo apt-get install -y python3-venv python3-pip (once).
set -euo pipefail
APP_DIR="$HOME/notecoach"
cd "$APP_DIR"

python3 -m venv .venv
./.venv/bin/pip install -q --upgrade pip
./.venv/bin/pip install -q -r api-service/requirements-pi.txt

# API key: reuse existing, else generate.
if [ ! -f .env ]; then
  KEY=$(python3 -c "import secrets; print('nc_' + secrets.token_hex(24))")
  printf 'NOTECOACH_API_KEY=%s\n' "$KEY" > .env
  chmod 600 .env
fi

sudo tee /etc/systemd/system/notecoach-api.service >/dev/null <<EOF
[Unit]
Description=NoteCoach API (lean, Pi)
After=network.target

[Service]
Type=simple
User=$USER
WorkingDirectory=$APP_DIR/api-service
EnvironmentFile=$APP_DIR/.env
ExecStart=$APP_DIR/.venv/bin/uvicorn server:app --host 0.0.0.0 --port 8788
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable --now notecoach-api
sleep 3
sudo systemctl --no-pager --full status notecoach-api | head -8 || true
echo
echo "local health check:"
curl -fsS -m 5 http://127.0.0.1:8788/health && echo
echo "API key (also in $APP_DIR/.env): $(grep NOTECOACH_API_KEY .env | cut -d= -f2-)"
