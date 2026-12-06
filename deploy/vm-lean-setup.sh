#!/usr/bin/env bash
# Runs ON the small VM (Debian/Ubuntu). Installs the lean api-service as a
# systemd service plus a public zrok share. Usage: ./vm-lean-setup.sh [zrok-name]
set -euo pipefail
NAME="${1:-notecoach}"
APP_DIR="$HOME/notecoach"
cd "$APP_DIR"

sudo apt-get update -qq
sudo apt-get install -y -qq python3-venv python3-pip ufw curl ca-certificates >/dev/null

# zrok binary (for the public share)
if ! command -v zrok >/dev/null; then
  curl -fsSL -o /tmp/zrok.tgz https://github.com/openziti/zrok/releases/download/v2.0.11/zrok_2.0.11_linux_$(dpkg --print-architecture | sed 's/arm64/arm64/;s/amd64/amd64/').tar.gz
  tar xzf /tmp/zrok.tgz -C /tmp && sudo cp /tmp/zrok2 /usr/local/bin/zrok && sudo chmod +x /usr/local/bin/zrok
fi
# NOTE: zrok account must be enabled on this VM: zrok enable <token> (once, interactively)

python3 -m venv .venv
./.venv/bin/pip install -q --upgrade pip
./.venv/bin/pip install -q -r api-service/requirements-pi.txt

if [ ! -f .env ]; then
  KEY=$(python3 -c "import secrets; print('nc_' + secrets.token_hex(24))")
  printf 'NOTECOACH_API_KEY=%s\nNOTECOACH_SINGLE_SESSION=1\nNOTECOACH_MAX_SESSIONS=4\n' "$KEY" > .env
  chmod 600 .env
fi

sudo tee /etc/systemd/system/notecoach-api.service >/dev/null <<EOF
[Unit]
Description=NoteCoach API (lean)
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

sudo tee /etc/systemd/system/zrok-share.service >/dev/null <<EOF
[Unit]
Description=zrok public share -> NoteCoach API
After=network-online.target notecoach-api.service
Wants=network-online.target

[Service]
Type=simple
User=$USER
ExecStart=/usr/local/bin/zrok share public --headless http://127.0.0.1:8788
Restart=always
RestartSec=10
StandardOutput=append:$APP_DIR/zrok-share.log
StandardError=append:$APP_DIR/zrok-share.log

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable zrok-share || echo "zrok not enabled yet — run: zrok enable <token>, then: sudo systemctl start zrok-share"

sudo ufw allow 22/tcp >/dev/null 2>&1 || true
sudo ufw allow 8788/tcp >/dev/null 2>&1 || true
sudo ufw --force enable >/dev/null 2>&1 || true

sleep 3
curl -fsS -m 5 http://127.0.0.1:8788/health && echo
echo "API key: $(grep NOTECOACH_API_KEY .env | cut -d= -f2-)"
echo "zrok share URL (after 'zrok enable <token>' + service start): grep shares.zrok.io $APP_DIR/zrok-share.log"
