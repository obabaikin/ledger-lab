#!/bin/sh
# Checks gateway-migrate.sh without a cluster: a stub kubectl answers as the cluster and records the calls.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/gateway-migrate.sh"
ROOT="$(cd "$HERE/../.." && pwd)"
MIGRATIONS=gateway/src/main/resources/db/migration
WINDOW_END=2026-12-20T05:00Z
UP_TO_DATE='Schema "gateway" is up to date. No migration necessary.'
BAD_PASSWORD='ERROR: Unable to obtain connection from database: FATAL: password authentication failed for user "gateway"'
failures=0
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

check() {
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1: got '$2', expected '$3'"
    failures=$((failures + 1))
  fi
}

# WINDOW: the window's end psql prints, empty for none; PHASE: the migration pod's last phase; LOG: its log;
# LEFT_POD: a pod from another run exists.
tools="$work/tools"
mkdir -p "$tools"
cat >"$tools/kubectl" <<'EOF'
#!/bin/sh
echo "kubectl $*" >>"$CALLS"
case "$*" in
  "get --raw /readyz"*) ;;
  *"exec -i postgres-0 -- psql"*) cat >/dev/null; [ -z "$WINDOW" ] || echo "$WINDOW" ;;
  *"get pod gateway-migrate -o jsonpath"*) echo "$PHASE" ;;
  *"get pod gateway-migrate") [ "$LEFT_POD" = yes ] || { echo 'Error from server (NotFound)' >&2; exit 1; } ;;
  *"create configmap"*)
    for arg in "$@"; do
      case "$arg" in --from-file=*) ls "${arg#--from-file=}" >"$CONFIGMAP_FILES" ;; esac
    done ;;
  *"create -f -"*) cat >"$POD_MANIFEST" ;;
  *" logs "*) echo "$LOG" ;;
esac
exit 0
EOF
chmod +x "$tools/kubectl"
touch "$work/kubeconfig"
calls="$work/calls"

migrate() {
  : >"$calls"
  : >"$work/pod.yaml"
  : >"$work/configmap"
  status=0
  env PATH="$tools:$PATH" CALLS="$calls" POD_MANIFEST="$work/pod.yaml" CONFIGMAP_FILES="$work/configmap" \
    SERVER_KUBECONFIG="$work/kubeconfig" CONFIG_DIR="$work/config" NAMESPACE=ledger-lab POLL_SECONDS="${POLL_SECONDS:-0}" \
    WINDOW="${WINDOW-$WINDOW_END}" PHASE="${PHASE:-Succeeded}" LOG="${LOG:-$UP_TO_DATE}" LEFT_POD="${LEFT_POD:-no}" \
    "$SCRIPT" "$@" >"$work/out" 2>"$work/err" || status=$?
  echo "$status"
}
changes() { grep -cE 'kubectl .*(scale|create|delete) ' "$calls" || true; }
generator_scales() { sed -n 's/^kubectl .*scale deployment generator --replicas=\([0-9]*\)$/\1/p' "$calls" | tr '\n' ' '; }

check "without a commit the script exits 2" "$(migrate)" 2
check "an unknown commit: the script exits 2 before the cluster" "$(migrate no-such-commit) $(wc -l <"$calls" | tr -d ' ')" "2 0"

check "outside a maintenance window the script refuses" "$(WINDOW='' migrate HEAD)" 1
check "outside a maintenance window the script changes nothing in the cluster" "$(changes)" 0
check "outside a maintenance window the script says so" "$(grep -c 'no maintenance window now' "$work/err")" 1

check "a pod left from another run: the script refuses" "$(LEFT_POD=yes migrate HEAD)" 1
check "a pod left from another run: the script changes nothing in the cluster" "$(changes)" 0

check "a repeated run on a migrated schema exits 0" "$(migrate HEAD)" 0
check "a repeated run prints Flyway's log" "$(grep -c "$UP_TO_DATE" "$work/out")" 1
check "a repeated run stops the generator, then starts it again" "$(generator_scales)" "0 1 "
stopped_at=$(grep -n 'scale deployment generator --replicas=0' "$calls" | cut -d: -f1)
created_at=$(grep -n 'create -f -' "$calls" | cut -d: -f1)
check "the generator is stopped before the migration pod is created" "$([ "$stopped_at" -lt "$created_at" ] && echo before)" before
check "the script waits for the generator's pod to go" \
  "$(grep -c 'wait --for=delete pod --selector app.kubernetes.io/name=generator' "$calls")" 1
check "the pod and the configmap are deleted after the run" \
  "$(grep -c 'delete pod gateway-migrate' "$calls") $(grep -c 'delete configmap gateway-migrations' "$calls")" "1 2"

last=$(git -C "$ROOT" ls-tree --name-only HEAD "$MIGRATIONS/" | sed -n 's|.*/V\([0-9]*\)__.*|\1|p' | sort -n | tail -n 1)
check "the migrations come from the commit" \
  "$(tr '\n' ' ' <"$work/configmap")" "$(git -C "$ROOT" ls-tree --name-only HEAD "$MIGRATIONS/" | sed 's|.*/||' | tr '\n' ' ')"
check "the target is the commit's last migration" "$(grep -c "FLYWAY_TARGET, value: \"$last\"" "$work/pod.yaml")" 1
check "an older commit's migrations end at its own last version" \
  "$(migrate "$(git -C "$ROOT" log -n 1 --format=%H -- "$MIGRATIONS/V${last}__*")^" >/dev/null; grep -c "FLYWAY_TARGET, value: \"$((last - 1))\"" "$work/pod.yaml")" 1
check "the Flyway image is pinned by digest" "$(grep -cE '^ +image: flyway/flyway:[0-9.]+-alpine@sha256:[0-9a-f]{64}$' "$work/pod.yaml")" 1
check "the migration pod has a memory limit" "$(grep -cE '^ +limits: \{memory: [0-9]+Mi\}$' "$work/pod.yaml")" 1
check "the password comes from the chart's Secret, not from the script" \
  "$(grep -c 'secretKeyRef: {name: db-passwords, key: gateway}' "$work/pod.yaml") $(grep -c 'name: FLYWAY_PASSWORD, value' "$work/pod.yaml")" "1 0"
check "Flyway works in the gateway's schema as the gateway" \
  "$(grep -cE 'FLYWAY_DEFAULT_SCHEMA, value: gateway|FLYWAY_USER, value: gateway' "$work/pod.yaml")" 2

check "a failed migration exits non-zero" "$(PHASE=Failed LOG="$BAD_PASSWORD" migrate HEAD)" 1
check "a failed migration still starts the generator again" "$(generator_scales)" "0 1 "
check "a failed migration prints Flyway's error" "$(grep -c 'password authentication failed' "$work/out")" 1
check "a migration that does not end exits non-zero and starts the generator again" \
  "$(PHASE=Running MIGRATE_TIMEOUT_SECONDS=1 POLL_SECONDS=1 migrate HEAD) $(generator_scales)" "1 0 1 "

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "all passed"
