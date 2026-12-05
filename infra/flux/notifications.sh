#!/bin/sh
# Prints the Flux Provider and Alert that send release events to the chart's Alertmanager; install.sh applies it.
# CHART_VALUES names the chart's values file (alertmanager.port).
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
NAMESPACE="${NAMESPACE:-ledger-lab}"
NAME=deploy-mail
CHART_VALUES="${CHART_VALUES:-$HERE/../helm/ledger-lab/values.yaml}"

port=$(sed -n '/^alertmanager:$/,/^[a-z]/s/^  port: \([0-9]*\)$/\1/p' "$CHART_VALUES")
if [ -z "$port" ]; then
  echo "no alertmanager.port in $CHART_VALUES" >&2
  exit 1
fi
ALERTMANAGER_URL="http://alertmanager.$NAMESPACE:$port/api/v2/alerts/"

cat <<EOF_MANIFEST
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Provider
metadata:
  name: $NAME
  namespace: $NAMESPACE
spec:
  type: alertmanager
  address: $ALERTMANAGER_URL
---
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Alert
metadata:
  name: $NAME
  namespace: $NAMESPACE
spec:
  providerRef: {name: $NAME}
  # info also lets the errors through: a good end is an event too.
  eventSeverity: info
  eventSources:
    - {kind: HelmRelease, name: "*"}
EOF_MANIFEST
