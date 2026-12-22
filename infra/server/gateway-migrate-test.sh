#!/bin/sh
# Checks gateway-migrate.sh without a cluster and without this repository's history (CI clones one commit): the script
# runs from a scratch repository of its own commits, a stub kubectl answers as the cluster and records the calls.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
MIGRATIONS=gateway/src/main/resources/db/migration
WINDOW_END=2026-12-20T05:00Z
UP_TO_DATE='Schema "gateway" is up to date. No migration necessary.'
BAD_PASSWORD='ERROR: Unable to obtain connection from database: FATAL: password authentication failed for user "gateway"'
NO_SECRET='secret "db-passwords" not found'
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

repo="$work/repo"
mkdir -p "$repo/infra/server" "$repo/$MIGRATIONS"
cp "$HERE/gateway-migrate.sh" "$HERE/lib.sh" "$repo/infra/server/"
SCRIPT="$repo/infra/server/gateway-migrate.sh"
commit_all() {
  git -C "$repo" add -A
  git -C "$repo" -c user.name=test -c user.email=test@example.invalid commit -q -m "$1"
}
git -C "$repo" init -q
echo "CREATE TABLE a (id int);" >"$repo/$MIGRATIONS/V1__a.sql"
echo "CREATE TABLE b (id int);" >"$repo/$MIGRATIONS/V2__b.sql"
commit_all old
old=$(git -C "$repo" rev-parse HEAD)
echo "CREATE INDEX c ON b (id);" >"$repo/$MIGRATIONS/V3__c.sql"
echo "not a migration" >"$repo/$MIGRATIONS/README.md"
commit_all new
echo "CREATE TABLE d (id int);" >"$repo/$MIGRATIONS/V4__not_committed.sql"

# WINDOW: the window's end psql prints, empty for none; PHASE and WAITING: the migration pod's last phase and its
# container's waiting reason; LOG: its log; LEFT_POD: a pod from another run exists; FLUX: the generator's HelmRelease
# (active, suspended, none, unreadable); GENERATOR_LEFT: a generator pod exists after the wait for its deletion.
tools="$work/tools"
mkdir -p "$tools"
cat >"$tools/kubectl" <<'EOF'
#!/bin/sh
echo "kubectl $*" >>"$CALLS"
case "$*" in
  "get --raw /readyz"*) ;;
  *"exec -i postgres-0 -- psql"*) cat >/dev/null; [ -z "$WINDOW" ] || echo "$WINDOW" ;;
  *"get helmreleases.helm.toolkit.fluxcd.io generator"*)
    case "$FLUX" in
      active) ;;
      suspended) printf true ;;
      none) echo "error: the server doesn't have a resource type \"helmreleases\"" >&2; exit 1 ;;
      *) echo "Unable to connect to the server: EOF" >&2; exit 1 ;;
    esac ;;
  *"get pod --selector app.kubernetes.io/name=generator"*) [ "$GENERATOR_LEFT" != yes ] || echo pod/generator-1 ;;
  *"state.waiting.message"*) echo "$NO_SECRET" ;;
  *"get pod gateway-migrate -o jsonpath"*) echo "$PHASE $WAITING" ;;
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
    WINDOW="${WINDOW-$WINDOW_END}" PHASE="${PHASE:-Succeeded}" WAITING="${WAITING:-}" LOG="${LOG:-$UP_TO_DATE}" \
    LEFT_POD="${LEFT_POD:-no}" FLUX="${FLUX:-active}" GENERATOR_LEFT="${GENERATOR_LEFT:-no}" NO_SECRET="$NO_SECRET" \
    "$SCRIPT" "$@" >"$work/out" 2>"$work/err" || status=$?
  echo "$status"
}
changes() { grep -cE 'kubectl .*(scale|create|delete|patch) ' "$calls" || true; }
generator_scales() { sed -n 's/^kubectl .*scale deployment generator --replicas=\([0-9]*\)$/\1/p' "$calls" | tr '\n' ' '; }
release_suspends() { sed -n 's/^kubectl .*patch helmreleases.helm.toolkit.fluxcd.io generator .*"suspend":\([a-z]*\).*/\1/p' "$calls" | tr '\n' ' '; }
line_of() { grep -n -e "$1" "$calls" | head -n 1 | cut -d: -f1; }
in_order() {
  previous=0
  for pattern in "$@"; do
    at=$(line_of "$pattern")
    if [ -z "$at" ] || [ "$at" -le "$previous" ]; then
      echo "not in order at '$pattern'"
      return
    fi
    previous=$at
  done
  echo in order
}

check "the gateway's migrations are where the script reads them" \
  "$(ls "$ROOT/$MIGRATIONS"/V*__*.sql >/dev/null 2>&1 && echo found)" found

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

