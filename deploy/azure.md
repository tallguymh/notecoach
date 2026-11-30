# Deploy NoteCoach to Microsoft Azure Container Apps

Two containers ("apps") in one Azure Container Apps environment:

| App           | Port  | Ingress        | Role                                    |
|---------------|-------|----------------|------------------------------------------|
| `api-service` | 8788  | **external, HTTPS** | Songs library, grading, recite. Public URL for the phone. |
| `omr-service` | 8787  | internal (env-only) | Oemer OCR worker; reached by `api-service` over the environment's internal DNS. |

Container Apps gives the public API a **managed HTTPS certificate** for free, so
the phone talks `https://...` (and your `X-API-Key` is no longer sent in plaintext).
Everything below is standard `az` CLI; no Terraform/Bicep required.

## 0. Pick a region your subscription allows

Many subscriptions have a policy that **restricts which regions** you can deploy
to. If `azure-deploy.sh` fails with:
```
(RequestDisallowedByAzure) ... This policy maintains a set of best available regions ...
```
then `westus` isn't allowed for your subscription. Pick one that is (these all
support Container Apps):
`eastus`, `eastus2`, `centralus`, `northcentralus`, `southcentralus`, `westus2`,
`westus3`, `westeurope`, `northeurope`, `uksouth`, `ukwest`, `canadacentral`,
`australiaeast`, `southeastasia`, `japaneast`, `brazilsouth`.

List what Azure reports available (though the policy may still block some):
```bash
az account list-locations --query "[].name" -o tsv
```
Lightweight regions that are often on allowlists: `eastus`, `westeurope`,
`uksouth`, `eastus2`. If you still get the policy error for every region, your
"best available regions" allowlist is custom — ask the Azure admin for the
allowlisted list and use one of those.

Then rerun the script with the region pinned:
```bash
NOTECOACH_LOCATION=eastus bash deploy/azure-deploy.sh
```
If the first run already created the resource group in another region, delete it
first (creates nothing else yet):
```bash
az group delete --name notecoach-rg --yes
```
or keep it and give this run a fresh group:
```bash
NOTECOACH_LOCATION=eastus NOTECOACH_RG=notecoach-rg-east bash deploy/azure-deploy.sh
```

## 1. Install & sign in once

```bash
# macOS: brew install azure-cli        (or https://aka.ms/installazurecliaz)
az login                                # opens a browser
az account show -o table               # confirm the right subscription
```

> Important: Container Apps consumption plan only accepts **linux/amd64**
> images. On an Apple Silicon Mac, build with
> `docker build --platform linux/amd64 ...` (first build is slow under
> emulation). `notecoach-api:stable` / `notecoach-omr:stable` below are
> shorthand for amd64-built images.

## 2. Build the images (do this from the repo on your Mac)

```bash
docker build --platform linux/amd64 --tag notecoach-api:stable  -f api-service/Dockerfile  .
docker build --platform linux/amd64 --tag notecoach-omr:stable  -f omr-service/Dockerfile  .
```

## 3. Set up resource group, registry (ACR), and environment

```bash
RG=notecoach-rg
LOCATION=westus                       # any region that runs Container Apps
ENV=notecoach-env
ACR=notecoachacr0                     # must be globally unique; change if taken
APIKEY=$(openssl rand -hex 24)        # your real secret — put it in the app later
echo "NOTECOACH_API_KEY=$APIKEY" >> .env   # optional reminder, keep it private

az group create --name $RG --location $LOCATION
az acr create --name $ACR --resource-group $RG --sku Basic
az acr login      --name $ACR

# Tag + push the local images into the registry.
az acr import --name $ACR --source notecoach-api:stable --image notecoach/api:stable --force
az acr import --name $ACR --source notecoach-omr:stable --image notecoach/omr:stable --force
# NOTE: az acr import needs the source reachable as a public image or a docker
# login; simpler alternative is `docker tag` then `docker push` to $ACR.azurecr.io.
```

## 4. Create the environment (use a consumption plan — scale-to-zero, no wasted credits)

```bash
az containerapp env create \
  --name $ENV --resource-group $RG --location $LOCATION \
  --enable-workload-profiles false
```

## 5. Deploy `omr-service` (internal only)

```bash
az containerapp create \
  --name omr-service --resource-group $RG --environment $ENV \
  --image "$ACR.azurecr.io/notecoach/omr:stable" \
  --cpu 2.0 --memory 4.0Gi \
  --min-replicas 0 --max-replicas 1 \
  --ingress internal --target-port 8787 \
  --env-vars PORT=8787 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_JOB_DIR=/data/jobs
```

`omr-service` gets no public address. Log its internal FQDN (used in the next step):

