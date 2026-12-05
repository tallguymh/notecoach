#!/usr/bin/env bash
# Runs ON the Raspberry Pi. Public share of the NoteCoach API via zrok v2
# (no domain needed):  https://<id>.shares.zrok.io -> http://127.0.0.1:8788
# One-time: install zrok2 binary as /usr/local/bin/zrok and `zrok enable <token>`
#           (token from https://zrok.io). The share id is stable while reserved
#           by the running share; read it from `tail ~/zrok-share.log` or the
#           service journal.
# Usage: ./pi-zrok.sh
set -euo pipefail
cd ~
command -v zrok >/dev/null || { echo "install zrok first: https://docs.zrok.io" >&2; exit 1; }
zrok status >/dev/null 2>&1 || { echo "run first: zrok enable <your-token>" >&2; exit 1; }

sudo tee /etc/systemd/system/zrok-share.service >/dev/null <<'EOF'
[Unit]
Description=zrok public share -> NoteCoach API (:8788)
After=network-online.target notecoach-api.service
Wants=network-online.target

[Service]
Type=simple
User=pi
ExecStart=/usr/local/bin/zrok share public --headless http://127.0.0.1:8788
Restart=always
RestartSec=10
StandardOutput=append:/home/pi/zrok-share.log
StandardError=append:/home/pi/zrok-share.log

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl stop cloudflared-quick 2>/dev/null || true
sudo systemctl disable cloudflared-quick 2>/dev/null || true
sudo systemctl daemon-reload
sudo systemctl enable --now zrok-share
sleep 8
sudo journalctl -u zrok-share --no-pager -n 4
echo
echo "Share URL (also in ~/zrok-share.log):"
grep -oE "https://[a-z0-9]+\.shares\.zrok\.io" ~/zrok-share.log | tail -1
echo "App Settings -> Server URL = that URL"
