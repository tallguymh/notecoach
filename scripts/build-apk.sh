#!/usr/bin/env bash
# Build the NoteCoach Android APK (debug by default).
#
#   scripts/build-apk.sh            # debug APK
#   scripts/build-apk.sh release    # release APK — SIGNED if signing credentials
#                                   # are present (env NOTECOACH_KEYSTORE* or a
#                                   # gitignored keystore.properties), else unsigned
#
# Demo APK with the server URL + API key baked in (never commit the values):
#   source ~/notecoach-release-credentials.sh        # local signing creds
#   ./scripts/build-apk.sh release \
#       -PnotecoachApiUrl=https://notecoach-demo.shares.zrok.io \
#       -PnotecoachApiKey=<pi-key>
#
# Gradle 8.11.1 needs JDK 8–23; macOS' default `java` is often 25, so we pin
# JAVA_HOME to Temurin 21 when it's present.
set -euo pipefail

cd "$(dirname "$0")/.."

if [ -z "${JAVA_HOME:-}" ] && [ -d "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home" ]; then
  export JAVA_HOME="/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
fi
echo "JAVA_HOME=${JAVA_HOME:-<unset>}"

VARIANT="${1:-debug}"
case "$VARIANT" in
  debug)   TASK=":app:assembleDebug" ;;
  release) TASK=":app:assembleRelease" ;;
  *) echo "usage: $0 [debug|release] [-PnotecoachApiUrl=... -PnotecoachApiKey=...]" >&2; exit 2 ;;
esac

shift
./gradlew "$TASK" "$@"

APK=$(find app/build/outputs/apk -name "app-*.apk" -newer build.gradle.kts | head -1 || true)
[ -z "$APK" ] && APK=$(find app/build/outputs/apk -name "app-*.apk" | head -1)
echo
echo "APK: $APK"
echo "Install on a connected device:  adb install -r \"$APK\""
