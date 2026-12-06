# Deploying the NoteCoach cloud backend

This guide targets Oracle Cloud Always-Free ($0), but the compose stack runs on
any Docker host (with a Heroku fallback below).

## Quick start: Oracle Cloud Always-Free ($0, forever)

1. **Create the VM.** OCI console → **Compute → Instances → Create instance**:
   - Image: **Ubuntu 24.04 (Minimal)**; Shape: **Ampere A1.Flex** (Always-Free
     eligible — set **2 OCPUs / 12 GB RAM**; anything up to 4 OCPU / 24 GB is free).
   - Add your **SSH public key**. Create. Note the **public IP**.
   - **Networking → Security Lists** → add ingress **TCP 8788** from `0.0.0.0/0`
     (skip this if you use the Cloudflare tunnel below — then no ports are open at all).
2. **Copy the repo and set up** (from your Mac):
   ```bash
   rsync -a --exclude '*/build' --exclude '*venv*' --exclude '__pycache__' --exclude '.gradle' \
         -e "ssh -i ~/.ssh/your_key" "NoteCoach/" ubuntu@<public-ip>:~/NoteCoach/
   ssh -i ~/.ssh/your_key ubuntu@<public-ip>
   cd ~/NoteCoach && ./deploy/setup-vm.sh     # installs Docker, then re-run after `newgrp docker`
   ```
   `setup-vm.sh` generates a **fresh API key** into `deploy/.env` (the key baked
   into the APK is invalid against your server), picks the native **arm64 OMR
   image automatically on the A1** (Oemer-only, no x86 emulation — see
   `docker-compose.arm64.yml`), starts the stack, installs a heartbeat cron so
   Oracle doesn't reclaim the "idle" instance, and prints the URL + key.
3. **Point the app at it:** Android app → **Settings → Server URL** =
   `http://<public-ip>:8788`, **API key** = the generated key → **Save & test**.
4. **Optional — permanent HTTPS URL, no open ports:** since you own a domain,
   create a free Cloudflare named tunnel (`cloudflared tunnel create notecoach`,
   `route dns notecoach api.<your-domain>`), put `CLOUDFLARE_TUNNEL_TOKEN=...` in
   `deploy/.env`, and re-run `setup-vm.sh` — it starts `cloudflared` via
   `docker-compose.tunnel.yml` and unpublishes 8788. App URL: `https://api.<your-domain>`.

The rest of this file is the manual equivalent, for any Docker host.

Two services run as Docker containers on a single VM:

| Service       | Port  | Visibility | Role                                    |
|---------------|-------|------------|------------------------------------------|
| `api-service` | 8788  | **public** | Songs library, grading, recite. The only port phones hit. |
| `omr-service` | 8787  | internal (compose network only) | Oemer OMR worker: converts uploaded sheet-music photos to MIDI. |

