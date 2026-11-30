#!/bin/bash
# Smoke-test a NoteCoach server from any machine (your Mac, the VM, a tester's laptop):
#
#   ./deploy/smoke-test.sh <server-url> <api-key>
#   e.g.  ./deploy/smoke-test.sh http://<vm-public-ip>:8788 "$(grep NOTECOACH_API_KEY deploy/.env | cut -d= -f2-)"
#        ./deploy/smoke-test.sh https://api.<your-domain> <key>
#
# Checks: health, that the API key is actually enforced, the song library,
# one song's detail, and its MIDI download. Prints ALL PASS on success.
set -euo pipefail
URL="${1:?usage: smoke-test.sh <server-url> <api-key>}"
KEY="${2:?usage: smoke-test.sh <server-url> <api-key>}"
URL="${URL%/}"
fail() { echo "FAIL: $*"; exit 1; }

echo "== /health (open endpoint) =="
curl -fsS -m 10 "$URL/health" | grep -q '"ok":true' || fail "health did not return ok"
echo "ok"

echo "== auth enforced on /v1/songs =="
code=$(curl -s -o /dev/null -w "%{http_code}" -m 10 -H "X-API-Key: deliberately-wrong" "$URL/v1/songs")
case "$code" in 401|403) echo "ok ($code without key)";; *) fail "expected 401/403 without key, got $code";; esac

echo "== library with key =="
SONGS=$(curl -fsS -m 15 -H "X-API-Key: $KEY" "$URL/v1/songs") || fail "GET /v1/songs with key failed (bad key or server down?)"
COUNT=$(echo "$SONGS" | python3 -c "import sys,json; print(len(json.load(sys.stdin)['songs']))")
echo "ok — $COUNT song(s)"

FIRST=$(echo "$SONGS" | python3 -c "import sys,json; s=json.load(sys.stdin)['songs']; print(s[0]['id'] if s else '')")
if [ -n "$FIRST" ]; then
  echo "== song detail =="
  curl -fsS -m 15 -H "X-API-Key: $KEY" "$URL/v1/songs/$FIRST" \
    | python3 -c "import sys,json; d=json.load(sys.stdin); print(f\"ok — '{d['title']}', {len(d['notes'])} notes, {d['bpm']} bpm\")"
  echo "== midi download =="
  curl -fsS -m 15 -H "X-API-Key: $KEY" "$URL/v1/songs/$FIRST/midi" -o /tmp/nc-smoke.mid
  [ "$(head -c 4 /tmp/nc-smoke.mid)" = "MThd" ] || fail "downloaded file is not a MIDI"
  echo "ok — $(wc -c < /tmp/nc-smoke.mid | tr -d ' ') bytes, MThd header"
fi

echo
echo "ALL PASS — point the app at $URL with this key (Settings → Save & test)."
