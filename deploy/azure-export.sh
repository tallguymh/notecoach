#!/bin/bash
# Export the NoteCoach song library from Azure Blob storage into ./azure-export/.
#
# What lives ONLY on Azure: the blob container "library" in storage account
# "notecoachlibstore" (resource group notecoach-rg) — one <song-id>.json and
# <song-id>.mid per song, e.g. 29e1001ad3af ("River Flows in You", 800 notes).
# OMR jobs are ephemeral; everything else (code, fixtures, scripts) is in this repo.
#
# IMPORTANT: this only works while the old subscription 08649d52-... is ENABLED.
# A disabled subscription is read-only at the ARM level — even key/secret reads
# fail — and the container apps are stopped (ingress 502). So either:
#   1. briefly re-enable the sub in the Azure portal, run this, then set the
#      container apps to minReplicas=0 (or delete the RG) to stop billing; or
#   2. skip Azure entirely: the Android app caches every synced song on-device,
#      pull it when the phone is connected:
#        adb pull /data/data/com.notecoach.app/files/references/ azure-export/
set -euo pipefail
RG=notecoach-rg
SA=notecoachlibstore
CONTAINER=library
OUT="${1:-azure-export}"
mkdir -p "$OUT"

# A pasted connection string or SAS always wins (e.g. from the portal after
# re-enabling the sub, or `az storage account show-connection-string ...`).
CONN="${NOTECOACH_AZURE_CONN:-${2:-}}"
if [ -n "$CONN" ]; then
  echo "Using connection string/SAS from argument/env."
else
  echo "Reading connection string from the api-service container app secret..."
  CONN=$(az containerapp secret show -n api-service -g "$RG" --secret-name libstorage --query value -o tsv 2>/dev/null || true)
fi
if [ -z "$CONN" ]; then
  echo "Secret unreadable — falling back to storage account keys..."
  KEY=$(az storage account keys list -n "$SA" -g "$RG" --query '[0].value' -o tsv)
  CONN="DefaultEndpointsProtocol=https;AccountName=$SA;AccountKey=$KEY;EndpointSuffix=core.windows.net"
fi

echo "Listing blobs in container '$CONTAINER'..."
BLOBS=$(az storage blob list --container-name "$CONTAINER" --connection-string "$CONN" --query "[].name" -o tsv)
echo "$BLOBS" | sed '/^$/d' | while read -r b; do
  echo "  $b"
  az storage blob download --container-name "$CONTAINER" --name "$b" \
    --file "$OUT/$b" --connection-string "$CONN" --overwrite true >/dev/null
done

echo
echo "Exported to $OUT:"
ls -la "$OUT"
echo
echo "To load into the self-hosted (compose) server:"
echo "  docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.arm64.yml up -d"
echo "  docker cp $OUT/. <project>_library_data:/data/library/    # e.g. deploy_library_data"
echo "  docker compose ... restart api-service"
