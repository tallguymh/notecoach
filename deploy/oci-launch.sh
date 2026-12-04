#!/usr/bin/env bash
# Launch the NoteCoach backend VM on Oracle Cloud with the OCI CLI — a
# deterministic alternative to the "Create instance" web form.
#
# Prereqs:
#   1. OCI CLI:  python3 -m venv ~/oci-venv && ~/oci-venv/bin/pip install oci oci-cli
#      (this script finds it at ~/oci-venv/bin/oci automatically)
#   2. API credentials in ~/.oci/config — console: avatar (top right) ->
#      "API Keys" / Identity & Security -> Users -> your user -> "Add API Key"
#      -> generate, download both files into ~/.oci (see deploy/README.md).
#      Multiple accounts: add a second profile block (e.g. [NEWACCOUNT]) to
#      ~/.oci/config and run with OCI_CLI_PROFILE=NEWACCOUNT ./deploy/oci-launch.sh
#
# Usage: ./deploy/oci-launch.sh [ocpus] [memoryGB]
# Defaults: 2 OCPU / 12 GB on VM.Standard.A1.Flex (Always Free; max 4/24).
# Creates the VCN stack if the tenancy has none, opens ingress TCP 8788,
# launches the instance with a public IP, and prints it. Then copy the repo
# over and run deploy/setup-vm.sh (see deploy/README.md).
set -euo pipefail

OCPUS="${1:-2}"
MEM="${2:-12}"
NAME="notecoach"
KEYFILE="${NOTECOACH_SSH_PUB:-$HOME/.ssh/id_ed25519.pub}"

if command -v oci >/dev/null 2>&1; then OCI=oci
elif [ -x "$HOME/oci-venv/bin/oci" ]; then OCI="$HOME/oci-venv/bin/oci"
else echo "OCI CLI not found (pip install oci oci-cli into ~/oci-venv)" >&2; exit 1; fi
[ -f "$KEYFILE" ] || { echo "missing SSH public key: $KEYFILE" >&2; exit 1; }
[ -f "$HOME/.oci/config" ] || { echo "missing ~/.oci/config — see deploy/README.md" >&2; exit 1; }
export OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True

CFG="$HOME/.oci/config"
REGION="${OCI_REGION:-$(awk -F= '/^region/ {gsub(/[ \r]/,"",$2); print $2}' "$CFG")}"
TENANCY="$(awk -F= '/^tenancy/ {gsub(/[ \r]/,"",$2); print $2}' "$CFG")"
COMP="${OCI_COMPARTMENT_ID:-$TENANCY}"   # root compartment = tenancy OCID
PROFILE="${OCI_CLI_PROFILE:-DEFAULT}"
OCI_CMD=("$OCI" --profile "$PROFILE" --region "$REGION")

echo "region=$REGION compartment=$COMP shape=VM.Standard.A1.Flex ocpus=$OCPUS mem=${MEM}GB"

AD=$("${OCI_CMD[@]}" iam availability-domain list --compartment-id "$COMP" --query 'data[0].name' --raw-output)

# Newest Ubuntu 24.04 image compatible with A1.Flex.
IMAGE=$("${OCI_CMD[@]}" compute image list --compartment-id "$COMP" --shape VM.Standard.A1.Flex \
        --operating-system "Canonical Ubuntu" --operating-system-version "24.04" \
        --sort-by TIMECREATED --sort-order DESC --all --query 'data[0].id' --raw-output)
echo "image=$IMAGE ad=$AD"

# --- Networking: idempotent — reuse or create VCN, IGW, route rule, SL rule -
VCN=$("${OCI_CMD[@]}" network vcn list --compartment-id "$COMP" --all --query 'data[0].id' --raw-output || true)
if [ -z "$VCN" ] || [ "$VCN" = "null" ]; then
  TS=$(date +%s | tail -c 6)
  VCN=$("${OCI_CMD[@]}" network vcn create --compartment-id "$COMP" --cidr-block 10.0.0.0/16 \
        --display-name notecoach-vcn --dns-label "nc$TS" --query 'data.id' --raw-output)
  echo "created vcn=$VCN"
