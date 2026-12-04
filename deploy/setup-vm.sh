#!/bin/bash
# One-shot setup of the NoteCoach backend on a fresh Ubuntu VM.
# Targets Oracle Cloud Always-Free (Ampere A1) but works on any Docker host.
#
#   1. Copy the repo to the VM (from your Mac):
#        rsync -a --exclude '*/build' --exclude '*venv*' --exclude '__pycache__' \
#              --exclude '.gradle' -e "ssh -i ~/.ssh/your_key" \
#              "NoteCoach/" ubuntu@<public-ip>:~/NoteCoach/
#   2. SSH in and run:
#        ssh -i ~/.ssh/your_key ubuntu@<public-ip>
#        cd ~/NoteCoach && ./deploy/setup-vm.sh        # installs Docker, then re-run after re-login
#        newgrp docker  (or log out/in)  && ./deploy/setup-vm.sh
#
# The script generates a FRESH API key into deploy/.env. The key baked into
# the APK no longer works against your server — enter the new one in the app:
# Settings → API key. Then Server URL → Save & test.
set -euo pipefail
cd "$(dirname "$0")/.."

echo "== NoteCoach backend setup =="

# 1. Docker ---------------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  echo "Installing Docker..."
  sudo apt-get update
  sudo apt-get install -y docker.io docker-compose-v2 openssl curl
  sudo systemctl enable --now docker
  sudo usermod -aG docker "$USER"
  echo "Docker installed. Log out and back in (or run: newgrp docker), then re-run this script."
  exit 0
fi
if ! docker info >/dev/null 2>&1; then
  echo "Docker daemon not reachable by this user — run: newgrp docker   (or log out/in) and re-run."
  exit 1
fi

# 2. .env with a fresh API key --------------------------------------------
if [ ! -f deploy/.env ]; then
  KEY=$(openssl rand -hex 24)
  printf 'NOTECOACH_API_KEY=%s\n' "$KEY" > deploy/.env
  chmod 600 deploy/.env
  echo "Generated a NEW API key (the APK's built-in default is now invalid for this server)."
  echo "Enter it in the app under Settings → API key:"
  echo "  $KEY"
else
  echo "deploy/.env already exists — keeping the current key."
fi

# 3. Compose files: arm64 override + tunnel profile if configured ----------
COMPOSE="-f deploy/docker-compose.yml"
case "$(uname -m)" in
  aarch64|arm64) COMPOSE="$COMPOSE -f deploy/docker-compose.arm64.yml"
                 echo "ARM64 host detected — using native Oemer-only OMR image (no x86 emulation)." ;;
esac
if [ -f deploy/.env ] && grep -q '^CLOUDFLARE_TUNNEL_TOKEN=.\+' deploy/.env; then
  COMPOSE="$COMPOSE -f deploy/docker-compose.tunnel.yml --profile tunnel"
  echo "Cloudflare tunnel token found — starting tunnel; port 8788 stays localhost-only."
fi

# 4. Swap (matters on 1 GB E2.1.Micro Always-Free shapes) -------------------
if ! swapon --show | grep -q '/swapfile'; then
  if [ ! -f /swapfile ]; then
    sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile
  fi
  sudo swapon /swapfile || true
  grep -q '/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
  echo "2G swap enabled"
fi

# 5. Build & start ----------------------------------------------------------
echo "Building images (first build takes several minutes)..."
docker compose $COMPOSE up -d --build
docker compose $COMPOSE ps

# 5. Firewall: allow 8788 only when NOT tunneling --------------------------
if command -v ufw >/dev/null 2>&1 && ! grep -q '^CLOUDFLARE_TUNNEL_TOKEN=.\+' deploy/.env 2>/dev/null; then
  sudo ufw allow 8788/tcp || true
fi

# 6. Heartbeat so Oracle does not reclaim the "idle" Always-Free instance ---
#    Hits the PUBLIC address, because Oracle's idle metric counts real network
#    traffic — a localhost curl would not keep the instance alive.
PUBLIC_IP=$(curl -s -m 10 ifconfig.me || true)
if [ -n "$PUBLIC_IP" ]; then
  KEY=$(grep '^NOTECOACH_API_KEY=' deploy/.env | cut -d= -f2-)
  HB="$HOME/nc-heartbeat.sh"
  cat > "$HB" <<EOF
#!/bin/sh
curl -fsS -m 10 -H "X-API-Key: $KEY" "http://$PUBLIC_IP:8788/health" >/dev/null 2>&1 || true
EOF
  chmod +x "$HB"
  (crontab -l 2>/dev/null | grep -v 'nc-heartbeat'; echo "*/10 * * * * $HB # nc-heartbeat") | crontab -
  echo "Heartbeat installed (every 10 min against $PUBLIC_IP)."
fi

echo
echo "== Done. Backend is up. =="
if grep -q '^CLOUDFLARE_TUNNEL_TOKEN=.\+' deploy/.env 2>/dev/null; then
  echo "App Server URL: https://api.<your-domain>   (from your tunnel DNS route)"
else
  echo "App Server URL: http://$PUBLIC_IP:8788"
  echo "(OCI console: open ingress TCP 8788 from 0.0.0.0/0 in the security list!)"
fi
echo "API key: see above — paste into the app, then Settings → Save & test connection."
