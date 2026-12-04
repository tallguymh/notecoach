#!/usr/bin/env bash
# Deploy the NoteCoach api-service to a Raspberry Pi on the LAN (no Docker).
# Usage: ./deploy/pi-deploy.sh <pi-user@pi-host>   e.g.  ./deploy/pi-deploy.sh pi@10.30.106.50
# Copies api-service + prototype over SSH, runs pi-setup.sh there (venv +
# systemd service on 0.0.0.0:8788), then smoke-tests from this Mac.
#
# Public HTTPS (optional, for the CAC "public deploy"): on the Pi run
#   sudo apt-get install -y cloudflared   # or the .deb from cloudflare
#   cloudflared tunnel --url http://127.0.0.1:8788
# and use the printed https://*.trycloudflare.com URL in the app.
set -euo pipefail

PI="${1:?usage: pi-deploy.sh <pi-user@host>}"
REPO="$(cd "$(dirname "$0")/.." && pwd)"

echo "== copying code to $PI =="
ssh "$PI" 'mkdir -p ~/notecoach'
scp -r "$REPO/api-service" "$REPO/prototype" "$REPO/deploy/pi-setup.sh" "$PI:~/notecoach/"
# pi-setup.sh lands in deploy/ — move it to the app dir root for simplicity
ssh "$PI" 'mv ~/notecoach/deploy/pi-setup.sh ~/notecoach/ 2>/dev/null || true; chmod +x ~/notecoach/pi-setup.sh'

echo "== running setup on the Pi (installs venv, systemd service) =="
ssh -t "$PI" 'cd ~/notecoach && bash pi-setup.sh'

PI_IP=$(ssh "$PI" 'hostname -I | awk "{print \$1}"')
KEY=$(ssh "$PI" 'grep NOTECOACH_API_KEY ~/notecoach/.env | cut -d= -f2-')
echo
echo "== smoke test against http://$PI_IP:8788 =="
bash "$REPO/deploy/smoke-test.sh" "http://$PI_IP:8788" "$KEY"

echo
echo "== DONE =="
echo "App Settings -> Server URL:  http://$PI_IP:8788   (phone must be on the same WiFi)"
echo "App Settings -> API key:     $KEY"
