#!/usr/bin/env bash
# Launch the NoteCoach backend VM on Oracle Cloud with the OCI CLI — a
# deterministic alternative to the "Create instance" web form.
#
# Prereqs:
#   1. OCI CLI:  python3 -m venv ~/oci-venv && ~/oci-venv/bin/pip install oci oci-cli
#      (this script finds it at ~/oci-venv/bin/oci automatically)
#   2. API credentials in ~/.oci/config — console: click your avatar (top
#      right) -> "API Keys" -> "Add API Key" -> "Generate API Key Pair", then
#      download BOTH files and run:
#        mkdir -p ~/.oci
#        mv ~/Downloads/config ~/.oci/config
#        mv ~/Downloads/oci_api_key*.pem ~/.oci/oci_api_key.pem
#        chmod 600 ~/.oci/oci_api_key.pem
#      If the config's key_file= line still points at ~/Downloads/..., edit it
#      to ~/.oci/oci_api_key.pem
#
# Usage: ./deploy/oci-launch.sh [ocpus] [memoryGB]
# Defaults: 2 OCPU / 12 GB on VM.Standard.A1.Flex (Always Free; max 4 OCPU / 24 GB).
# Creates the instance with a public IP, opens ingress TCP 8788 in the VCN's
# default security list, and prints the public IP. Then copy the repo over and
# run deploy/setup-vm.sh (see deploy/README.md).
set -euo pipefail

OCPUS="${1:-2}"
MEM="${2:-12}"
NAME="notecoach"
KEYFILE="${NOTECOACH_SSH_PUB:-$HOME/.ssh/id_ed25519.pub}"

if command -v oci >/dev/null 2>&1; then OCI=oci
elif [ -x "$HOME/oci-venv/bin/oci" ]; then OCI="$HOME/oci-venv/bin/oci"
else echo "OCI CLI not found (pip install oci into ~/oci-venv)" >&2; exit 1; fi
[ -f "$KEYFILE" ] || { echo "missing SSH public key: $KEYFILE" >&2; exit 1; }
[ -f "$HOME/.oci/config" ] || { echo "missing ~/.oci/config — see header comments" >&2; exit 1; }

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

VCN=$("${OCI_CMD[@]}" network vcn list --compartment-id "$COMP" --query 'data[0].id' --raw-output)
SUBNET=$("${OCI_CMD[@]}" network subnet list --compartment-id "$COMP" --vcn-id "$VCN" --all \
         --query 'data[?contains("Public", `display-name`)].id | [0]' --raw-output)
if [ -z "$SUBNET" ] || [ "$SUBNET" = "null" ]; then
  SUBNET=$("${OCI_CMD[@]}" network subnet list --compartment-id "$COMP" --vcn-id "$VCN" --all \
           --query 'data[0].id' --raw-output)
fi
echo "vcn=$VCN subnet=$SUBNET"

# Open TCP 8788 in the VCN's default security list (idempotent).
SL=$("${OCI_CMD[@]}" network security-list list --compartment-id "$COMP" --vcn-id "$VCN" \
     --query 'data[0].id' --raw-output)
"${OCI_CMD[@]}" network security-list get --security-list-id "$SL" --query 'data' --raw-output > /tmp/nc-sl.json
if python3 -c 'import json,sys; d=json.load(open("/tmp/nc-sl.json")); sys.exit(0 if any(r.get("tcpOptions",{}).get("destinationPortRange",{}).get("min")==8788 for r in d.get("ingress-security-rules",[])) else 1)'; then
  echo "ingress TCP 8788 already present in security list $SL"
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
    --ingress-security-rules file:///tmp/nc-sl-rules.json --force
  echo "added ingress TCP 8788 to security list $SL"
fi

# Launch the instance.
"${OCI_CMD[@]}" compute instance launch \
  --availability-domain "$AD" --compartment-id "$COMP" \
  --display-name "$NAME" --shape VM.Standard.A1.Flex \
  --shape-config "{\"ocpus\": $OCPUS, \"memoryInGBs\": $MEM}" \
  --subnet-id "$SUBNET" --image-id "$IMAGE" \
  --assign-public-ip true --assign-private-dns-record false \
  --ssh-authorized-keys-file "$KEYFILE" \
  --query 'data' --raw-output > /tmp/nc-instance.json

IID=$(python3 -c 'import json; print(json.load(open("/tmp/nc-instance.json"))["id"])')
echo "instance=$IID — waiting for RUNNING..."
"${OCI_CMD[@]}" compute instance wait --instance-id "$IID" --wait-for-state RUNNING --max-wait-seconds 300

IP=$("${OCI_CMD[@]}" compute instance get --instance-id "$IID" \
     --query 'data."vnics"[0]."public-ip"' --raw-output)
echo
echo "== VM is up =="
echo "public IP:  $IP"
echo "ssh:        ssh -i ~/.ssh/id_ed25519 ubuntu@$IP"
echo "app URL:    http://$IP:8788   (after deploy/setup-vm.sh runs)"
