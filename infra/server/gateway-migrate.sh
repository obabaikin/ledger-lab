#!/bin/sh
# Applies the gateway's migrations of a commit ahead of its deploy, for a migration that locks a table (ADR 0026):
# only inside a declared maintenance window, with the load generator stopped and started again whatever the outcome.
# The running gateway keeps serving on the new schema; Flux deploys the commit afterwards as usual.
# Usage: infra/server/gateway-migrate.sh <commit>
# In k3d: SERVER_KUBECONFIG="$(k3d kubeconfig write ledger-lab)" infra/server/gateway-migrate.sh <commit>
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=lib.sh
. "$HERE/lib.sh"

MIGRATIONS=gateway/src/main/resources/db/migration
# The version of the gateway's own Flyway.
FLYWAY_IMAGE=flyway/flyway:12.4.0-alpine@sha256:b43c3d9b7227687682a9124451ac3dbc9b0003eca65290ad1dcda760345bc680
# Measured peak 117 MiB; it runs while the generator's 1080 MiB are free.
FLYWAY_MEMORY=192Mi
POD=gateway-migrate
CONFIGMAP=gateway-migrations
GENERATOR=generator
GENERATOR_REPLICAS=1
FLUX_RELEASES=helmreleases.helm.toolkit.fluxcd.io
NO_RESOURCE_TYPE="the server doesn't have a resource type"
NOT_FOUND="(NotFound)"
# Waiting reasons of a pod that will not start by itself.
STUCK_REASONS="ErrImagePull ImagePullBackOff InvalidImageName CreateContainerConfigError"
GENERATOR_STOP_SECONDS="${GENERATOR_STOP_SECONDS:-180}"
MIGRATE_TIMEOUT_SECONDS="${MIGRATE_TIMEOUT_SECONDS:-1800}"
POLL_SECONDS="${POLL_SECONDS:-2}"
NOBODY=65534

