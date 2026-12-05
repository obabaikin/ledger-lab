#!/bin/sh
# Prints the deploy pointer (release.yaml) for a commit: one HelmRelease per part of the bank, each
# waiting for the one before (ADR 0024).
# Usage: infra/flux/release.sh <commit> <git URL of the repository> [<values file in the repository> ...]
# PREVIOUS_RELEASE: release.yaml of the last fully deployed pointer (deployed-release.sh), not the one before.
# A service with a new tag gets the release check; a changed chart or values file checks the platform and every
# service, as can a commit not in this repository; none without PREVIOUS_RELEASE.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
NAMESPACE="${NAMESPACE:-ledger-lab}"
CHART=infra/helm/ledger-lab
# Shared parts first, then each service after the ones it calls or that read its output.
CHAIN="platform reporting ledger gateway generator control"
MODULES="ledger:ledger-service gateway:gateway generator:generator control:control reporting:reporting"
# Passwords and keys stay in the cluster's Secret, never in git.
SECRET_VALUES=ledger-lab-values
# Above the chart's setupWaitSeconds and a service's start under load.
RELEASE_TIMEOUT=10m
SOURCE_INTERVAL=1h
PREVIOUS_RELEASE="${PREVIOUS_RELEASE:-}"

if [ $# -lt 2 ]; then
  echo "usage: $0 <commit> <git URL> [<values file> ...]" >&2
  exit 2
fi
commit=$(git rev-parse --verify --quiet "$1^{commit}") || { echo "no commit $1" >&2; exit 2; }
url="$2"
shift 2
for file in "$@"; do
  git cat-file -e "$commit:$file" 2>/dev/null || { echo "no $file at $commit" >&2; exit 2; }
done
if [ -n "$PREVIOUS_RELEASE" ] && [ ! -r "$PREVIOUS_RELEASE" ]; then
  echo "no previous release file $PREVIOUS_RELEASE" >&2
  exit 2
fi
version=$(git describe --tags --match 'v[0-9]*' --long --always "$commit")

# Quoted: a commit, tag or version of digits alone is a number to YAML.
commit_line() { echo "  ref: {commit: \"$1\"}"; }
tag_line() { echo "    services: {$1: {tag: \"$2\"}}"; }
previous_tag() {
  [ -n "$PREVIOUS_RELEASE" ] || return 0
  sed -n "s/^$(tag_line "$1" '\([0-9a-f]*\)')\$/\1/p" "$PREVIOUS_RELEASE"
}

chart_changed=false
if [ -n "$PREVIOUS_RELEASE" ]; then
  deployed=$(sed -n "s/^$(commit_line '\([0-9a-f]*\)')\$/\1/p" "$PREVIOUS_RELEASE")
  if [ -z "$deployed" ] || ! git cat-file -e "$deployed^{commit}" 2>/dev/null; then
    echo "no commit '$deployed' of $PREVIOUS_RELEASE here to compare the chart with: every service is checked" >&2
    chart_changed=true
  elif ! git -C "$(git rev-parse --show-toplevel)" diff --quiet "$deployed" "$commit" -- "$CHART" "$@"; then
    chart_changed=true
  fi
fi

cat <<EOF
apiVersion: source.toolkit.fluxcd.io/v1
kind: GitRepository
metadata:
  name: ledger-lab
  namespace: $NAMESPACE
spec:
  interval: $SOURCE_INTERVAL
  url: $url
$(commit_line "$commit")
EOF

previous=""
for component in $CHAIN; do
  tag=""
  for pair in $MODULES; do
    if [ "${pair%%:*}" = "$component" ]; then tag=$("$HERE/../ci/module-tag.sh" "${pair#*:}" "$commit"); fi
  done
  checked=false
  if [ "$component" = platform ]; then
    checked="$chart_changed"
  elif [ -n "$tag" ]; then
    before=$(previous_tag "$component")
    if [ "$chart_changed" = true ] || { [ -n "$before" ] && [ "$before" != "$tag" ]; }; then checked=true; fi
  fi
  cat <<EOF
---
apiVersion: helm.toolkit.fluxcd.io/v2
kind: HelmRelease
metadata:
  name: $component
  namespace: $NAMESPACE
spec:
  releaseName: $component
  interval: $SOURCE_INTERVAL
  timeout: $RELEASE_TIMEOUT
  # A failed release rolls back and stays failed, so the ones after it do not start.
  upgrade:
    remediation: {retries: 0, remediateLastFailure: true, ignoreTestFailures: false}
  driftDetection: {mode: enabled}
EOF
  if [ -n "$tag" ] || [ "$checked" = true ]; then
    echo "  test: {enable: true}"
  fi
  if [ -n "$previous" ]; then
    echo "  dependsOn: [{name: $previous}]"
  fi
  cat <<EOF
  chart:
    spec:
      chart: $CHART
      sourceRef: {kind: GitRepository, name: ledger-lab}
      reconcileStrategy: Revision
      valuesFiles:
        - $CHART/values.yaml
EOF
  for file in "$@"; do
    echo "        - $file"
  done
  cat <<EOF
  valuesFrom:
    - {kind: Secret, name: $SECRET_VALUES, optional: true}
  values:
    component: $component
    version: "$version"
EOF
  if [ -n "$tag" ]; then
    tag_line "$component" "$tag"
  fi
  if [ "$checked" = true ]; then
    echo "    releaseCheck: {enabled: true}"
  fi
  previous="$component"
done
