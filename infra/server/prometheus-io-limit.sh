#!/bin/sh
# Temporary, until the limit is decided: keeps Prometheus' disk reads and writes at 3 MB/s after its pod is replaced.
# Set only once Prometheus is ready: replaying its WAL at 3 MB/s would keep it without metrics for minutes.
set -eu

DEVICE=8:0
BYTES_PER_SECOND=3145728
NAMESPACE=ledger-lab
TAG=prometheus-io-limit

id=$(k3s crictl ps --name '^prometheus$' --state running -q | head -1)
[ -n "$id" ] || exit 0
cgroup=$(find /sys/fs/cgroup/kubepods.slice -type d -name "cri-containerd-$id*.scope" | head -1)
[ -n "$cgroup" ] || exit 0
short=$(echo "$id" | cut -c1-12)

if grep -q "^$DEVICE rbps=$BYTES_PER_SECOND wbps=$BYTES_PER_SECOND " "$cgroup/io.max"; then
  exit 0
fi

address=$(k3s kubectl -n "$NAMESPACE" get svc prometheus -o jsonpath='{.spec.clusterIP}:{.spec.ports[0].port}')
if ! curl -sf -m 5 "http://$address/-/ready" >/dev/null; then
  logger -t "$TAG" "container $short is not ready yet, no limit set"
  exit 0
fi

echo "$DEVICE rbps=$BYTES_PER_SECOND wbps=$BYTES_PER_SECOND" >"$cgroup/io.max"
logger -t "$TAG" "container $short: io.max $(grep "^$DEVICE " "$cgroup/io.max")"