check "Flux's generator release is suspended before the generator stops and resumed after it starts again" \
  "$(release_suspends)$(in_order '"suspend":true' 'replicas=0' 'create -f -' 'replicas=1' '"suspend":false')" \
  "true false in order"
check "the generator's pods are counted after the wait for their deletion, before the migration pod" \
  "$(in_order 'wait --for=delete' 'get pod --selector app.kubernetes.io/name=generator' 'create -f -')" "in order"
check "the migrations come from the commit, not the working tree" "$(tr '\n' ' ' <"$work/configmap")" "V1__a.sql V2__b.sql V3__c.sql "
check "the target is the commit's last migration" "$(grep -c 'FLYWAY_TARGET, value: "3"' "$work/pod.yaml")" 1
check "the Flyway image is pinned by digest" "$(grep -cE '^ +image: flyway/flyway:[0-9.]+-alpine@sha256:[0-9a-f]{64}$' "$work/pod.yaml")" 1
check "the migration pod has a memory limit" "$(grep -cE '^ +limits: \{memory: [0-9]+Mi\}$' "$work/pod.yaml")" 1
check "the password comes from the chart's Secret, not from the script" \
  "$(grep -c 'secretKeyRef: {name: db-passwords, key: gateway}' "$work/pod.yaml") $(grep -c 'name: FLYWAY_PASSWORD, value' "$work/pod.yaml")" "1 0"
check "Flyway works in the gateway's schema as the gateway" \
  "$(grep -cE 'FLYWAY_DEFAULT_SCHEMA, value: gateway|FLYWAY_USER, value: gateway' "$work/pod.yaml")" 2

check "an older commit's migrations end at its own last version" \
  "$(migrate "$old" >/dev/null; grep -c 'FLYWAY_TARGET, value: "2"' "$work/pod.yaml") $(tr '\n' ' ' <"$work/configmap")" \
  "1 V1__a.sql V2__b.sql "

check "a failed migration exits non-zero" "$(PHASE=Failed LOG="$BAD_PASSWORD" migrate HEAD)" 1
check "a failed migration still starts the generator again" "$(generator_scales)" "0 1 "
check "a failed migration prints Flyway's error" "$(grep -c 'password authentication failed' "$work/out")" 1
check "a migration that does not end exits non-zero and starts the generator again" \
  "$(PHASE=Running MIGRATE_TIMEOUT_SECONDS=1 POLL_SECONDS=1 migrate HEAD) $(generator_scales)" "1 0 1 "
check "a failed migration still resumes Flux's generator release" \
  "$(PHASE=Failed migrate HEAD) $(release_suspends)" "1 true false "

check "a generator release suspended before the run stays suspended" "$(FLUX=suspended migrate HEAD) $(release_suspends)" "0 "
check "without Flux the script migrates" "$(FLUX=none migrate HEAD) $(release_suspends)$(generator_scales)" "0 0 1 "
check "when Flux cannot be read the script refuses, changing nothing" "$(FLUX=unreadable migrate HEAD) $(changes)" "1 0"

check "a generator pod still there: no migration pod, the generator and its release come back" \
  "$(GENERATOR_LEFT=yes migrate HEAD) $(grep -c 'create -f -' "$calls") $(generator_scales)$(release_suspends)" \
  "1 0 0 1 true false "

check "a migration pod that cannot start fails at the first poll, not at the timeout" \
  "$(PHASE=Pending WAITING=CreateContainerConfigError MIGRATE_TIMEOUT_SECONDS=3 POLL_SECONDS=1 migrate HEAD) $(grep -c 'get pod gateway-migrate -o jsonpath={.status.phase}' "$calls")" \
  "1 1"
check "a migration pod that cannot start: the reason and Kubernetes' message are printed" \
  "$(grep -c "cannot start (CreateContainerConfigError): $NO_SECRET" "$work/err")" 1
check "a migration pod that cannot start: the generator and its release come back" "$(generator_scales)$(release_suspends)" "0 1 true false "
check "an image that cannot be pulled fails at the first poll" \
  "$(PHASE=Pending WAITING=ImagePullBackOff MIGRATE_TIMEOUT_SECONDS=3 POLL_SECONDS=1 migrate HEAD) $(grep -c 'get pod gateway-migrate -o jsonpath={.status.phase}' "$calls")" \
  "1 1"
check "a pod still creating its container is waited for" \
  "$(PHASE=Pending WAITING=ContainerCreating MIGRATE_TIMEOUT_SECONDS=2 POLL_SECONDS=1 migrate HEAD) $(grep -c 'get pod gateway-migrate -o jsonpath={.status.phase}' "$calls")" \
  "1 2"

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "all passed"
