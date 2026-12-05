#!/usr/bin/env bash
# Runs ON the Raspberry Pi. Sets up a STABLE Cloudflare named tunnel:
#   https://api.<DOMAIN>  ->  http://127.0.0.1:8788
# Prereqs (one time):
#   1. Domain registered and added to your Cloudflare account (change its
#      nameservers to the two Cloudflare nameservers shown on the domain's
#      Overview page).
#   2. ~/cloudflared tunnel login   -> opens an authorize URL; open it in ANY
#      browser, sign in to Cloudflare, pick the domain. Leaves cert.pem in
#      ~/.cloudflared/.
# Usage: ./pi-tunnel-named.sh <domain>     e.g. ./pi-tunnel-named.sh example.tech
set -euo pipefail
DOMAIN="${1:?usage: pi-tunnel-named.sh <domain>}"
HOST="api.$DOMAIN"

cd ~
[ -x ./cloudflared ] || { curl -fsSL -o cloudflared https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64 && chmod +x cloudflared; }
[ -f ~/.cloudflared/cert.pem ] || { echo "run first: ./cloudflared tunnel login" >&2; exit 1; }

# Create tunnel once (idempotent).
if [ ! -f ~/.cloudflared/notecoach.json ]; then
  ./cloudflared tunnel create notecoach
  cp ~/.cloudflared/$(./cloudflared tunnel list --output json | python3 -c 'import json,sys; print([t["id"] for t in json.load(sys.stdin) if t["name"]=="notecoach"][0])').json ~/.cloudflared/notecoach.json 2>/dev/null || true
fi
TID=$(./cloudflared tunnel list --output json | python3 -c 'import json,sys; print([t["id"] for t in json.load(sys.stdin) if t["name"]=="notecoach"][0])')

# Config: hostname -> local API. cloudflared auto-creates the CNAME DNS record.
mkdir -p ~/.cloudflared
cat > ~/.cloudflared/config.yml <<EOF
tunnel: $TID
credentials-file: /home/pi/.cloudflared/$TID.json
ingress:
  - hostname: $HOST
    service: http://127.0.0.1:8788
  - service: http_status:404
EOF

# Replace the quick tunnel with the named one.
sudo systemctl stop cloudflared-quick 2>/dev/null || true
sudo systemctl disable cloudflared-quick 2>/dev/null || true
sudo tee /etc/systemd/system/cloudflared-named.service >/dev/null <<EOF
[Unit]
Description=Cloudflare named tunnel $HOST -> notecoach api
After=network-online.target notecoach-api.service
Wants=network-online.target

[Service]
Type=simple
User=pi
ExecStart=/home/pi/cloudflared tunnel run notecoach
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable --now cloudflared-named
sleep 8
echo
echo "== tunnel status =="
./cloudflared tunnel info notecoach 2>/dev/null | head -5 || true
sudo journalctl -u cloudflared-named --no-pager -n 5
echo
echo "== check from the Pi itself =="
curl -fsS -m 10 "https://$HOST/health" && echo
echo
echo "App Settings -> Server URL:  https://$HOST"