if [ $# -ne 1 ]; then
  echo "usage: $0 <commit>" >&2
  exit 2
fi
commit=$(git -C "$ROOT" rev-parse --verify --quiet "$1^{commit}") || { echo "no commit $1" >&2; exit 2; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/migrations"
for path in $(git -C "$ROOT" ls-tree --name-only "$commit" "$MIGRATIONS/"); do
  case "${path##*/}" in
    V*__*.sql) git -C "$ROOT" show "$commit:$path" >"$work/migrations/${path##*/}" ;;
  esac
done
target=$(for file in "$work"/migrations/V*__*.sql; do
  [ -f "$file" ] && basename "$file"
done | sed -n 's/^V\([0-9][0-9._]*\)__.*/\1/p' | tr _ . | sort -V | tail -n 1)
if [ -z "$target" ]; then
  echo "$commit has no migrations in $MIGRATIONS" >&2
  exit 2
fi

require_cluster
window=$(psql_admin -tA <<'SQL'
SELECT to_char(ends_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI"Z"') FROM control.maintenance_windows
WHERE cancelled_at IS NULL AND starts_at <= now() AND now() < ends_at ORDER BY ends_at DESC LIMIT 1;
SQL
)
if [ -z "$window" ]; then
  echo "no maintenance window now: declare one with infra/server/maintenance.sh add; nothing was changed" >&2
  exit 1
fi
if kubectl --namespace "$NAMESPACE" get pod "$POD" >/dev/null 2>&1; then
  echo "a pod $POD is left from another run: kubectl -n $NAMESPACE delete pod $POD configmap $CONFIGMAP; nothing was changed" >&2
  exit 1
fi
# Flux's drift detection would start the generator again in the middle of the migration.
if suspended=$(kubectl --namespace "$NAMESPACE" get "$FLUX_RELEASES" "$GENERATOR" -o jsonpath='{.spec.suspend}' 2>"$work/flux-error"); then
  [ "$suspended" = true ] && flux_release=already-suspended || flux_release=active
elif grep -qF -e "$NO_RESOURCE_TYPE" -e "$NOT_FOUND" "$work/flux-error"; then
  flux_release=none
else
  echo "cannot tell whether Flux deploys the generator: $(cat "$work/flux-error"); nothing was changed" >&2
  exit 1
fi
echo "maintenance window until $window; migrating the gateway to version $target of $(git -C "$ROOT" rev-parse --short "$commit")"

generator_stopped=false
release_suspended=false
finish() {
  status=$?
  trap - EXIT INT TERM HUP
  kubectl --namespace "$NAMESPACE" delete pod "$POD" --ignore-not-found --wait=false >/dev/null ||
    echo "could not delete the pod $POD: delete it by hand" >&2
  kubectl --namespace "$NAMESPACE" delete configmap "$CONFIGMAP" --ignore-not-found >/dev/null ||
    echo "could not delete the configmap $CONFIGMAP: delete it by hand" >&2
  if [ "$generator_stopped" = true ]; then
    if kubectl --namespace "$NAMESPACE" scale deployment "$GENERATOR" --replicas="$GENERATOR_REPLICAS" >/dev/null; then
      echo "the generator is started again"
    else
      echo "the generator is NOT started: kubectl -n $NAMESPACE scale deployment $GENERATOR --replicas=$GENERATOR_REPLICAS" >&2
      status=1
    fi
  fi
  if [ "$release_suspended" = true ]; then
    if kubectl --namespace "$NAMESPACE" patch "$FLUX_RELEASES" "$GENERATOR" --type merge \
      -p '{"spec":{"suspend":false}}' >/dev/null; then
      echo "Flux manages the generator again"
    else
      echo "Flux does NOT manage the generator: kubectl -n $NAMESPACE patch $FLUX_RELEASES $GENERATOR --type merge -p '{\"spec\":{\"suspend\":false}}'" >&2
      status=1
    fi
  fi
  rm -rf "$work"
  exit "$status"
}
trap finish EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

kubectl --namespace "$NAMESPACE" delete configmap "$CONFIGMAP" --ignore-not-found >/dev/null
kubectl --namespace "$NAMESPACE" create configmap "$CONFIGMAP" --from-file="$work/migrations" >/dev/null

if [ "$flux_release" = active ]; then
  release_suspended=true
  kubectl --namespace "$NAMESPACE" patch "$FLUX_RELEASES" "$GENERATOR" --type merge -p '{"spec":{"suspend":true}}' >/dev/null
fi
generator_stopped=true
kubectl --namespace "$NAMESPACE" scale deployment "$GENERATOR" --replicas=0 >/dev/null
if ! kubectl --namespace "$NAMESPACE" wait --for=delete pod --selector "app.kubernetes.io/name=$GENERATOR" \
  --timeout="${GENERATOR_STOP_SECONDS}s" >/dev/null; then
  echo "the generator's pod did not stop in $GENERATOR_STOP_SECONDS s: no migration" >&2
  exit 1
fi
if [ -n "$(kubectl --namespace "$NAMESPACE" get pod --selector "app.kubernetes.io/name=$GENERATOR" -o name)" ]; then
  echo "a generator pod runs again: no migration" >&2
  exit 1
fi
echo "the generator is stopped"

kubectl --namespace "$NAMESPACE" create -f - >/dev/null <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $POD
  labels: {app.kubernetes.io/name: $POD, app.kubernetes.io/part-of: ledger-lab}
spec:
  restartPolicy: Never
  activeDeadlineSeconds: $MIGRATE_TIMEOUT_SECONDS
  securityContext: {runAsNonRoot: true, runAsUser: $NOBODY, runAsGroup: $NOBODY}
  containers:
    - name: flyway
      image: $FLYWAY_IMAGE
      args: [migrate]
      env:
        - {name: FLYWAY_URL, value: "jdbc:postgresql://postgres:5432/ledgerlab"}
        - {name: FLYWAY_USER, value: gateway}
        - name: FLYWAY_PASSWORD
          valueFrom:
            secretKeyRef: {name: db-passwords, key: gateway}
        - {name: FLYWAY_DEFAULT_SCHEMA, value: gateway}
        - {name: FLYWAY_LOCATIONS, value: "filesystem:/migrations"}
        - {name: FLYWAY_TARGET, value: "$target"}
        - {name: REDGATE_DISABLE_TELEMETRY, value: "true"}
      securityContext:
        allowPrivilegeEscalation: false
        capabilities: {drop: [ALL]}
        readOnlyRootFilesystem: true
      resources:
        limits: {memory: $FLYWAY_MEMORY}
      volumeMounts:
        - {name: migrations, mountPath: /migrations, readOnly: true}
  volumes:
    - name: migrations
      configMap: {name: $CONFIGMAP}
EOF

started=$(date +%s)
waited=0
phase=""
while [ "$waited" -lt "$MIGRATE_TIMEOUT_SECONDS" ]; do
  state=$(kubectl --namespace "$NAMESPACE" get pod "$POD" \
    -o jsonpath='{.status.phase} {.status.containerStatuses[0].state.waiting.reason}')
  phase=${state%% *}
  reason=${state#"$phase"}
  reason=${reason# }
  case "$phase" in Succeeded | Failed) break ;; esac
  if [ -n "$reason" ] && echo " $STUCK_REASONS " | grep -qF " $reason "; then
    echo "the migration pod cannot start ($reason): $(kubectl --namespace "$NAMESPACE" get pod "$POD" \
      -o jsonpath='{.status.containerStatuses[0].state.waiting.message}')" >&2
    exit 1
  fi
  sleep "$POLL_SECONDS"
  waited=$((waited + POLL_SECONDS))
done
kubectl --namespace "$NAMESPACE" logs "pod/$POD" || true
case "$phase" in
  Succeeded) echo "migrated in $(($(date +%s) - started)) s, the pod's start included" ;;
  Failed)
    echo "the migration failed, Flyway's log is above" >&2
    exit 1
    ;;
  *)
    echo "the migration did not end in $MIGRATE_TIMEOUT_SECONDS s (pod $phase): its pod is deleted" >&2
    exit 1
    ;;
esac
