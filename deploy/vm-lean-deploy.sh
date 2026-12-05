#!/usr/bin/env bash
# Deploy the lean NoteCoach api-service to a small cloud VM (2 vCPU / 2 GB RAM /
# 16 GB disk is enough — no Docker, no OMR worker). Run FROM your Mac:
#   ./deploy/vm-lean-deploy.sh <user@vm-ip> [zrok-share-name]
# The VM gets: venv + systemd service on 0.0.0.0:8788, ufw (22+8788), and a
# public zrok share (https://<name>.shares.zrok.io) as a service.
# OMR photo jobs can point at NOTECOACH_OMR_URL=<any docker omr-service> later.
set -euo pipefail

VM="${1:?usage: vm-lean-deploy.sh <user@vm-ip> [zrok-share-name]}"
NAME="${2:-notecoach}"
REPO="$(cd "$(dirname "$0")/.." && pwd)"

echo "== copying code to $VM =="
ssh -o ConnectTimeout=30 "$VM" 'mkdir -p ~/notecoach'
tar cz --exclude='._*' --exclude='.DS_Store' -C "$REPO" api-service prototype deploy/vm-lean-setup.sh 2>/dev/null | ssh -o ConnectTimeout=30 "$VM" 'tar xz -C ~/notecoach'

echo "== running setup on the VM =="
ssh -t "$VM" "cd ~/notecoach && bash deploy/vm-lean-setup.sh '$NAME'"

IP=$(ssh "$VM" 'hostname -I | awk "{print \$1}"')
KEY=$(ssh "$VM" 'grep NOTECOACH_API_KEY ~/notecoach/.env | cut -d= -f2-')
echo
echo "== smoke test against http://$IP:8788 =="
bash "$REPO/deploy/smoke-test.sh" "http://$IP:8788" "$KEY"
echo
echo "== DONE =="
echo "LAN/VM URL:  http://$IP:8788"
echo "public URL:  https://$NAME.shares.zrok.io   (from the VM's zrok-share.log)"
echo "API key:     $KEY"
