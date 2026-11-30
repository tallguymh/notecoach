#!/usr/bin/env bash
# Deploy NoteCoach to Azure Container Apps.
#
# Prereqs (once):
#   brew install azure-cli
#   az login
#
# Usage:
#   bash deploy/azure-deploy.sh          # build images + create everything
# ACR:          Azure container registry name (must be globally unique)
# LOCATION:     pinned region, if you want one (see azure.md "regions")
#               otherwise the script PROBES regions until the registry succeeds.
set -euo pipefail

# Use a fresh resource-group name if you want to keep an existing one.
RG="${NOTECOACH_RG:-notecoach-rg}"
# ACR must be globally unique; change NOTECOACH_ACR if the name is taken.
ACR="${NOTECOACH_ACR:-notecoachacr$(openssl rand -hex 3)}"
ENV=notecoach-env
APIKEY="${NOTECOACH_API_KEY:-$(openssl rand -hex 24)}"

echo "Registry: $ACR"
echo "Your API key (save this — the app needs it) = $APIKEY"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "==> [1/6] Building container images for linux/amd64 (first build may be slow under emulation)..."
docker build --platform linux/amd64 --tag notecoach-api:stable -f "$ROOT/api-service/Dockerfile" "$ROOT"
docker build --platform linux/amd64 --tag notecoach-omr:stable -f "$ROOT/omr-service/Dockerfile" "$ROOT"

# ---------------------------------------------------------------- find region
# Policies on some subscriptions limit which regions may host resources, so we
# probe (RG + ACR in each candidate) and take the first region that accepts ACR.
CANDIDATES=(eastus eastus2 westus westus2 westus3 centralus southcentralus
  westeurope northeurope uksouth ukwest canadacentral australiaeast japaneast
  southeastasia brazilsouth)

LOCATION=""
if [ -n "${NOTECOACH_LOCATION:-}" ]; then
  LOCATION="$NOTECOACH_LOCATION"
  if ! az group create --name "$RG" --location "$LOCATION" --output none >/dev/null 2>&1 ||
     ! az acr create --name "$ACR" --resource-group "$RG" --location "$LOCATION" --sku Basic --output none >/dev/null 2>&1; then
    echo "Region '$LOCATION' was disallowed by your subscription's policy."
    echo "Re-run WITHOUT NOTECOACH_LOCATION to auto-probe allowed regions."
    exit 1
  fi
elif [ -n "${NOTECOACH_ACR:-}" ]; then
  # Explicit registry but no region: probe until the registry lands somewhere.
  for loc in "${CANDIDATES[@]}"; do
    az group create --name "$RG" --location "$loc" --output none >/dev/null 2>&1 || {
      current="$(az group show --name "$RG" --query location -o tsv 2>/dev/null || true)"
      [ "$current" = "$loc" ] || continue
    }
    if az acr create --name "$ACR" --resource-group "$RG" --location "$loc" --sku Basic --output none >/dev/null 2>&1; then
      LOCATION="$loc"
      echo "==> registry created in $loc"
      break
    fi
    # Leave no half-created empty group behind before trying the next region.
    az group delete --name "$RG" --yes --no-wait >/dev/null 2>&1 || true
  done
else
  # Registry name is randomized: each probe can safely own its own group, so we
  # make the group per-probe too (avoids "RG already exists in location X").
  for loc in "${CANDIDATES[@]}"; do
    probe_rg="${RG}-${loc}"
    if az group create --name "$probe_rg" --location "$loc" --output none >/dev/null 2>&1 &&
       az acr create --name "$ACR" --resource-group "$probe_rg" --location "$loc" --sku Basic --output none >/dev/null 2>&1; then
      RG="$probe_rg"
      LOCATION="$loc"
      echo "==> resource group  : $RG"
      echo "==> registry created in $loc"
      break
    fi
    az group delete --name "$probe_rg" --yes --no-wait >/dev/null 2>&1 || true
  done
fi

if [ -z "$LOCATION" ]; then
  echo "No candidate region allowed a container registry on this subscription."
  echo "Ask your Azure admin for the allowed-region list (see deploy/azure.md '0.')."
  exit 1
fi

echo "==> [2/6] Logging into $ACR..."
az acr login --name "$ACR" >/dev/null 2>&1 || {
  echo "az acr login failed — is Docker running? (open Docker Desktop)"
  exit 1
}

echo "==> [3/6] Pushing images to $ACR..."
docker tag notecoach-api:stable "$ACR.azurecr.io/notecoach/api:stable"
docker tag notecoach-omr:stable "$ACR.azurecr.io/notecoach/omr:stable"
docker push "$ACR.azurecr.io/notecoach/api:stable"
docker push "$ACR.azurecr.io/notecoach/omr:stable"

echo "==> [4/6] Creating Container Apps environment (consumption plan)..."
az containerapp env create \
  --name "$ENV" --resource-group "$RG" --location "$LOCATION" \
  --enable-workload-profiles false --output none

echo "==> [5/6] Deploying omr-service (internal only)..."
az containerapp create \
  --name omr-service --resource-group "$RG" --environment "$ENV" \
  --image "$ACR.azurecr.io/notecoach/omr:stable" \
  --cpu 2.0 --memory 4.0Gi \
  --min-replicas 0 --max-replicas 1 \
  --ingress internal --target-port 8787 \
  --env-vars PORT=8787 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_JOB_DIR=/data/jobs --output none

OMR_FQDN="$(az containerapp show --name omr-service --resource-group "$RG" \
  --query properties.configuration.ingress.fqdn -o tsv)"
echo "    omr internal: $OMR_FQDN"

echo "==> [6/6] Deploying api-service (public, HTTPS)..."
API_FQDN="$(az containerapp create \
  --name api-service --resource-group "$RG" --environment "$ENV" \
  --image "$ACR.azurecr.io/notecoach/api:stable" \
  --cpu 2.0 --memory 4.0Gi \
  --min-replicas 0 --max-replicas 2 \
  --ingress external --target-port 8788 \
  --env-vars PORT=8788 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_OMR_KEY="$APIKEY" \
             NOTECOACH_OMR_URL="http://$OMR_FQDN" NOTECOACH_LIBRARY_DIR=/data/library \
  --query properties.configuration.ingress.fqdn -o tsv)"

echo
echo "All done! Put this in the phone app:"
echo "  Settings -> Server URL : https://$API_FQDN"
echo "  Settings -> API key    : $APIKEY"
echo
echo "Quick check:"
echo "  curl -s -H \"X-API-Key: $APIKEY\" https://$API_FQDN/health"
echo "  curl -s -H \"X-API-Key: $APIKEY\" https://$API_FQDN/v1/songs"
echo
echo "To redeploy later: bash deploy/azure-deploy.sh (or the update commands in azure.md)"