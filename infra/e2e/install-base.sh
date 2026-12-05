#!/bin/sh
# Installs a commit's bank in k3d through Flux (infra/k3d/flux.sh) as the base the scenario deploys over.
# The end-to-end values go into the Secret, so a commit from before infra/e2e/values.yaml runs the same bank.
# E2E_DEADLINE (epoch seconds) stops the install and says so before CI cuts the job.
# Usage: infra/e2e/install-base.sh <commit>
# Needs what infra/k3d/flux.sh needs.
set -eu

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CLUSTER="${CLUSTER:-ledger-lab}"
NAMESPACE="${NAMESPACE:-ledger-lab}"
VALUES="$ROOT/infra/e2e/values.yaml"
SECRET_VALUES=ledger-lab-values
VALUES_KEY=values.yaml
POINTER_SCRIPT=infra/flux/release.sh
LAST_RELEASE=control
# A new node pulls every Flux image first: 3 to 4 minutes each on k3d.
export FLUX_INSTALL_TIMEOUT="${FLUX_INSTALL_TIMEOUT:-15m}"
# A first install pulls Kafka, Postgres and the rest before its chain.
export CHAIN_TIMEOUT_SECONDS="${CHAIN_TIMEOUT_SECONDS:-1800}"
STOPPED=124

[ $# -eq 1 ] || { echo "usage: $0 <commit>" >&2; exit 2; }
base=$(git -C "$ROOT" rev-parse --verify --quiet "$1^{commit}") || { echo "no commit $1" >&2; exit 2; }
git -C "$ROOT" cat-file -e "$base:$POINTER_SCRIPT" 2>/dev/null \
  || { echo "$1 has no $POINTER_SCRIPT: from before Flux, too old to install as a base" >&2; exit 2; }

CLUSTER="$CLUSTER" "$ROOT/infra/k3d/cluster.sh"
k() { kubectl --namespace "$NAMESPACE" "$@"; }

running=no
if k get "helmrelease/$LAST_RELEASE" >/dev/null 2>&1; then running=yes; fi
if [ "$running" = yes ]; then
  # The services refuse to start beside partitions cut for another period length.
  if ! k get secret "$SECRET_VALUES" -o "go-template={{index .data \"$VALUES_KEY\"}}" 2>/dev/null | base64 -d | cmp -s - "$VALUES"; then
    echo "the cluster runs a bank with other values than $VALUES: remove it first (infra/k3d/down.sh)" >&2
    exit 1
  fi
  # A release check counts what a bank that has just started still does slowly.
  "$ROOT/infra/e2e/scenario.py" steady --commit "$base" --cluster "$CLUSTER" --namespace "$NAMESPACE"
else
  kubectl create namespace "$NAMESPACE" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
  k create secret generic "$SECRET_VALUES" "--from-file=$VALUES_KEY=$VALUES" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
fi

if [ -z "${E2E_DEADLINE:-}" ]; then
  CLUSTER="$CLUSTER" NAMESPACE="$NAMESPACE" WAIT=1 "$ROOT/infra/k3d/flux.sh" "$base"
  exit 0
fi
left=$((E2E_DEADLINE - $(date +%s)))
if [ "$left" -le 0 ]; then
  echo "the run's time (E2E_DEADLINE) ran out before the pointer was moved to $base" >&2
  exit 1
fi
status=0
CLUSTER="$CLUSTER" NAMESPACE="$NAMESPACE" WAIT=1 timeout "$left" "$ROOT/infra/k3d/flux.sh" "$base" || status=$?
if [ "$status" -eq "$STOPPED" ]; then
  echo "the bank did not reach $base before the run's time ran out (E2E_DEADLINE): stopped after ${left}s" >&2
fi
exit "$status"