fi

IGW=$("${OCI_CMD[@]}" network internet-gateway list --compartment-id "$COMP" --vcn-id "$VCN" --all \
      --query 'data[0].id' --raw-output || true)
if [ -z "$IGW" ] || [ "$IGW" = "null" ]; then
  IGW=$("${OCI_CMD[@]}" network internet-gateway create --compartment-id "$COMP" --vcn-id "$VCN" \
        --is-enabled true --display-name notecoach-igw --query 'data.id' --raw-output)
  echo "created igw=$IGW"
fi

RT=$("${OCI_CMD[@]}" network route-table list --compartment-id "$COMP" --vcn-id "$VCN" --query 'data[0].id' --raw-output)
"${OCI_CMD[@]}" network route-table get --rt-id "$RT" --query 'data' --raw-output > /tmp/nc-rt.json
python3 - "$IGW" <<'EOF'
import json, sys
d = json.load(open("/tmp/nc-rt.json"))
rules = d.get("route-rules", [])
if not any(r.get("destination") == "0.0.0.0/0" for r in rules):
    rules.append({"destination": "0.0.0.0/0", "destinationType": "CIDR_BLOCK",
                  "networkEntityId": sys.argv[1]})
    json.dump(rules, open("/tmp/nc-rt-rules.json", "w"))
    print("will add default route -> IGW")
else:
    print("default route already present")
    json.dump(rules, open("/tmp/nc-rt-rules.json", "w"))
EOF
"${OCI_CMD[@]}" network route-table update --rt-id "$RT" --route-rules file:///tmp/nc-rt-rules.json --force >/dev/null
echo "route table $RT ok"

SL=$("${OCI_CMD[@]}" network security-list list --compartment-id "$COMP" --vcn-id "$VCN" --query 'data[0].id' --raw-output)
"${OCI_CMD[@]}" network security-list get --security-list-id "$SL" --query 'data' --raw-output > /tmp/nc-sl.json
if python3 -c 'import json,sys; d=json.load(open("/tmp/nc-sl.json")); sys.exit(0 if any(r.get("tcpOptions",{}).get("destinationPortRange",{}).get("min")==8788 for r in d.get("ingress-security-rules",[])) else 1)'; then
  echo "ingress TCP 8788 already present"
else
  python3 - <<'EOF'
import json
d = json.load(open("/tmp/nc-sl.json"))
rule = {"protocol": "6", "source": "0.0.0.0/0", "isStateless": False,
        "tcpOptions": {"destinationPortRange": {"min": 8788, "max": 8788}},
        "description": "notecoach-api"}
json.dump(d.get("ingress-security-rules", []) + [rule], open("/tmp/nc-sl-rules.json", "w"))
EOF
  "${OCI_CMD[@]}" network security-list update --security-list-id "$SL" \
    --ingress-security-rules file:///tmp/nc-sl-rules.json --force >/dev/null
  echo "added ingress TCP 8788 to security list $SL"
fi

SUBNET=$("${OCI_CMD[@]}" network subnet list --compartment-id "$COMP" --vcn-id "$VCN" --all \
         --query 'data[?contains("Public", `display-name`)].id | [0]' --raw-output || true)
if [ -z "$SUBNET" ] || [ "$SUBNET" = "null" ]; then
  SUBNET=$("${OCI_CMD[@]}" network subnet list --compartment-id "$COMP" --vcn-id "$VCN" --all \
           --query 'data[0].id' --raw-output || true)
fi
if [ -z "$SUBNET" ] || [ "$SUBNET" = "null" ]; then
  TS=$(date +%s | tail -c 6)
  SUBNET=$("${OCI_CMD[@]}" network subnet create --compartment-id "$COMP" --vcn-id "$VCN" \
      --cidr-block 10.0.0.0/24 --display-name "Public Subnet-notecoach" \
      --security-list-ids "[\"$SL\"]" --route-table-id "$RT" \
      --prohibit-public-ip-on-vnic false --dns-label "ncs$TS" --query 'data.id' --raw-output)
  echo "created public subnet=$SUBNET"
