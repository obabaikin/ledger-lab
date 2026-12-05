#!/bin/sh
# Local k3d cluster the size of the target node with the working tree's images and the chart as one release.
# Needs docker, k3d, kubectl and helm on PATH (versions in README). Safe to run again: rebuilds and upgrades.
set -eu

CLUSTER="${CLUSTER:-ledger-lab}"
NAMESPACE="${NAMESPACE:-ledger-lab}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RELEASE=ledger-lab

CLUSTER="$CLUSTER" "$ROOT/infra/k3d/cluster.sh"
if kubectl --namespace "$NAMESPACE" get helmreleases.helm.toolkit.fluxcd.io -o name 2>/dev/null | grep -q .; then
  echo "Flux deploys this cluster (infra/k3d/flux.sh); one release beside its six would own the same objects" >&2
  exit 1
fi

# Tagged by the module's files, so an unchanged service keeps its pods.
tags=""
for pair in $(CLUSTER="$CLUSTER" "$ROOT/infra/k3d/images.sh"); do
  tags="$tags --set services.${pair%%=*}.tag=${pair#*=}"
done

VERSION="$(git -C "$ROOT" describe --tags --match 'v[0-9]*' --long --always --dirty=+changes)"
# Values set before stay unless set again: services refuse partitions cut for another period length.
previous=""
if helm status "$RELEASE" --namespace "$NAMESPACE" >/dev/null 2>&1; then
  values=$(mktemp)
  trap 'rm -f "$values"' EXIT
  helm get values "$RELEASE" --namespace "$NAMESPACE" -o yaml >"$values"
  if [ "$(cat "$values")" != null ]; then
    previous="-f $values"
  fi
fi
# shellcheck disable=SC2086
helm upgrade --install "$RELEASE" "$ROOT/infra/helm/ledger-lab" --namespace "$NAMESPACE" --create-namespace \
  $previous $tags --set version="$VERSION" --wait --timeout 10m "$@"

NAMESPACE="$NAMESPACE" "$ROOT/infra/k3d/wait-page.sh"
