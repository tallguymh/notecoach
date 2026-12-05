#!/usr/bin/env bash
# Runs ON the Raspberry Pi. Public share of the NoteCoach API via zrok
# (no domain needed):  https://<name>.share.zrok.io -> http://127.0.0.1:8788
# One-time setup:  zrok enable <token>   (token from https://zrok.io after signup)
# Usage: ./pi-zrok.sh [reserved-name]     default name: notecoach
set -euo pipefail
NAME="${1:-notecoach}"
cd ~
command -v zrok >/dev/null || { echo "install zrok first: https://docs.zrok.io/docs/getting-started/" >&2; exit 1; }
zrok status >/dev/null 2>&1 || { echo "run first: zrok enable <your-token>" >&2; exit 1; }

# Reserve a stable public name (idempotent) and share it as a systemd service.
if ! zrok reserved 2>/dev/null | grep -q "$NAME"; then
  zrok reserve public 127.0.0.1:8788 --name "$NAME" || true
fi

sudo tee /etc/systemd/system/zrok-share.service >/dev/null <<EOF
[Unit]
Description=zrok public share $NAME -> NoteCoach API
After=network-online.target notecoach-api.service
Wants=network-online.target

[Service]
Type=simple
User=pi
ExecStart=/usr/local/bin/zrok share public --headless http://127.0.0.1:8788
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
EOF
# stop the cloudflared quick tunnel so only one public URL is active
sudo systemctl stop cloudflared-quick 2>/dev/null || true
sudo systemctl disable cloudflared-quick 2>/dev/null || true
sudo systemctl daemon-reload
sudo systemctl enable --now zrok-share
sleep 5
sudo journalctl -u zrok-share --no-pager -n 6
echo
echo "App Settings -> Server URL:  https://$NAME.share.zrok.io"