```bash
OMR_FQDN=$(az containerapp show --name omr-service --resource-group $RG \
  --query properties.configuration.ingress.fqdn -o tsv)
echo "OMR_FQDN=$OMR_FQDN"        # e.g. omr-service.<env-hash>.<region>.azurecontainerapps.io
```

## 6. Deploy `api-service` (public, HTTPS)

```bash
az containerapp create \
  --name api-service --resource-group $RG --environment $ENV \
  --image "$ACR.azurecr.io/notecoach/api:stable" \
  --cpu 2.0 --memory 4.0Gi \
  --min-replicas 0 --max-replicas 2 \
  --ingress external --target-port 8788 \
  --env-vars PORT=8788 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_OMR_KEY="$APIKEY" \
             NOTECOACH_OMR_URL="http://$OMR_FQDN" NOTECOACH_LIBRARY_DIR=/data/library \
  --query properties.configuration.ingress.fqdn -o tsv
```

That last command prints your phone's URL (e.g.
`api-service.<env-hash>.<region>.azurecontainerapps.io`).

## 7. Point the app at it

In NoteCoach on the phone:
- **Settings → Server URL** = `https://<api-service-fqdn>` (the one printed above)
- **Settings → API key** = your `NOTECOACH_API_KEY`
- **Save & test connection** — should say "Connected ✓"

The `/health` endpoint is open (used by that test); everything else needs the key.

## 8. Free/cheap operation (very important — these two things save you money)

- With `--min-replicas 0`, idle apps **scale to zero** and cost pennies/month.
  The first call after idle incurs a cold start (OMR already has a warmup cost
  per job anyway).
- `omr-service` at `--cpu 2.0 --memory 4.0Gi`: Oemer is memory-hungry. If a page
  conversion dies with an OOM, bump it to `--cpu 4 --memory 8Gi` (still cheap
  powered-down). `api-service` at 4 Gi easily holds Basic Pitch + faster-whisper.
  Note: Consumption-plan containers must use the paired CPU/memory combos listed
  above (e.g. `1.0 CPU → 2.0Gi`, `2.0 CPU → 4.0Gi`, `4 CPU → 8Gi`).

## Re-deploy after code changes

```bash
docker build --platform linux/amd64 --tag notecoach-api:stable  -f api-service/Dockerfile  .
docker build --platform linux/amd64 --tag notecoach-omr:stable  -f omr-service/Dockerfile  .
docker tag notecoach-api:stable "$ACR.azurecr.io/notecoach/api:stable" && docker push "$ACR.azurecr.io/notecoach/api:stable"
docker tag notecoach-omr:stable "$ACR.azurecr.io/notecoach/omr:stable" && docker push "$ACR.azurecr.io/notecoach/omr:stable"
az containerapp update --name api-service --resource-group $RG \
  --image "$ACR.azurecr.io/notecoach/api:stable"
az containerapp update --name omr-service --resource-group $RG \
  --image "$ACR.azurecr.io/notecoach/omr:stable"
```

## If the policy blocks ACR: use Docker Hub instead

Some subscriptions disallow creating a Container Registry at all (you'll see
`RequestDisallowedByAzure ... best available regions ...` on `az acr create` for
**every** region — while resource groups succeed). Container Apps can pull from
any public registry, so Docker Hub skips the policy entirely.

For the `mattwjay` account there's a drop-in script (`deploy/azure-dockerhub.sh`)
that builds, pushes to Docker Hub, probes a working region, and deploys both
Container Apps. One-time setup:

1. Create two Docker Hub repos at hub.docker.com: `mattwjay/notecoach-api` and
   `mattwjay/notecoach-omr`.
2. `docker login` (Docker Hub credentials).
3. Run:
   ```bash
   bash deploy/azure-dockerhub.sh
   ```
   Pin a region if you like: `NOTECOACH_LOCATION=eastus bash deploy/azure-dockerhub.sh`

Notes:
- The images are **public** on Docker Hub but contain no secrets — the API key
  only exists as a runtime env var in Container Apps.
- The script probes regions by creating a throwaway Container Apps environment,
  so it works even without knowing the allowlist up front.
- To redeploy **api-service after a code change without changing its URL**
  (important: the app has the URL baked in), update in place:
  ```bash
  docker build --platform linux/amd64 --tag mattwjay/notecoach-api:stable -f api-service/Dockerfile .
  docker push mattwjay/notecoach-api:stable
  az containerapp update --name api-service --resource-group notecoach-rg \
    --image docker.io/mattwjay/notecoach-api:stable
  ```
  Same shape works for `omr-service`. Recreating the app with the full
  `azure-dockerhub.sh` run can mint a new FQDN, invalidating the baked-in URL.

The equivalent manual commands (any account name):