Both require an `X-API-Key` header equal to your secret. `/health` is open (the
app's settings screen uses it to test connectivity).

## 1. Create the VM (Oracle Cloud Console)

1. **Compute → Instances → Create instance.**
2. Image: **Ubuntu 24.04 (Minimal)** (ARM64).
3. Shape: **Ampere A1** (Always Free) — 2 OCPU / 12 GB RAM is enough. If A1 is
   out of your region's free quota, use the other shape and same setup below.
4. Add your SSH public key under **Add SSH keys**.
5. **Create**, then SSH in:
   `ssh -i ~/.ssh/your_key ubuntu@<public-ip>`

## 2. Open port 8788

In the OCI console open **Networking → Security Lists → Default Security List**
(or the VNIC's NSG) and add an **Ingress** rule for **TCP 8788** from `0.0.0.0/0`.
(This is where the app's `Server URL` will point.)

## 3. Install Docker and bring up the stack

On the VM:

```bash
sudo apt-get update
sudo apt-get install -y docker.io docker-compose-v2
sudo systemctl enable --now docker
sudo usermod -aG docker ubuntu    # then log out/in, or use sudo for the next step
```

From the repo root, copy `deploy/` up (or clone this repo):

```bash
cd NoteCoach
cp -r deploy .
cd deploy
```

Create `.env` with your real secret (must match what you type into the app):

```bash
cat > .env <<'EOF'
NOTECOACH_API_KEY=change-me-to-a-long-random-string
# Optional demo lock: at most NOTECOACH_MAX_SESSIONS concurrent app sessions
# (default 1). Set NOTECOACH_SINGLE_SESSION=1 to enable, NOTECOACH_MAX_SESSIONS=0
# for unlimited. Sessions expire after NOTECOACH_SESSION_TTL=180s of silence.
NOTECOACH_SINGLE_SESSION=1
NOTECOACH_MAX_SESSIONS=2
EOF
```

Build (the OMR image compiles a few native wheels, so this takes several minutes):

```bash
docker compose up -d --build
docker compose ps          # both services should be Up
```

Check the API is answering and the app's "Save & test connection" works:

```bash
curl -s -H "X-API-Key: your-secret" http://127.0.0.1:8788/health
curl -s -H "X-API-Key: your-secret" http://127.0.0.1:8788/v1/references
```

Then in the Android app: **Settings → Server URL** = `http://<public-ip>:8788`,
**API key** = your secret, **Save & test connection**.

## 4. Keeping the free instance alive

Oracle reclaims Always-Free instances that look idle for ~7 days, and the idle
metric counts **real network traffic** — a `localhost` curl does not count.
`setup-vm.sh` therefore installs a heartbeat that hits the VM's **public IP**
every 10 minutes (`~/nc-heartbeat.sh` + cron). If you set up manually:

```bash
PUBLIC_IP=$(curl -s ifconfig.me)
KEY=$(grep NOTECOACH_API_KEY deploy/.env | cut -d= -f2-)
cat > ~/nc-heartbeat.sh <<EOF
#!/bin/sh
curl -fsS -m 10 -H "X-API-Key: $KEY" "http://$PUBLIC_IP:8788/health" >/dev/null 2>&1 || true
EOF
chmod +x ~/nc-heartbeat.sh
(crontab -l 2>/dev/null | grep -v nc-heartbeat; echo "*/10 * * * * $HOME/nc-heartbeat.sh # nc-heartbeat") | crontab -
```

## Notes / next steps

- **Traffic is HTTP.** For a real deployment, put `nginx` (or Oracle's LB) in
  front of `:8788` with a TLS cert from Let's Encrypt and point the app at the
  HTTPS URL. The `X-API-Key` is the only thing protecting the endpoints, so
  don't expose them unauthenticated on the public internet over plain HTTP for
  anything you care about.
- **Storage** lives in the `library_data` volume (`/data`): songs as
  `<id>.mid` + `<id>.json` under `/data/library`, OMR jobs under `/data/jobs`.
  Back it up by copying that volume (it also survives `docker compose down`).
- **First OMR run** on the VM downloads Oemer's model checkpoint (`~1.3 GB`)
  and caches it under `/root` (or the container user) — the first conversion is
  slow, later ones are warm.
- If you later move to `docker compose up -d --build` after pulling new code,
  the volume is preserved.
## Fallback host: Heroku (uses ~$7 of your $13/mo credits)

If no Oracle Always-Free VM is available, the **api-service alone** runs on one
Heroku Basic dyno (never sleeps) plus free hobby-dev Postgres — the whole
backend for one app fits in $13/mo of credits. One command (needs `heroku login`):

```sh
./deploy/heroku-deploy.sh my-notecoach-api     # prints the app URL + API key
```

What runs there: song library, MIDI serving, and the OMR job API, with the
library persisted in Postgres (`DATABASE_URL` is attached automatically; the
dyno disk is ephemeral, so Postgres is what makes songs survive restarts).
The root `Procfile` / `requirements.txt` / `.python-version` are the Heroku
build — a deliberately lean dependency set so the slug stays small. Photo
scanning itself needs the Docker `omr-service` somewhere (e.g. your Mac behind
a Cloudflare Tunnel); point the app at it with:

```sh
heroku config:set NOTECOACH_OMR_URL=https://omr.example.com -a my-notecoach-api
```

Without that, uploads fail fast with a clear job error while everything else
(sync, MIDI, library) keeps working. In the NoteCoach app: Settings → server
URL `https://my-notecoach-api.herokuapp.com` + the printed API key.

## Local development — no cloud, no cost

The whole backend runs on your Mac; the phone reaches it over USB.

```sh
# 1. OMR worker (port 8787):
cd omr-service && NOTECOACH_API_KEY=<key> PORT=8787 .venv/bin/python -m uvicorn server:app --host 127.0.0.1 --port 8787
# 2. API service (port 8788), pointed at the local OMR:
cd api-service && NOTECOACH_API_KEY=<key> NOTECOACH_OMR_URL=http://127.0.0.1:8787 \
  PORT=8788 ../bp-venv/bin/python -m uvicorn server:app --host 127.0.0.1 --port 8788
# 3. Phone over USB:
adb reverse tcp:8788 tcp:8788
# 4. In the app: Settings → "Use local server (this Mac, via USB)" → Save & test → "Connected ✓"
```

Verified end-to-end locally: a rendered score page → OMR → 76-note song in the library.

## Creating the VM without the web form (OCI CLI)

If the console's "Create instance" form greys out networking options, create the
VM from your Mac instead:

```sh
python3 -m venv ~/oci-venv && ~/oci-venv/bin/pip install oci oci-cli
# console: avatar (top right) -> "API Keys" -> "Add API Key" -> "Generate API Key Pair",
# download BOTH files, then:
mkdir -p ~/.oci && mv ~/Downloads/config ~/.oci/config \
  && mv ~/Downloads/oci_api_key*.pem ~/.oci/oci_api_key.pem && chmod 600 ~/.oci/oci_api_key.pem
# fix key_file= in ~/.oci/config if it still points into ~/Downloads
./deploy/oci-launch.sh        # launches A1.Flex 2 OCPU/12 GB, Ubuntu 24.04, public IP,
                              # opens ingress TCP 8788, prints the public IP
```

## One-shot: create VM + deploy (OCI CLI path)

```sh
./deploy/oci-launch.sh                 # creates VM (A1.Flex, E2.1.Micro fallback), prints public IP
IP=<printed-ip>
./deploy/oci-deploy.sh "$IP"           # rsync server bundle, run setup-vm.sh twice, smoke-test
# then in the app: Settings -> Server URL = http://$IP:8788, API key = printed key
```

## Raspberry Pi as the API host (no Docker, no cloud account)

The api-service's heavy ML deps are lazy imports, so a Pi only needs
`fastapi uvicorn python-multipart httpx numpy` (`api-service/requirements-pi.txt`).
OMR photo jobs still go to a separate omr-service (`NOTECOACH_OMR_URL`).

```sh
./deploy/pi-deploy.sh pi@<pi-ip>      # from your Mac; Pi must allow SSH key/password login
# phone (same WiFi) -> Settings -> Server URL = http://<pi-ip>:8788, key = printed
# public HTTPS for the CAC entry: on the Pi: cloudflared tunnel --url http://127.0.0.1:8788
```

### Second Oracle account (different home region)

If the first tenancy's region has no Always-Free capacity, sign up a new Oracle
account choosing a different home region (e.g. us-ashburn-1), generate an API key
there, and add it as a second profile in `~/.oci/config`:

```ini
[DEFAULT]
...existing...
[NEWACCOUNT]
user=ocid1.user.oc1..<new>
fingerprint=...
tenancy=ocid1.tenancy.oc1..<new>
region=us-ashburn-1
key_file=/Users/matt/.oci/newaccount_api_key.pem
```

Then: `OCI_CLI_PROFILE=NEWACCOUNT ./deploy/oci-launch.sh` — it builds the VCN stack
in that region automatically and prints the public IP.

### Public HTTPS for the Pi (Cloudflare quick tunnel)

```sh
# on the Pi:
curl -fsSL -o ~/cloudflared https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64 && chmod +x ~/cloudflared
# run once to get the URL:
~/cloudflared tunnel --url http://127.0.0.1:8788    # prints https://<random>.trycloudflare.com
# persistent (survives reboots; URL changes on restart unless you use a named tunnel + your own domain):
sudo systemctl enable --now cloudflared-quick      # unit written by deploy/pi-setup docs
```

The app can then use the `https://…trycloudflare.com` URL from anywhere (cellular included).

### Stable public URL on the Pi (named tunnel + your own domain)

```sh
# 1. register the free domain, add it to Cloudflare (set its nameservers)
# 2. on the Pi:
ssh pi@192.168.1.245
~/cloudflared tunnel login        # open the printed URL in a browser, authorize
./pi-tunnel-named.sh <domain>     # e.g. ./pi-tunnel-named.sh example.tech
# -> app Settings -> Server URL = https://api.<domain>   (stable across reboots)
```

### Public URL via zrok (no domain needed)

```sh
ssh pi@192.168.1.245
zrok enable <token>              # token from zrok.io
./deploy/pi-zrok.sh notecoach    # reserves https://notecoach.share.zrok.io -> :8788, as a service
```

### Public URL via zrok v2 (no domain needed) — ACTIVE SETUP

```sh
ssh pi@192.168.1.245
# zrok2 binary as /usr/local/bin/zrok, account enabled (zrok enable <token>)
./deploy/pi-zrok.sh        # systemd service: zrok share public --headless -n public:notecoach-demo http://127.0.0.1:8788
# STABLE share URL (name reserved in the public namespace, survives reboots):
# https://notecoach-demo.shares.zrok.io   (also in ~/zrok-share.log)
```

## Small cloud VM (2 vCPU / 2 GB / 16 GB) as the API host

No Docker needed — the lean api-service fits easily:

```sh
./deploy/vm-lean-deploy.sh <user@vm-ip> [zrok-share-name]
# then on the VM once: zrok enable <token> && sudo systemctl start zrok-share
# public URL: https://<name>.shares.zrok.io   (from ~/notecoach/zrok-share.log)
```
