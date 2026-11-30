# Sharing NoteCoach with a tester

The APK has **no server or key built in** — every tester enters your server in
the app, and the API key is the only thing protecting your library.

## What to send them

1. **The APK** — `NoteCoach-0.2.0.apk` (from `app/build/outputs/apk/debug/`,
   or the copy in `~/Downloads`). On Android: enable "install from this source"
   once for the file manager/browser, then open the APK. Or `adb install` it.
2. **Privately** (chat, not in a public post):
   - Server URL: `https://api.<your-domain>` (Cloudflare tunnel) or `http://<vm-public-ip>:8788`
   - API key: the value `setup-vm.sh` printed (also in `deploy/.env` on the server as `NOTECOACH_API_KEY`)

## What they do

1. Open the app → **Settings** tab → paste **Server URL** and **API key** →
   **Save & test connection** → expect **"Connected ✓"**.
2. **Library** tab → **Sync from server** → your songs appear.
3. Tap a song → **Practice**. First launch asks for the **microphone** —
   required; everything else runs on the phone, nothing is recorded or uploaded.
4. Optional: **Settings → "Use local server (this Mac, via USB)"** if they're
   practicing next to your Mac with `adb reverse tcp:8788 tcp:8788` running.

## Sanity-check the server yourself first

```bash
./deploy/smoke-test.sh <server-url> <api-key>     # from the repo root, any machine
```

## If something fails

- "Connected" fails → server down or wrong URL. On the VM:
  `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.arm64.yml ps`
  and check the OCI security list allows **TCP 8788** (not needed with the tunnel).
- 401 in the app → wrong key; the key is case-sensitive, no spaces.
- Sync shows 0 songs → you haven't scanned/uploaded any yet on that server
  (the library lives in the `library_data` Docker volume on the VM).
