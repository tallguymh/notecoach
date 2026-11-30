#!/usr/bin/env bash
# Deploy NoteCoach to Azure Container Apps — WITHOUT an Azure container registry.
#
# Use this when Azure policies disallow ACR on your subscription. Images live on
# Docker Hub (docker.io/mattwjay/notecoach-api / notecoach-omr) and Container
# Apps pulls them from there. Registry = no Azure registry to trigger the policy.
#
# Prereqs (once):
#   brew install azure-cli && az login
#   docker login                          # Docker Hub credentials (mattwjay)
#   create two empty Docker Hub repos:    hub.docker.com -> notecoach-api, notecoach-omr
#
# Usage:
#   bash deploy/azure-dockerhub.sh
set -euo pipefail

HUB=mattwjay
RG="${NOTECOACH_RG:-notecoach-rg}"
ENV=notecoach-env
APIKEY="${NOTECOACH_API_KEY:-$(openssl rand -hex 24)}"

echo "Images : docker.io/$HUB/notecoach-api:stable + docker.io/$HUB/notecoach-omr:stable"
echo "API key (save this — the app needs it) = $APIKEY"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "==> [1/6] Building container images for linux/amd64 (first build may be slow under emulation)..."
docker build --platform linux/amd64 --tag notecoach-api:stable -f "$ROOT/api-service/Dockerfile" "$ROOT"
docker build --platform linux/amd64 --tag notecoach-omr:stable -f "$ROOT/omr-service/Dockerfile" "$ROOT"

echo "==> [2/6] Pushing to Docker Hub (run 'docker login' first if it fails)..."
docker tag notecoach-api:stable "$HUB/notecoach-api:stable"
docker tag notecoach-omr:stable "$HUB/notecoach-omr:stable"
docker push "$HUB/notecoach-api:stable"
docker push "$HUB/notecoach-omr:stable"

echo "==> [3/6] Registering required resource providers..."
az provider register -n Microsoft.OperationalInsights --wait --output none || true
az provider register -n Microsoft.App --wait --output none || true

# ---------------------------------------------------------------- find region
# Container Apps environments must live in an EXISTING resource group, so create
# the group once (RGs are allowed even where registries/envs may not be), then
# probe which region accepts a Container Apps environment.
CANDIDATES=(eastus eastus2 westus westus2 westus3 centralus southcentralus
  westeurope northeurope uksouth ukwest canadacentral australiaeast japaneast
  southeastasia brazilsouth)

az group create --name "$RG" --location westus --output none >/dev/null 2>&1 \
  || az group create --name "$RG" --location eastus --output none >/dev/null 2>&1 \
  || az group create --name "$RG" --location "${CANDIDATES[0]}" --output none

LOCATION=""
if [ -n "${NOTECOACH_LOCATION:-}" ]; then
  LOCATION="$NOTECOACH_LOCATION"
else
  LOG="$(mktemp)"
  for loc in "${CANDIDATES[@]}"; do
    envprobe="${ENV}-${loc}"
    if az containerapp env create --name "$envprobe" --resource-group "$RG" \
        --location "$loc" --enable-workload-profiles false --output none >"$LOG" 2>&1; then
      # env probe succeeded; delete probe (real env is created below)
      az containerapp env delete --name "$envprobe" --resource-group "$RG" \
        --yes >/dev/null 2>&1 || true
      LOCATION="$loc"
      echo "==> Container Apps available in $loc"
      break
    fi
  done
  if [ -z "$LOCATION" ]; then
    echo "No candidate region allows a Container Apps environment."
    echo "Last attempt ($loc) said:"
    tail -n 6 "$LOG"
    echo
    echo "Check:  az provider show -n Microsoft.App --query registrationState -o tsv"
    echo "        (if 'NotRegistered', run:  az provider register -n Microsoft.App  and retry later)"
    exit 1
  fi
  rm -f "$LOG"
fi

echo "==> [4/6] Creating Container Apps environment in $LOCATION..."
az group create --name "$RG" --location "$LOCATION" --output none >/dev/null 2>&1 || true
az containerapp env create --name "$ENV" --resource-group "$RG" --location "$LOCATION" \
  --enable-workload-profiles false --output none || true
echo "    (environment $ENV ready)"

echo "==> [5/6] Deploying omr-service (internal only)..."
az containerapp delete --name omr-service --resource-group "$RG" --yes >/dev/null 2>&1 || true
az containerapp create \
  --name omr-service --resource-group "$RG" --environment "$ENV" \
  --image "docker.io/$HUB/notecoach-omr:stable" \
  --cpu 2.0 --memory 4.0Gi \
  --min-replicas 0 --max-replicas 1 \
  --ingress internal --target-port 8787 \
  --env-vars PORT=8787 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_JOB_DIR=/data/jobs --output none

OMR_FQDN="$(az containerapp show --name omr-service --resource-group "$RG" \
  --query properties.configuration.ingress.fqdn -o tsv)"
echo "    omr internal: $OMR_FQDN"

echo "==> [6/6] Deploying api-service (public, HTTPS)..."
az containerapp delete --name api-service --resource-group "$RG" --yes >/dev/null 2>&1 || true
API_FQDN="$(az containerapp create \
  --name api-service --resource-group "$RG" --environment "$ENV" \
  --image "docker.io/$HUB/notecoach-api:stable" \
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
echo "To redeploy later: bash deploy/azure-dockerhub.sh"