fi
echo "vcn=$VCN subnet=$SUBNET sl=$SL"

# --- Launch (retry with backoff; A1.Flex often hits transient capacity) ----
E2_IMAGE=$("${OCI_CMD[@]}" compute image list --compartment-id "$COMP" --shape VM.Standard.E2.1.Micro \
        --operating-system "Canonical Ubuntu" --operating-system-version "24.04" \
        --sort-by TIMECREATED --sort-order DESC --all --query 'data[0].id' --raw-output || true)

launch() { # $1=shape $2=image $3=shape-config(or empty)
  local shape="$1" img="$2" cfg="$3"
  if [ -n "$cfg" ]; then
    "${OCI_CMD[@]}" compute instance launch --availability-domain "$AD" --compartment-id "$COMP" \
      --display-name "$NAME" --shape "$shape" --shape-config "$cfg" \
      --subnet-id "$SUBNET" --image-id "$img" --assign-public-ip true \
      --assign-private-dns-record false --ssh-authorized-keys-file "$KEYFILE" \
      --query 'data.id' --raw-output 2>/tmp/nc-launch-err
  else
    "${OCI_CMD[@]}" compute instance launch --availability-domain "$AD" --compartment-id "$COMP" \
      --display-name "$NAME" --shape "$shape" \
      --subnet-id "$SUBNET" --image-id "$img" --assign-public-ip true \
      --assign-private-dns-record false --ssh-authorized-keys-file "$KEYFILE" \
      --query 'data.id' --raw-output 2>/tmp/nc-launch-err
  fi
}

IID=""
for i in $(seq 1 20); do
  IID=$(launch VM.Standard.A1.Flex "$IMAGE" "{\"ocpus\": $OCPUS, \"memoryInGBs\": $MEM}")
  if [ -n "$IID" ] && [ "$IID" != "null" ]; then echo "A1.Flex launched (attempt $i): $IID"; SHAPE=VM.Standard.A1.Flex; break; fi
  echo "A1 attempt $i: $(grep -oE '\"code\": \"[A-Za-z]+\"' /tmp/nc-launch-err | head -1) $(grep -oE '\"message\": \"[^\"]{0,60}' /tmp/nc-launch-err | head -1)"
  IID=""
  sleep 90
done
if [ -z "$IID" ] && [ -n "$E2_IMAGE" ] && [ "$E2_IMAGE" != "null" ]; then
  echo "A1.Flex unavailable after 20 attempts — falling back to VM.Standard.E2.1.Micro (x86)"
  for i in $(seq 1 5); do
    IID=$(launch VM.Standard.E2.1.Micro "$E2_IMAGE" "")
    if [ -n "$IID" ] && [ "$IID" != "null" ]; then echo "E2.1.Micro launched (attempt $i): $IID"; SHAPE=VM.Standard.E2.1.Micro; break; fi
    echo "E2 attempt $i: $(grep -oE '\"code\": \"[A-Za-z]+\"' /tmp/nc-launch-err | head -1)"
    IID=""
    sleep 60
  done
fi
[ -n "$IID" ] || { echo "launch failed on all shapes" >&2; exit 1; }

echo "instance=$IID shape=$SHAPE — waiting for RUNNING..."
"${OCI_CMD[@]}" compute instance wait --instance-id "$IID" --wait-for-state RUNNING --max-wait-seconds 300

IP=$("${OCI_CMD[@]}" compute instance get --instance-id "$IID" \
     --query 'data."vnics"[0]."public-ip"' --raw-output)
echo
echo "== VM is up =="
echo "public IP:  $IP"
echo "ssh:        ssh -i ~/.ssh/id_ed25519 ubuntu@$IP"
echo "app URL:    http://$IP:8788   (after deploy/setup-vm.sh runs)"
