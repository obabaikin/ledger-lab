#!/bin/sh
# Installs Flux watching the deploy branch (release.sh), its notifications and the rights the chart's Prometheus and
# kube-state-metrics need in Flux's namespace.
# Usage: infra/flux/install.sh <git URL of the repository with the deploy branch>; safe to run again.
# WINDOW=off applies the pointer at any time instead of in the window (window.sh).
# FLUX_INSTALL_TIMEOUT: a node without Flux's images needs more.
# Needs kubectl and helm on PATH, pointed at the cluster.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
FLUX_NAMESPACE=flux-system
FLUX_CHART=fluxcd-community/flux2
FLUX_CHART_REPOSITORY=https://fluxcd-community.github.io/helm-charts
FLUX_CHART_VERSION=2.20.0
POINTER_BRANCH=deploy
POINTER_INTERVAL=1m
NAMESPACE="${NAMESPACE:-ledger-lab}"
PROMETHEUS_ACCOUNT=prometheus
METRICS_READER=prometheus-pods
STATE_ACCOUNT=kube-state-metrics
STATE_READER=kube-state-metrics
WINDOW_OFF=off
WINDOW="${WINDOW:-on}"
FLUX_INSTALL_TIMEOUT="${FLUX_INSTALL_TIMEOUT:-5m}"

if [ $# -ne 1 ]; then
  echo "usage: $0 <git URL of the repository with the $POINTER_BRANCH branch>" >&2
  exit 2
fi
url="$1"

helm repo add fluxcd-community "$FLUX_CHART_REPOSITORY" --force-update >/dev/null
# --no-hooks: the pre-install check runs a pod without a memory limit, and the chart offers none to set.
helm upgrade --install flux "$FLUX_CHART" --version "$FLUX_CHART_VERSION" --namespace "$FLUX_NAMESPACE" \
  --create-namespace --no-hooks -f "$HERE/flux-values.yaml" --wait --timeout "$FLUX_INSTALL_TIMEOUT"

kubectl create namespace "$NAMESPACE" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
kubectl apply -f - <<EOF
apiVersion: source.toolkit.fluxcd.io/v1
kind: GitRepository
metadata:
  name: $POINTER_BRANCH
  namespace: $FLUX_NAMESPACE
spec:
  interval: $POINTER_INTERVAL
  url: $url
  ref: {branch: $POINTER_BRANCH}
---
apiVersion: kustomize.toolkit.fluxcd.io/v1
kind: Kustomization
metadata:
  name: $POINTER_BRANCH
  namespace: $FLUX_NAMESPACE
spec:
  interval: $POINTER_INTERVAL
  sourceRef: {kind: GitRepository, name: $POINTER_BRANCH}
  path: ./
  # A release left out of the pointer by mistake must not uninstall a service with its data.
  prune: false
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: $METRICS_READER
  namespace: $FLUX_NAMESPACE
rules:
  - apiGroups: [""]
    resources: ["pods"]
    verbs: ["get", "list", "watch"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: $METRICS_READER
  namespace: $FLUX_NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: $METRICS_READER
subjects:
  - kind: ServiceAccount
    name: $PROMETHEUS_ACCOUNT
    namespace: $NAMESPACE
---
# kube-state-metrics asks for every kind it reads in every namespace, so for the pods and HelmReleases too.
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: $STATE_READER
  namespace: $FLUX_NAMESPACE
rules:
  - apiGroups: ["batch"]
    resources: ["jobs"]
    verbs: ["list", "watch"]
  - apiGroups: [""]
    resources: ["pods"]
    verbs: ["list", "watch"]
  - apiGroups: ["helm.toolkit.fluxcd.io"]
    resources: ["helmreleases"]
    verbs: ["list", "watch"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: $STATE_READER
  namespace: $FLUX_NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: $STATE_READER
subjects:
  - kind: ServiceAccount
    name: $STATE_ACCOUNT
    namespace: $NAMESPACE
EOF

NAMESPACE="$NAMESPACE" "$HERE/notifications.sh" | kubectl apply -f -

if [ "$WINDOW" = "$WINDOW_OFF" ]; then
  NAMESPACE="$NAMESPACE" "$HERE/window.sh" | kubectl delete --ignore-not-found -f - >/dev/null
  kubectl --namespace "$FLUX_NAMESPACE" patch kustomization "$POINTER_BRANCH" --type merge -p '{"spec":{"suspend":false}}' >/dev/null
else
  NAMESPACE="$NAMESPACE" "$HERE/window.sh" | kubectl apply -f -
fi