```bash
# 1. Get a free Docker Hub account + repo: hub.docker.com ("notecoach-api", "notecoach-omr")
docker login                                   # your Docker Hub user
docker tag notecoach-api:stable <hubuser>/notecoach-api:stable && docker push <hubuser>/notecoach-api:stable
docker tag notecoach-omr:stable <hubuser>/notecoach-omr:stable && docker push <hubuser>/notecoach-omr:stable

# 2. Deploy (note: --image docker.io/<hubuser>/... — no ACR anywhere)
RG=notecoach-rg
LOCATION=eastus                                  # a region your policy allows for RGs
ENV=notecoach-env
APIKEY=$(openssl rand -hex 24)                   # save this for the phone app
HUB=<hubuser>

az group create --name $RG --location $LOCATION --output none
az containerapp env create --name $ENV --resource-group $RG --location $LOCATION \
  --enable-workload-profiles false --output none

az containerapp create \
  --name omr-service --resource-group $RG --environment $ENV \
  --image docker.io/$HUB/notecoach-omr:stable \
  --cpu 2.0 --memory 4.0Gi --min-replicas 0 --max-replicas 1 \
  --ingress internal --target-port 8787 \
  --env-vars PORT=8787 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_JOB_DIR=/data/jobs --output none

OMR_FQDN=$(az containerapp show --name omr-service --resource-group $RG \
  --query properties.configuration.ingress.fqdn -o tsv)

API_FQDN=$(az containerapp create \
  --name api-service --resource-group $RG --environment $ENV \
  --image docker.io/$HUB/notecoach-api:stable \
  --cpu 2.0 --memory 4.0Gi --min-replicas 0 --max-replicas 2 \
  --ingress external --target-port 8788 \
  --env-vars PORT=8788 NOTECOACH_API_KEY="$APIKEY" NOTECOACH_OMR_KEY="$APIKEY" \
             NOTECOACH_OMR_URL="http://$OMR_FQDN" NOTECOACH_LIBRARY_DIR=/data/library \
  --query properties.configuration.ingress.fqdn -o tsv)

echo "Server URL : https://$API_FQDN"
echo "API key    : $APIKEY"
```

Not ACR, but more explicit region control. If you ever want to know which regions
a registry *would* be allowed in, dump the policy assignment's parameters:

```bash
az policy assignment list --query "[].{n:name, id:properties.policyDefinitionId}" -o table
# then for the assignment that restricts locations:
az policy assignment show -n <assignment-name> -g <scope-group> \
  --query "properties.parameters.listOfAllowedLocations" -o json
```
A clean alternative if you'd rather browse: Portal → Policy → Assignments →
the "locations" assignment → *Parameters* shows the exact allowlist.

## Why not a VM? (in case you prefer it)

The `deploy/docker-compose.yml` + `deploy/README.md` stack runs unchanged on an
Azure Ubuntu VM (create VM → open port 8788 → install docker → `docker compose up -d`).
It's a fixed ~$15–30/mo and you manage the OS; Container Apps is the cheaper
"no server to babysit" path with HTTPS for free. Either works — the containers
are identical.

## Caveats / notes

- `az acr import` from a local `docker:` source may complain; if so, use plain
  `docker tag <local> $ACR.azurecr.io/<name>:stable && docker push <...>`.
- Cold starts: keep `omr-service --max-replicas 1` (a second copy of Oemer only
  wastes the model's RAM for no benefit).
- The phone app sends images up to ~2000 px PNG per page; default ACA request
  body size is fine.
- If you later add custom domains: `az containerapp hostname bind` + managed cert.
## What lives only on Azure, and how to export it

- **Song library**: blob container `library` in storage account `notecoachlibstore`
  (RG `notecoach-rg`), mirrored there by api-service via the `libstorage` secret
  (`NOTECOACH_LIBRARY_STORAGE_CONNECTION_STRING`). Contains `<id>.json` + `<id>.mid`
  per song — including `29e1001ad3af` "River Flows in You" (800 notes), which exists
  nowhere in this repo. OMR jobs are ephemeral.
- **Currently unreachable**: with subscription `08649d52-...` disabled, ARM is
  read-only (`ReadOnlyDisabledSubscription` — even storage keys and the container-app
  secret can't be read) and the container apps are stopped (ingress returns 502).
- **Export paths**:
  1. Briefly re-enable the sub in the portal → `./deploy/azure-export.sh` downloads
     every blob to `./azure-export/` (then set the apps to minReplicas=0 or delete the RG).
  2. No Azure at all: the Android app caches every synced song on-device —
     `adb pull /data/data/com.notecoach.app/files/references/ azure-export/`
     when the phone is connected.
- Everything else (source, tests, deploy scripts, fixtures like chihiro.mscz,
  the API key) is already local in this repo; the key is retired anyway since each
  self-hosted server generates its own.
