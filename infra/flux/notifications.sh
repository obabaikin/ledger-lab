#!/bin/sh
# What Flux reports of the releases, sent to the chart's Alertmanager, which mails the ends of a deploy (the chart's
# templates/alertmanager.yaml chooses which). Prints the manifest of the Provider and the Alert; install.sh applies it.
# GITHUB_URL, the repository's address on GitHub, adds the Providers and Alerts that tell GitHub of the pointer's end;
# they read the token from the Secret GITHUB_SECRET in Flux's namespace (docs/guides/operations.md).
# CHART_VALUES names the chart's values file, whose alertmanager.port is the port Alertmanager listens on.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
NAMESPACE="${NAMESPACE:-ledger-lab}"
NAME=deploy-mail
CHART_VALUES="${CHART_VALUES:-$HERE/../helm/ledger-lab/values.yaml}"
FLUX_NAMESPACE=flux-system
POINTER=deploy
STATUS_NAME=deploy-status
DISPATCH_NAME=deploy-dispatch

port=$(sed -n '/^alertmanager:$/,/^[a-z]/s/^  port: \([0-9]*\)$/\1/p' "$CHART_VALUES")
if [ -z "$port" ]; then
  echo "no alertmanager.port in $CHART_VALUES" >&2
  exit 1
fi
# The chart's Service of Alertmanager and Alertmanager's path for new alerts.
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
  # info also lets the errors through: a deploy's good end is an event as well as its failure.
  eventSeverity: info
  eventSources:
    - {kind: HelmRelease, name: "*"}
EOF_MANIFEST

if [ -z "${GITHUB_URL:-}" ]; then
  exit 0
fi
: "${GITHUB_SECRET:?GITHUB_SECRET names the Secret with the GitHub token}"
# The ends of the pointer's Kustomization go to GitHub: a commit status on the pointer's commit of the deploy branch,
# which move-pointer.sh reads before it moves the pointer, and a repository_dispatch that starts that run.
# The Kustomization waits for its releases (install.sh), so its end is the end of the whole chain.
cat <<EOF_MANIFEST
---
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Provider
metadata:
  name: $STATUS_NAME
  namespace: $FLUX_NAMESPACE
spec:
  type: github
  address: $GITHUB_URL
  secretRef: {name: $GITHUB_SECRET}
---
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Alert
metadata:
  name: $STATUS_NAME
  namespace: $FLUX_NAMESPACE
spec:
  providerRef: {name: $STATUS_NAME}
  eventSeverity: info
  eventSources:
    - {kind: Kustomization, name: $POINTER}
---
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Provider
metadata:
  name: $DISPATCH_NAME
  namespace: $FLUX_NAMESPACE
spec:
  type: githubdispatch
  address: $GITHUB_URL
  secretRef: {name: $GITHUB_SECRET}
---
apiVersion: notification.toolkit.fluxcd.io/v1beta3
kind: Alert
metadata:
  name: $DISPATCH_NAME
  namespace: $FLUX_NAMESPACE
spec:
  providerRef: {name: $DISPATCH_NAME}
  eventSeverity: info
  eventSources:
    - {kind: Kustomization, name: $POINTER}
EOF_MANIFEST
