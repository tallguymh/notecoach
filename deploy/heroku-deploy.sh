#!/usr/bin/env bash
# Deploy the NoteCoach api-service to Heroku — the fallback host when an
# Oracle Always-Free VM is not available. Costs: one Basic dyno (never sleeps)
# + free hobby-dev Postgres, which fits inside $13/mo of Heroku credits.
#
# What runs there: the song library, MIDI serving, and the OMR job API, with
# the library persisted in Heroku Postgres (DATABASE_URL is set automatically).
# Photo scanning itself needs the omr-service (Docker) somewhere else — point
# NOTECOACH_OMR_URL at it, e.g. your Mac behind a Cloudflare tunnel.
#
# Usage:  ./deploy/heroku-deploy.sh [app-name]
# Needs:  heroku CLI logged in (`heroku login`), git, openssl.
# Re-run safe: existing app/addon/config are reused, code is re-pushed.
set -euo pipefail
cd "$(dirname "$0")/.."

APP="${1:-notecoach-api}"

if ! command -v heroku >/dev/null 2>&1; then
    echo "heroku CLI not found. Install: https://devcenter.heroku.com/articles/heroku-cli" >&2
    echo "then run: heroku login" >&2
    exit 1
fi
heroku whoami >/dev/null 2>&1 || { echo "run 'heroku login' first" >&2; exit 1; }

# 1. App (create if missing).
if heroku apps:info -a "$APP" >/dev/null 2>&1; then
    echo "using existing app: $APP"
else
    heroku create "$APP"
fi

# 2. Postgres (free hobby-dev) — provides DATABASE_URL for durable library.
if heroku addons -a "$APP" 2>/dev/null | grep -q heroku-postgresql; then
    echo "postgres addon already attached"
else
    heroku addons:create heroku-postgresql:hobby-dev -a "$APP"
fi

# 3. API key (generate once, then keep).
if [ -z "$(heroku config:get NOTECOACH_API_KEY -a "$APP" 2>/dev/null)" ]; then
    KEY="$(openssl rand -hex 24)"
    heroku config:set NOTECOACH_API_KEY="$KEY" -a "$APP"
else
    KEY="$(heroku config:get NOTECOACH_API_KEY -a "$APP")"
fi

# 4. Push code (Heroku git remote; the GitHub repo stays private).
git remote add heroku "https://git.heroku.com/$APP.git" 2>/dev/null || true
git push heroku HEAD:master

# 5. One Basic dyno (never sleeps; Eco would sleep after 30 min idle).
heroku ps:scale web=1:basic -a "$APP"

echo
echo "Deployed:  https://$APP.herokuapp.com/health"
echo "API key:   $KEY   (enter both in the NoteCoach app -> Settings)"
echo "Library persists in Postgres; survives dyno restarts."
echo "Photo scanning: set NOTECOACH_OMR_URL to a Docker omr-service host if needed:"
echo "  heroku config:set NOTECOACH_OMR_URL=https://omr.example.com -a $APP"
