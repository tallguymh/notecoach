#!/usr/bin/env bash
# Deploy NoteCoach to the Oracle VM once it is up.
# Usage: ./deploy/oci-deploy.sh <public-ip>
# Copies the server bundle over SSH, runs setup-vm.sh (twice — Docker group
# needs a fresh login between install and use), then smoke-tests the public URL.
set -euo pipefail

IP="${1:?usage: oci-deploy.sh <public-ip>}"
REPO="$(cd "$(dirname "$0")/.." && pwd)"
SSH="ssh -i ~/.ssh/id_ed25519 -o StrictHostKeyChecking=accept-new ubuntu@$IP"
SCP="scp -i ~/.ssh/id_ed25519 -o StrictHostKeyChecking=accept-new"

echo "== copying server bundle to $IP =="
$SSH 'mkdir -p ~/notecoach'
$SCP -r "$REPO/api-service" "$REPO/omr-service" "$REPO/deploy" ubuntu@$IP:~/notecoach/

echo "== running setup-vm.sh (run 1: installs Docker) =="
$SSH 'cd ~/notecoach && chmod +x deploy/*.sh && bash deploy/setup-vm.sh' || true

echo "== running setup-vm.sh (run 2: after docker group applies) =="
$SSH 'cd ~/notecoach && sudo -n true 2>/dev/null; newgrp docker <<EOF
cd ~/notecoach && bash deploy/setup-vm.sh
EOF' || $SSH 'cd ~/notecoach && sg docker -c "bash deploy/setup-vm.sh"'

echo "== smoke test against http://$IP:8788 =="
API_KEY=$($SSH 'grep -E "^NOTECOACH_API_KEY=" ~/notecoach/deploy/.env | cut -d= -f2-')
echo "API key: $API_KEY"
bash "$REPO/deploy/smoke-test.sh" "http://$IP:8788" "$API_KEY"

echo
echo "== DONE =="
echo "App Settings -> Server URL:  http://$IP:8788"
echo "App Settings -> API key:     $API_KEY"
