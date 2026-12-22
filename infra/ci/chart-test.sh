#!/bin/sh
# Checks the chart with helm template, its alert rules with promtool and its Alertmanager config and mails with
# amtool (from PATH or from the chart's images through docker).
set -eu

CHART="$(cd "$(dirname "$0")/../helm/ledger-lab" && pwd)"
failures=0

render() { helm template ledger-lab "$CHART" "$@" 2>/dev/null; }
job_name() {
  job="$1"
  shift
  render "$@" | grep -o "name: $job-[0-9a-f]*" | sed 's/name: //'
}
create_topics() { job_name create-topics "$@"; }
monitor_role() { job_name monitor-role "$@"; }

check() {
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1: got '$2', expected '$3'"
    failures=$((failures + 1))
  fi
}
differs() {
  if [ -n "$2" ] && [ "$2" != "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1: '$2' and '$3' should differ"
    failures=$((failures + 1))
  fi
}
refuses() {
  description="$1"
  expected="$2"
  shift 2
  if output=$(helm template ledger-lab "$CHART" "$@" 2>&1); then
    echo "FAIL: $description: rendered"
    failures=$((failures + 1))
  elif echo "$output" | grep -qF "$expected"; then
    echo "ok: $description"
  else
    echo "FAIL: $description: no '$expected' in: $output"
    failures=$((failures + 1))
  fi
}
renders() {
  description="$1"
  shift
  if output=$(helm template ledger-lab "$CHART" "$@" 2>&1); then
    echo "ok: $description"
  else
    echo "FAIL: $description: $output"
    failures=$((failures + 1))
  fi
}

topics=$(create_topics)
role=$(monitor_role)
differs "the jobs have hash names" "$topics" "create-topics-"
check "same values, same create-topics" "$(create_topics)" "$topics"
check "same values, same monitor-role" "$(monitor_role)" "$role"
check "a new image tag and version leave create-topics" \
  "$(create_topics --set services.control.tag=abc --set version=v9.9.9)" "$topics"
check "a new image tag and version leave monitor-role" \
  "$(monitor_role --set services.control.tag=abc --set version=v9.9.9)" "$role"
differs "more partitions, a new create-topics" "$(create_topics --set kafka.partitions=12)" "$topics"
differs "a longer retention, a new create-topics" "$(create_topics --set retentionHours=5)" "$topics"
check "more partitions leave monitor-role" "$(monitor_role --set kafka.partitions=12)" "$role"
copy=$(mktemp -d)
trap 'rm -rf "$copy"' EXIT
cp -RL "$CHART" "$copy/ledger-lab"
echo "# changed" >>"$copy/ledger-lab/files/create-topics.sh"
original="$CHART"
CHART="$copy/ledger-lab"
changed_topics=$(create_topics)
changed_role=$(monitor_role)
CHART="$original"
differs "a changed create-topics script, a new create-topics" "$changed_topics" "$topics"
check "a changed create-topics script leaves monitor-role" "$changed_role" "$role"
: >"$copy/ledger-lab/files/create-topics.sh"
CHART="$copy/ledger-lab"
refuses "an empty create-topics script" "files/create-topics.sh is empty or missing"
CHART="$original"
differs "a new monitor password, a new monitor-role" "$(monitor_role --set passwords.monitor=other)" "$role"

refuses "accounts.count above a Java int" "accounts.count must be at most 2147483647" --set accounts.count=2147483648
renders "accounts.count of a Java int's highest value" --set accounts.count=2147483647
refuses "retentionHours above a year" "retentionHours must be at most 8760" --set retentionHours=8761
refuses "retentionHours whose milliseconds overflow int64" "retentionHours must be at most 8760" \
  --set retentionHours=3000000000000000000
refuses "retentionHours beyond int64" "retentionHours must be at most 8760" --set-json retentionHours=1e30
refuses "a default pulse outside the options" "load.defaultPulseTps must be one of the options" \
  --set load.defaultPulseTps=950
refuses "a range that is no whole number of steps" "load.maxTps - load.minPulseTps must be a multiple" \
  --set load.maxTps=2050
renders "a base speed off the pulse options' steps" --set load.baseTps=450

control_env() {
  render --show-only templates/services.yaml --set load.minPulseTps=1000 --set load.maxTps=3000 \
    --set load.tpsStep=200 --set load.defaultPulseTps=1400 | grep -F "{name: CONTROL_LOAD_$1," | sed 's/^ *//'
}
check "control's lowest pulse is load.minPulseTps" "$(control_env MINTPS)" '- {name: CONTROL_LOAD_MINTPS, value: "1000"}'
check "control's highest pulse is load.maxTps" "$(control_env MAXTPS)" '- {name: CONTROL_LOAD_MAXTPS, value: "3000"}'
check "control's step is load.tpsStep" "$(control_env TPSSTEP)" '- {name: CONTROL_LOAD_TPSSTEP, value: "200"}'
check "control's first pulse is load.defaultPulseTps" "$(control_env DEFAULTTPS)" \
  '- {name: CONTROL_LOAD_DEFAULTTPS, value: "1400"}'

# Flux builds the chart without symlinks out of its directory, so a linked file arrives empty.
check "the chart holds no symlink" "$(find "$CHART" -type l)" ""

COMPONENTS="platform reporting ledger gateway generator control"
# One document per line, so two renders compare as sets; the release check's upgrade start is the render's own time.
documents() {
  sed 's/{name: UPGRADE_STARTED_AT, value: "[0-9]*"}/{name: UPGRADE_STARTED_AT}/' |
    python3 -c 'import sys; [print(d.strip().replace("\n", "\\n")) for d in sys.stdin.read().split("\n---\n") if d.strip()]' | sort
}
union() {
  for component in $COMPONENTS; do render --set component="$component" "$@"; echo; done | documents
}
whole=$(render | documents)
check "the six components together are the whole chart" "$(union)" "$whole"
check "the six components hold no object twice" "$(union | wc -l)" "$(printf "%s\n" "$whole" | wc -l)"
server_values="$CHART/../../server/values.yaml"
check "the six components together are the whole chart, with the server's values" \
  "$(union -f "$server_values" --set ingress.host=example.org)" \
  "$(render -f "$server_values" --set ingress.host=example.org | documents)"
kinds() { render --set component="$1" | grep -E '^(kind|  name):' | paste -d' ' - - | sort | tr '\n' ';'; }
check "gateway renders only the gateway" "$(kinds gateway)" "kind: Deployment   name: gateway;kind: Service   name: gateway;"
check "ledger renders only the ledger" "$(kinds ledger)" "kind: Service   name: ledger;kind: StatefulSet   name: ledger;"
check "platform renders no workload of the bank's services" \
  "$(render --set component=platform | grep -E '^(kind|  name):' | paste -d' ' - - |
    grep -cE '^kind: (Deployment|StatefulSet) +name: (ledger|gateway|generator|control|reporting)$' || true)" 0
refuses "an unknown component" "component must be empty, platform or one of" --set component=web
check "a service's release checks the bank's numbers too" \
  "$(helm template ledger-lab "$CHART" --set component=gateway --set retentionHours=8761 2>&1 | grep -c 'at most 8760')" 1

checked() { render --set releaseCheck.enabled=true "$@"; }
check_env() {
  variable="$1"
  shift
  checked --set component=gateway "$@" | grep -F "{name: $variable," | sed 's/^ *//'
}
check "a release that is not told to has no release check" "$(render --set component=gateway | grep -c 'release-check' || true)" 0
check "a release told to check carries the check of its own service only, as its helm test" \
  "$(checked --set component=gateway --show-only templates/release-check.yaml |
    grep -E '^(kind|  name|    helm.sh/hook):' | paste -d' ' - - - | tr -s ' ' | sort | tr '\n' ';')" \
  "kind: ConfigMap name: release-check-gateway helm.sh/hook: test;kind: Job name: release-check-gateway helm.sh/hook: test;"
check "the platform told to check carries its own check only, as its helm test" \
  "$(checked --set component=platform | grep -E '^(kind|  name|    helm.sh/hook):' | grep -B1 -A1 'name: release-check' |
    paste -d' ' - - - | tr -s ' ' | sort | tr '\n' ';')" \
  "kind: ConfigMap name: release-check-platform helm.sh/hook: test;kind: Job name: release-check-platform helm.sh/hook: test;"
check "the platform is judged from the moment it was ready, with no rollout of a service" \
  "$(checked --set component=platform --show-only templates/release-check.yaml |
    grep -E '\{name: (JUDGED_SINCE|ROLLOUT_SECONDS),' | sed 's/^ *//')" '- {name: JUDGED_SINCE, value: ready}'
check "the platform and a service are given the one catch-up of releaseCheck.catchUpSeconds" \
  "$(checked --set component=platform --set releaseCheck.catchUpSeconds=20 |
    grep -F '{name: CATCH_UP_SECONDS,' | sed 's/^ *//');$(check_env CATCH_UP_SECONDS --set releaseCheck.catchUpSeconds=20)" \
  '- {name: CATCH_UP_SECONDS, value: "20"};- {name: CATCH_UP_SECONDS, value: "20"}'
check "the chart names the catch-up once" "$(grep -c 'atchUpSeconds:' "$CHART/values.yaml")" 1
for part in platform gateway; do
  refuses "a catch-up not below the settle time, for $part" \
    "releaseCheck.catchUpSeconds must be below releaseCheck.settleSeconds" \
    --set component=$part --set releaseCheck.enabled=true --set releaseCheck.catchUpSeconds=120
done
refuses "a settle time not above the longest grace of the checked services, the catch-up and the scrape interval" \
  "releaseCheck.settleSeconds must be above the longest terminationGraceSeconds" \
  --set component=gateway --set releaseCheck.enabled=true --set services.gateway.terminationGraceSeconds=40 \
  --set releaseCheck.catchUpSeconds=30 --set exporters.scrapeInterval=5s --set releaseCheck.settleSeconds=75
renders "a settle time one second above the longest grace, the catch-up and the scrape interval" \
  --set component=gateway --set releaseCheck.enabled=true --set services.gateway.terminationGraceSeconds=40 \
  --set releaseCheck.catchUpSeconds=30 --set exporters.scrapeInterval=5s --set releaseCheck.settleSeconds=76
refuses "a settle time not above the Kubernetes default grace of a service that names none" \
  "releaseCheck.settleSeconds must be above the longest terminationGraceSeconds" \
  --set component=ledger --set releaseCheck.enabled=true --set releaseCheck.catchUpSeconds=30 \
  --set exporters.scrapeInterval=5s --set releaseCheck.settleSeconds=65
refuses "a scrape interval not in whole seconds" "exporters.scrapeInterval must be whole seconds" \
  --set component=gateway --set releaseCheck.enabled=true --set exporters.scrapeInterval=1m
renders "the end-to-end values with the release check" -f "$original/../../e2e/values.yaml" --set releaseCheck.enabled=true
check "a service is judged from the start of its own upgrade" "$(check_env JUDGED_SINCE)" \
  '- {name: JUDGED_SINCE, value: upgrade}'
upgrade_from=$(date +%s)
started=$(check_env UPGRADE_STARTED_AT | sed -n 's/^- {name: UPGRADE_STARTED_AT, value: "\([0-9]*\)"}$/\1/p')
upgrade_to=$(date +%s)
check "the check is given the upgrade's start, the time Helm renders the release at" \
  "$([ -n "$started" ] && [ "$started" -ge "$upgrade_from" ] && [ "$started" -le "$upgrade_to" ] && echo within)" within
check "the checks of the six components are the whole chart's" "$(union --set releaseCheck.enabled=true)" \
  "$(checked | documents)"
check "the check looks back over its service's rollout" \
  "$(check_env ROLLOUT_SECONDS --set services.gateway.rolloutSeconds=75 --set services.ledger.rolloutSeconds=200)" \
  '- {name: ROLLOUT_SECONDS, value: "75"}'
check "the check waits releaseCheck.settleSeconds" "$(check_env SETTLE_SECONDS --set releaseCheck.settleSeconds=90)" \
  '- {name: SETTLE_SECONDS, value: "90"}'
check "the check's chaos aftermath is chaosAftermathSeconds" \
  "$(check_env CHAOS_AFTERMATH_SECONDS --set chaosAftermathSeconds=45)" \
  '- {name: CHAOS_AFTERMATH_SECONDS, value: "45"}'
check "control's chaos aftermath is the same chaosAftermathSeconds" \
  "$(render --set component=control --set chaosAftermathSeconds=45 | grep -F '{name: CONTROL_OUTSIDE_CHAOSAFTERMATH,' |
    sed 's/^ *//')" \
  '- {name: CONTROL_OUTSIDE_CHAOSAFTERMATH, value: "45s"}'
check "the check and control ask the same Prometheus" \
  "$(checked | grep -E '\{name: (PROMETHEUS_URL|CONTROL_PROMETHEUS_BASEURL),' | sed 's/.*value: //' | sort -u)" \
  '"http://prometheus:9090"}'
check "the check's image is named with its digest" \
  "$(checked --set component=gateway --show-only templates/release-check.yaml |
    grep -cE '^ +image: python:[0-9]+\.[0-9]+\.[0-9]+-alpine[0-9.]+@sha256:[0-9a-f]{64}$')" 1
check "the check names its service" "$(check_env SERVICE)" '- {name: SERVICE, value: "gateway"}'
check "the check has a memory limit" \
  "$(checked --set component=gateway --set releaseCheck.memory=48Mi --show-only templates/release-check.yaml |
    grep -c 'limits: {memory: 48Mi}')" 1
check "the check carries the chart's script" \
  "$(checked --set component=gateway --show-only templates/release-check.yaml | grep -c 'release_check.py: .*def check(')" 1
refuses "a rollout length of zero" "services.gateway.rolloutSeconds must be above zero" \
  --set component=gateway --set releaseCheck.enabled=true --set services.gateway.rolloutSeconds=0
mkdir -p "$copy/ledger-lab/files/__pycache__" "$copy/packed"
echo bytecode >"$copy/ledger-lab/files/__pycache__/release_check.pyc"
helm package "$copy/ledger-lab" --destination "$copy/packed" >/dev/null
check "the chart carries no bytecode a test run of the script left beside it" \
  "$(tar -tzf "$copy"/packed/*.tgz | grep -c __pycache__ || true)" 0
: >"$copy/ledger-lab/files/release_check.py"
CHART="$copy/ledger-lab"
refuses "an empty release check script" "files/release_check.py is empty or missing" \
  --set component=gateway --set releaseCheck.enabled=true
CHART="$original"

postgres() { render --show-only templates/postgres.yaml "$@"; }
check "postgres checkpoints before it stops and has 120 s to stop" \
  "$(postgres | grep -A2 '^ *preStop:$' | grep -c 'command: \["psql", "-U", "admin", "-d", "ledgerlab", "-c", "CHECKPOINT"\]');$(
    postgres | grep -c '^      terminationGracePeriodSeconds: 120$')" "1;1"
check "postgres' time to stop is postgres.terminationGraceSeconds" \
  "$(postgres --set postgres.terminationGraceSeconds=77 | grep -c '^      terminationGracePeriodSeconds: 77$')" 1
check "the postgres exporter reads the database's start time, which the platform's release check names" \
  "$(render --show-only templates/exporters.yaml | grep -c '^            - --collector.postmaster$')" 1
postgres_settings() { postgres "$@" | sed -n '/^          args:$/,/^          env:$/p' | grep -v '^ *- -c$' | sed -n 's/^ *- "\(.*\)"$/\1/p'; }
check "postgres starts with the settings of the values: plans and temporary files of slow statements logged, WAL and buffers of the fix" \
  "$(postgres_settings | tr '\n' ' ')" \
  "auto_explain.log_analyze=on auto_explain.log_buffers=on auto_explain.log_min_duration=1s \
auto_explain.log_parameter_max_length=0 auto_explain.log_timing=off checkpoint_timeout=15min commit_delay=500 \
log_autovacuum_min_duration=1s log_lock_waits=on log_min_duration_statement=1s log_parameter_max_length=0 log_temp_files=0 \
max_connections=150 max_wal_size=4GB shared_buffers=1024MB shared_preload_libraries=pg_stat_statements,auto_explain \
wal_compression=lz4 "
check "every setting is passed as -c" \
  "$(postgres | sed -n '/^          args:$/,/^          env:$/p' | grep -c '^ *- -c$')" "$(postgres_settings | wc -l)"
check "a setting changed in the values reaches postgres" \
  "$(postgres_settings --set-string postgres.settings.commit_delay=7 --set-string 'postgres.settings.auto_explain\.log_min_duration=3s' |
    grep -cx 'commit_delay=7\|auto_explain.log_min_duration=3s')" 2
check "neither slow statements nor their plans are logged with their parameters, which can carry an email address" \
  "$(postgres_settings | grep -cx 'log_parameter_max_length=0\|auto_explain.log_parameter_max_length=0')" 2
clear_auto_conf() { postgres "$@" | sed -n '/^        - name: clear-auto-conf$/,/^      containers:$/p'; }
check "postgres' init container mounts the data volume where postgres does and reads the same PGDATA" \
  "$(clear_auto_conf | grep -c -e '^            - {name: data, mountPath: /var/lib/postgresql/data}$' \
    -e '^            - {name: PGDATA, value: /var/lib/postgresql/data/pgdata}$');$(
    postgres | grep -c -e '^            - {name: data, mountPath: /var/lib/postgresql/data}$' \
    -e '^            - {name: PGDATA, value: /var/lib/postgresql/data/pgdata}$')" "2;4"
check "postgres' init container has the memory limit initMemory" \
  "$(clear_auto_conf --set initMemory=48Mi | grep -c '^            limits: {memory: 48Mi}$')" 1
check "postgres' init container runs as the image's postgres user, the owner of the data" \
  "$(clear_auto_conf | grep -c -e '^            runAsUser: 70$' -e '^            runAsNonRoot: true$')" 2
clear_script=$(clear_auto_conf | sed -n '/^            - |$/,/^          env:$/p' | sed '1d;$d;s/^              //')
mkdir -p "$copy/pgdata"
printf '%s\n' '# Do not edit this file manually!' "commit_delay = '0'" >"$copy/pgdata/postgresql.auto.conf"
cleared_log=$(PGDATA="$copy/pgdata" sh -c "$clear_script")
check "the init container empties postgresql.auto.conf, which ALTER SYSTEM wrote, and logs what it held" \
  "$(wc -c <"$copy/pgdata/postgresql.auto.conf" | tr -d ' ');$(echo "$cleared_log" | grep -c "^commit_delay = '0'$")" "0;1"
check "an empty postgresql.auto.conf stays empty and is not logged" \
  "$(PGDATA="$copy/pgdata" sh -c "$clear_script");$(wc -c <"$copy/pgdata/postgresql.auto.conf" | tr -d ' ')" ";0"
rm "$copy/pgdata/postgresql.auto.conf"
check "a new volume with no data yet passes the init container and is left as it is" \
  "$(PGDATA="$copy/pgdata/none" sh -c "$clear_script" && echo passed);$(find "$copy/pgdata" -mindepth 1 | wc -l)" "passed;0"
check "the postgres exporter leaves out pg_stat_statements, whose query wrote a temporary file at every scrape" \
  "$(render --show-only templates/exporters.yaml | grep -c '^            - --no-collector.stat_statements$')" 1
memory_of() { render --show-only "templates/$1.yaml" | sed -n "/^        - name: $1\$/,/^        - name: /s/^ *limits: {memory: \(.*\)}\$/\1/p"; }
check "postgres has 1858 MiB, shared_buffers and its file cache, and Prometheus 462 MiB" \
  "$(memory_of postgres) $(memory_of prometheus)" "1858Mi 462Mi"

MEBIBYTE=1048576
# tool_run <tool> <values key of its image> <directory> <arguments>
tool_run() {
  tool="$1"
  image_of="$2"
  directory="$3"
  shift 3
  if command -v "$tool" >/dev/null 2>&1; then
    (cd "$directory" && "$tool" "$@")
  else
    docker run --rm --user "$(id -u):$(id -g)" --volume "$directory:/work:ro" --workdir /work --entrypoint "$tool" \
      "$(sed -n "/^$image_of:\$/,/^\$/s/^  image: //p" "$original/values.yaml")" "$@"
  fi
}
promtool_run() { tool_run promtool prometheus "$@"; }
amtool_run() { tool_run amtool alertmanager "$@"; }
rules_of() { render --show-only templates/prometheus-config.yaml "$@" | sed -n '/^  rules.yml: |$/,$p' | sed '1d;s/^    //'; }
rules_give() {
  expected="$1"
  shift
  rules_of "$@" >"$copy/rules/rules.yml"
  printf 'rule_files: [rules.yml]\nevaluation_interval: 1m\ntests:\n%s\n' "$expected" >"$copy/rules/test.yml"
  if promtool_run "$copy/rules" test rules test.yml >"$copy/rules/output" 2>&1; then echo passed; else echo failed; fi
}
mkdir -p "$copy/rules"
rules_of >"$copy/rules/rules.yml"
check "Prometheus loads the rules and finds no two alike" \
  "$(promtool_run "$copy/rules" check rules --lint-fatal rules.yml >/dev/null 2>&1 && echo loaded || echo refused)" loaded

# Memory limit in bytes of every container ("set"), or the one its rule compares with ("ruled").
memory_limits() {
  which="$1"
  shift
  render "$@" | python3 -c '
import re, sys
units = {"Mi": 2**20, "Gi": 2**30}
found = {}
for document in sys.stdin.read().split("\n---\n"):
    if sys.argv[1] == "ruled":
        rule = r"container_memory_working_set_bytes\{namespace=\"default\", container=\"([^\"]+)\"\}\) > \S+ \* (\d+)$"
        found.update((name, int(limit)) for name, limit in re.findall(rule, document, re.M))
    elif re.search(r"^kind: (Deployment|StatefulSet|DaemonSet)$", document, re.M):
        containers = re.split(r"^ {0,6}\S", document.split("\n      containers:\n", 1)[1], flags=re.M)[0]
        for part in re.split(r"^        - name: ", containers, flags=re.M)[1:]:
            number, unit = re.search(r"limits: \{memory: (\d+)(Mi|Gi)\}", part).groups()
            found[part.split("\n", 1)[0]] = int(number) * units[unit]
print(sorted(found.items()))' "$which"
}
check "the chart's workloads have twelve containers" "$(memory_limits set | grep -o "('" | wc -l)" 12
check "kube-state-metrics is one of them, with the memory limit of the values" \
  "$(memory_limits set --set exporters.kubeState.memory=77Mi | grep -c "('kube-state-metrics', $((77 * MEBIBYTE)))")" 1
check "every container's memory rule compares with that container's own limit" "$(memory_limits ruled)" \
  "$(memory_limits set)"
check "the rules follow limits changed in the values" \
  "$(memory_limits ruled --set services.ledger.memory=1Gi --set kafka.memory=999Mi)" \
  "$(memory_limits set --set services.ledger.memory=1Gi --set kafka.memory=999Mi)"
refuses "a memory limit the rule cannot turn into bytes" "a memory limit must be a whole number of Mi or Gi" \
  --set services.ledger.memory=0.5Gi

ledger_limit=$(sed -n '/^  ledger:$/,/^  gateway:$/s/^    memory: \([0-9]*\)Mi$/\1/p' "$CHART/values.yaml")
above=$((ledger_limit * MEBIBYTE * 91 / 100))
below=$((ledger_limit * MEBIBYTE * 89 / 100))
memory_test() {
  cat <<EOF
  - interval: 1m
    input_series:
      - series: 'container_memory_working_set_bytes{namespace="default", pod="ledger-0", container="ledger"}'
        values: '$1x10'
      - series: 'container_memory_working_set_bytes{namespace="default", pod="gateway-1", container="gateway"}'
        values: '$1x10'
      - series: 'container_memory_working_set_bytes{namespace="other", pod="ledger-0", container="ledger"}'
        values: '${above}x10'
    alert_rule_test:
      - eval_time: ${3:-5m}
        alertname: ContainerMemoryNearLimit
        exp_alerts: $2
EOF
}
ledger_alert="
          - exp_labels: {namespace: default, pod: ledger-0, container: ledger}
            exp_annotations:
              summary: Container ledger of pod ledger-0 uses more than SHARE of its memory limit of LIMIT"
ledger_alerts() { echo "$ledger_alert" | sed "s/SHARE/$1/;s/LIMIT/$2/"; }
check "a container above 0.9 of its limit in the values is an alert, the same bytes in a container with a higher limit are none" \
  "$(rules_give "$(memory_test "$above" "$(ledger_alerts 0.9 "${ledger_limit}Mi")")")" passed
check "a container below 0.9 of its limit is no alert" "$(rules_give "$(memory_test "$below" '[]')")" passed
check "the same bytes are no alert once the values give the container a higher limit" \
  "$(rules_give "$(memory_test "$above" '[]')" --set services.ledger.memory=2000Mi)" passed
check "a container above 0.9 of its limit for less than the 2 minutes of alerts.heldFor is no alert yet" \
  "$(rules_give "$(memory_test "$above" '[]' 1m)")" passed
check "the time a container stays above before it is an alert is alerts.heldFor" \
  "$(rules_give "$(memory_test "$above" '[]')" --set alerts.heldFor=10m)" passed
check "the share of the limit is alerts.memory.limitShare" \
  "$(rules_give "$(memory_test "$below" "$(ledger_alerts 0.8 "${ledger_limit}Mi")")" --set alerts.memory.limitShare=0.8)" passed

node_test() {
  cat <<EOF
  - interval: 1m
    input_series:
      - series: 'node_memory_MemAvailable_bytes{job="node-exporter"}'
        values: '$(($1 * MEBIBYTE))x10'
    alert_rule_test:
      - eval_time: 5m
        alertname: NodeMemoryLow
        exp_alerts: $2
EOF
}
node_alert='
          - exp_labels: {job: node-exporter}
            exp_annotations: {summary: The node has less than 300 MiB of memory available}'
check "a node with less than 300 MiB available is an alert" "$(rules_give "$(node_test 299 "$node_alert")")" passed
check "a node with 300 MiB available is no alert" "$(rules_give "$(node_test 300 '[]')")" passed

GIBIBYTE=1073741824
# disk_test <GiB used on /> <expected> [<eval time>] [<mountpoint>]
disk_test() {
  labels="device=\"/dev/sda1\", fstype=\"ext4\", mountpoint=\"${4:-/}\", job=\"node-exporter\""
  cat <<EOF
  - interval: 1m
    input_series:
      - series: 'node_filesystem_size_bytes{$labels}'
        values: '$((96 * GIBIBYTE))x10'
      - series: 'node_filesystem_avail_bytes{$labels}'
        values: '$(((96 - $1) * GIBIBYTE))x10'
    alert_rule_test:
      - eval_time: ${3:-5m}
        alertname: NodeDiskUsedHigh
        exp_alerts: $2
EOF
}
disk_alert='
          - exp_labels: {device: /dev/sda1, fstype: ext4, mountpoint: /, job: node-exporter}
            exp_annotations: {summary: "The node'"'"'s disk holds more than 50 GiB: a cleanup may have stopped"}'
check "a node whose disk holds more than 50 GiB for the 2 minutes of alerts.heldFor is an alert" \
  "$(rules_give "$(disk_test 51 "$disk_alert")")" passed
check "a node whose disk holds 50 GiB is no alert" "$(rules_give "$(disk_test 50 '[]')")" passed
check "a disk above 50 GiB for less than alerts.heldFor is no alert yet" "$(rules_give "$(disk_test 51 '[]' 1m)")" passed
check "a mount other than the node's root is no disk alert" "$(rules_give "$(disk_test 51 '[]' 5m /boot)")" passed
check "the GiB the disk may hold is alerts.disk.nodeUsedGiB" \
  "$(rules_give "$(disk_test 51 '[]')" --set alerts.disk.nodeUsedGiB=60)" passed
refuses "a disk limit not in whole GiB" "alerts.disk.nodeUsedGiB must be a whole number" --set-json alerts.disk.nodeUsedGiB=50.5
check "node-exporter names the node's root by mountpoint / as it reads the host's root at --path.rootfs" \
  "$(render --show-only templates/exporters.yaml | grep -c -e '^            - --path.rootfs=/host/root$' \
    -e '^            - {name: root, mountPath: /host/root, readOnly: true, mountPropagation: HostToContainer}$')" 2

# temp_test <values of each database's counter, an hour apart> <expected> [<eval time>] [<databases>]
temp_test() {
  echo "  - interval: 1h"
  echo "    input_series:"
  for database in ${4:-ledgerlab}; do
    echo "      - series: 'pg_stat_database_temp_bytes{datname=\"$database\", job=\"postgres-exporter\"}'"
    echo "        values: '$1'"
  done
  cat <<EOF
    alert_rule_test:
      - eval_time: ${3:-26h}
        alertname: PostgresTempFilesHigh
        exp_alerts: $2
EOF
}
temp_alert() {
  echo "
          - exp_annotations:
              summary: \"Postgres wrote more than ${1:-40} GiB of temporary files in 24h: a query sorts or hashes on disk\""
}
check "Postgres writing 42 GiB of temporary files in 24 hours is an alert" \
  "$(rules_give "$(temp_test "0+$((GIBIBYTE * 7 / 4))x30" "$(temp_alert)")")" passed
check "36 GiB of temporary files in 24 hours is no alert" \
  "$(rules_give "$(temp_test "0+$((GIBIBYTE * 3 / 2))x30" '[]')")" passed
check "the temporary files of all databases add up" \
  "$(rules_give "$(temp_test "0+${GIBIBYTE}x30" "$(temp_alert)" 26h 'ledgerlab postgres')")" passed
check "a restart of Postgres, which sets its counters to zero, does not hide what was written before it" \
  "$(rules_give "$(temp_test "0+$((GIBIBYTE * 7 / 4))x12 0+$((GIBIBYTE * 7 / 4))x17" "$(temp_alert)")")" passed
check "42 GiB written more than 24 hours ago are no alert" \
  "$(rules_give "$(temp_test "0+$((GIBIBYTE * 7 / 4))x24 $((GIBIBYTE * 42))x30" '[]' 50h)")" passed
check "the GiB of temporary files a day may hold is alerts.tempFiles.maxGiB" \
  "$(rules_give "$(temp_test "0+$((GIBIBYTE * 3 / 2))x30" "$(temp_alert 30)")" --set alerts.tempFiles.maxGiB=30)" passed
refuses "a limit of temporary files not in whole GiB" "alerts.tempFiles.maxGiB must be a whole number" \
  --set-json alerts.tempFiles.maxGiB=40.5

# failures_test <eval time> <expected> <job>[@<pod>]=<values> ..., the pod <job>-0 when none is named.
failures_test() {
  eval_time="$1"
  expected="$2"
  shift 2
  echo "  - interval: 1m"
  echo "    input_series:"
  for series in "$@"; do
    name="${series%%=*}"
    job="${name%%@*}"
    pod="${name#*@}"
    [ "$pod" != "$name" ] || pod="$job-0"
    echo "      - series: '${job}_partitions_failures_total{job=\"$job\", instance=\"$pod\"}'"
    echo "        values: '${series#*=}'"
  done
  cat <<EOF
    alert_rule_test:
      - eval_time: $eval_time
        alertname: PartitionMaintenanceFailing
        exp_alerts: $expected
EOF
}
failures_alert() {
  echo "
          - exp_labels: {job: $1}
            exp_annotations:
              summary: \"The partition maintenance of $1 failed ${2:-3} times or more in ${3:-30m}: its partitions or expired rows may pile up\""
}
check "a cleanup that fails at every minute's maintenance is an alert of its service" \
  "$(rules_give "$(failures_test 40m "$(failures_alert reporting)" 'reporting=0+1x60' 'ledger=0x60')")" passed
check "one or two failures, as a deploy gives, are no alert" \
  "$(rules_give "$(failures_test 40m '[]' 'gateway=0x20 1x5 2x40')")" passed
check "three failures in 30 minutes are an alert" \
  "$(rules_give "$(failures_test 40m "$(failures_alert gateway)" 'gateway=0x20 1x5 3x40')")" passed
check "three failures spread over more than 30 minutes are no alert" \
  "$(rules_give "$(failures_test 60m '[]' 'gateway=0x5 1x20 2x20 3x20')")" passed
check "the failures of two pods of one service add up" \
  "$(rules_give "$(failures_test 40m "$(failures_alert gateway)" 'gateway@gateway-0=0x20 2x40' \
    'gateway@gateway-1=0x20 1x40')")" passed
for service in ledger gateway reporting generator; do
  check "a stopped cleanup of $service is an alert" \
    "$(rules_give "$(failures_test 40m "$(failures_alert $service)" "$service=0+1x60")")" passed
done
check "the failures that make an alert are alerts.partitions.failures, in alerts.partitions.window" \
  "$(rules_give "$(failures_test 40m "$(failures_alert gateway 2 10m)" 'gateway=0x35 2x40')" \
    --set alerts.partitions.failures=2 --set alerts.partitions.window=10m)" passed
refuses "no failures to make an alert" "alerts.partitions.failures must be above zero" --set alerts.partitions.failures=0
check "the rule reads the failure counters the four services register" \
  "$(rules_of | sed -n 's/^.*__name__=~"(\([a-z|]*\))_partitions_failures_total".*$/\1/p' | tr '|' '\n' | sort | tr '\n' ' ')" \
  "$(git -C "$original" grep -hoE 'FAILURES_METRIC = "[a-z]+\.partitions\.failures"' -- ':(top,glob)**/Partitions.java' |
    sed 's/^.*"\([a-z]*\)\..*$/\1/' | sort | tr '\n' ' ')"

# promtool's clock starts at 00:00 UTC.
deploy_test() {
  cat <<EOF
  - interval: 15s
    input_series:
      - series: 'controller_runtime_active_workers{job="helm-controller", controller="helmrelease"}'
        values: '$1'
    alert_rule_test:
      - eval_time: $2
        alertname: DeployRunsLate
        exp_alerts: $3
EOF
}
late_alert='
          - exp_annotations: {summary: A deploy is still running at minute 55 of the hour}'
check "a release still being upgraded at :56 is an alert" "$(rules_give "$(deploy_test '1x240' 56m "$late_alert")")" passed
check "a release being upgraded at :54 is no alert" "$(rules_give "$(deploy_test '1x240' 54m '[]')")" passed
check "no release being upgraded at :56 is no alert" "$(rules_give "$(deploy_test '0x240' 56m '[]')")" passed
check "a look at an unchanged release at :56 is no alert" \
  "$(rules_give "$(deploy_test '0x222 1 0x17' 56m '[]')")" passed
check "the half minute between two releases of a chain at :56 leaves the alert" \
  "$(rules_give "$(deploy_test '1x220 0 0 1 1' 56m "$late_alert")")" passed
check "a worker busy at :56 itself, as for a look at an unchanged release, and idle for the 2 minutes before is no alert" \
  "$(rules_give "$(deploy_test '0x223 1 0x16' 56m '[]')")" passed
check "a worker idle at :56 itself that was busy for more than half of the 2 minutes before is an alert" \
  "$(rules_give "$(deploy_test '1x222 0 0 1x16' 56m "$late_alert")")" passed
check "the share of the time the worker has to be busy is alerts.deploy.busyShare" \
  "$(rules_give "$(deploy_test '1x222 0 0 1x16' 56m '[]')" --set alerts.deploy.busyShare=0.8)" passed
check "the time the worker is looked at is alerts.deploy.busyWindow" \
  "$(rules_give "$(deploy_test '1x222 0 0 1x16' 56m '[]')" --set alerts.deploy.busyWindow=30s)" passed
check "the minute a deploy is late from is alerts.deploy.deadlineMinute" \
  "$(rules_give "$(deploy_test '1x240' 54m "$(echo "$late_alert" | sed 's/55/50/')")" --set alerts.deploy.deadlineMinute=50)" \
  passed
check "Prometheus reads helm-controller's workers in Flux's namespace" \
  "$(render --show-only templates/prometheus-config.yaml --set flux.namespace=flux-elsewhere |
    grep -A6 'job_name: flux' | grep -c 'names: \[flux-elsewhere\]')" 1
flux_scrape=$(render --show-only templates/prometheus-config.yaml |
  sed -n '/^      - job_name: flux$/,/^      - job_name: \|^    rule_files:/p')
check "of Flux's pods Prometheus keeps helm-controller's metrics port, and names the job after the pod's label app" \
  "$(echo "$flux_scrape" | sed -n '/^        relabel_configs:$/,/^        metric_relabel_configs:$/p' | sed '1d;$d;s/^ *//' |
    tr '\n' ' ')" \
  "- source_labels: [__meta_kubernetes_pod_label_app] regex: helm-controller action: keep \
- source_labels: [__meta_kubernetes_pod_container_port_name] regex: http-prom action: keep \
- source_labels: [__meta_kubernetes_pod_label_app] target_label: job \
- source_labels: [__meta_kubernetes_pod_name] target_label: instance "
workers_metric=$(echo "$flux_scrape" | sed -n '/^        metric_relabel_configs:$/,$p' | sed -n 's/^ *regex: //p')
check "of helm-controller's metrics Prometheus keeps the busy workers alone" "$workers_metric" \
  controller_runtime_active_workers
check "the deploy's two rules read that metric of the job helm-controller" \
  "$(rules_of | grep -c "$workers_metric{job=\"helm-controller\", controller=\"helmrelease\"}")" 2
prometheus_config() { render --set certManager.enabled=true --show-only templates/prometheus-config.yaml; }
stored_regex=$(render --show-only templates/prometheus-config.yaml |
  sed -n '/^      - job_name: pods$/,/^      - job_name: exporters$/s/^ *regex: "\(.*|.*\)"$/\1/p')
check "the services, the exporters and cert-manager keep the one list of stored metrics" \
  "$(prometheus_config | grep -cxF "            regex: \"$stored_regex\"")" 3
check "Prometheus stores the scheduled tasks' times, the gateway's joined repeats and its pool's waits" \
  "$(python3 -c 'import re, sys; print(" ".join(n for n in sys.argv[2:] if re.fullmatch(sys.argv[1], n)))' "$stored_regex" \
    tasks_scheduled_execution_seconds_count tasks_scheduled_execution_seconds_sum tasks_scheduled_execution_seconds_max \
    gateway_accept_joined_total hikaricp_connections_pending hikaricp_connections_active \
    hikaricp_connections_acquire_seconds_count)" \
  "tasks_scheduled_execution_seconds_count tasks_scheduled_execution_seconds_sum tasks_scheduled_execution_seconds_max \
gateway_accept_joined_total hikaricp_connections_pending hikaricp_connections_active hikaricp_connections_acquire_seconds_count"
check "the generator collects with G1 in short pauses and few threads" \
  "$(render --show-only templates/services.yaml --set component=generator | grep -A1 'name: JAVA_TOOL_OPTIONS' |
    grep -c -- '-XX:+UseG1GC -XX:MaxGCPauseMillis=50 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 ')" 1
# The metric names read as PromQL by the rules, the release check and the end-to-end run, and by control's page.
read_metrics() {
  {
    prometheus_config | sed -n '/^  rules.yml: |$/,$p' | grep 'expr:'
    grep -hoE "\"[^\"]*[{[][^\"]*\"|'[^']*[{[][^']*'" "$original/files/release_check.py" "$original/../../e2e/scenario.py" |
      grep -E '=~?"|s\]'
    grep -hoE '"[^"]*"' "$original/../../../control/src/main/java/com/ledgerlab/control/metrics/BankMetrics.java"
  } | python3 -c '
import re, sys
text = re.sub(r"\b(by|on|without|ignoring|group_left|group_right)\s*\([^)]*\)", "", sys.stdin.read())
names = {alternative + suffix
         for alternatives, suffix in re.findall(r"__name__=~\\?\"\(([a-z|]+)\)(_[a-z_]+)\\?\"", text)
         for alternative in alternatives.split("|")}
text = re.sub(r"__name__=~\\?\"[^\"]*\"", "", text)
names.update(re.findall(r"(?<![\w.$-])([a-z][a-z0-9]*(?:_[a-zA-Z0-9]+)+)(?=\s*[{[]|\s+[-<>]|\s*\)|\s*$|\"|\x27)", text, re.M))
print("\n".join(sorted(names - {"histogram_quantile", "max_over_time", "sum_over_time"})))'
}
kube_state_allowed=$(render --show-only templates/kube-state-metrics.yaml | sed -n 's/^ *- --metric-allowlist=//p' |
  tr ',' '\n')
check "kube-state-metrics makes the stored metrics of pods and jobs and the HelmRelease condition, no other" \
  "$(echo "$kube_state_allowed" | grep -cxE 'kube_pod_\(labels\|created\|deletion_timestamp\)|kube_job_.+|flux_helmrelease_condition');$(
    echo "$kube_state_allowed" | grep -cvE '^(kube_|flux_helmrelease_condition$)' || true)" "3;0"
check "the names read include the release check's, the rules' and control's" \
  "$(read_metrics | grep -cxE 'kube_pod_deletion_timestamp|node_memory_MemAvailable_bytes|ledger_kafka_assigned_partitions')" 3
check "Prometheus stores every metric that is read" \
  "$(read_metrics | python3 -c '
import re, sys
kept = [re.compile(regex) for regex in re.findall(r"^ +regex: \"?(.+?)\"?$", sys.argv[1], re.M)]
print(" ".join(name for name in sys.stdin.read().split() if not any(regex.fullmatch(name) for regex in kept)))' \
    "$(prometheus_config | sed -n '/metric_relabel_configs:/,/action: keep/p')")" ""
missing_test() {
  cat <<EOF
  - interval: 15s
    input_series: $([ -n "$1" ] || echo '[]')
$([ -z "$1" ] || printf "      - series: 'controller_runtime_active_workers{job=\"helm-controller\", controller=\"helmrelease\"}'\n        values: '%s'" "$1")
    alert_rule_test:
      - eval_time: $2
        alertname: DeployMetricMissing
        exp_alerts: $3
EOF
}
missing_alert="
          - exp_labels: {job: helm-controller, controller: helmrelease}
            exp_annotations:
              summary: \"Prometheus does not get helm-controller's busy workers: a deploy that runs late would not be alerted\""
check "helm-controller's busy workers missing for the 2 minutes of alerts.heldFor is an alert" \
  "$(rules_give "$(missing_test '' 5m "$missing_alert")")" passed
check "helm-controller's busy workers missing for less than that is no alert yet" \
  "$(rules_give "$(missing_test '' 1m '[]')")" passed
check "helm-controller's busy workers there, busy or idle, are no alert" \
  "$(rules_give "$(missing_test '0x10 1x10' 5m '[]')")" passed
check "helm-controller's busy workers gone after they were there are an alert" \
  "$(rules_give "$(missing_test '0x4 stale' 10m "$missing_alert")")" passed

# <type>:<reason>:<values> each
stalled_test() {
  eval_time="$1"
  expected="$2"
  shift 2
  echo "  - interval: 15s"
  echo "    input_series:"
  for condition in "$@"; do
    echo "$condition" | awk -F: '{ printf "      - series: %sflux_helmrelease_condition{namespace=\"%s\", name=\"gateway\", type=\"%s\", reason=\"%s\"}%s\n        values: %s%s%s\n", q, ($4 == "" ? "default" : $4), $1, $2, q, q, $3, q }' q="'"
  done
  cat <<EOF
    alert_rule_test:
      - eval_time: $eval_time
        alertname: DeployStalled
        exp_alerts: $expected
EOF
}
stalled_alert() {
  echo "
          - exp_labels: {severity: critical, namespace: default, name: gateway, reason: $1}
            exp_annotations:
              summary: \"Release gateway is stalled ($1) and was not rolled back: the deploy waits for a hand\""
}
check "a release stalled without a rollback, as after a node restart in a rollout, is an alert of the highest importance" \
  "$(rules_give "$(stalled_test 5m "$(stalled_alert MissingRollbackTarget)" 'Stalled:MissingRollbackTarget:1x40' \
    'Ready:MissingRollbackTarget:0x40')")" passed
check "a release stalled after its rollback is no such alert: it runs its old version and Flux's events mailed it" \
  "$(rules_give "$(stalled_test 5m '[]' 'Stalled:RetriesExceeded:1x40' 'Remediated:RollbackSucceeded:1x40')")" passed
check "a release stalled after its rollback failed is an alert" \
  "$(rules_give "$(stalled_test 5m "$(stalled_alert RetriesExceeded)" 'Stalled:RetriesExceeded:1x40' \
    'Remediated:RollbackFailed:0x40')")" passed
check "a release that is not stalled is no alert, not ready as it may be" \
  "$(rules_give "$(stalled_test 5m '[]' 'Stalled:Progressing:0x40' 'Ready:DependencyNotReady:0x40')")" passed
check "a release stalled for less than the 2 minutes of alerts.heldFor is no alert yet" \
  "$(rules_give "$(stalled_test 1m '[]' 'Stalled:MissingRollbackTarget:1x40')")" passed
check "a stalled release of another namespace is not this bank's alert" \
  "$(rules_give "$(stalled_test 5m '[]' 'Stalled:MissingRollbackTarget:1x40:other' 'Ready:Succeeded:1x40')")" passed
state_missing_alert="
          - exp_annotations:
              summary: \"Prometheus does not get the conditions of the releases from kube-state-metrics: a stalled deploy would not be alerted\""
state_missing_test() {
  stalled_test "$1" "$2" "$3" | sed 's/alertname: DeployStalled/alertname: DeployStateMissing/'
}
check "the releases' conditions missing for the 2 minutes of alerts.heldFor are an alert" \
  "$(rules_give "$(state_missing_test 5m "$(echo "$state_missing_alert" | sed 's/exp_annotations/exp_labels: {namespace: default}\n            exp_annotations/')" 'Ready:Succeeded:1x40:other')")" passed
check "the releases' conditions missing for less than the 2 minutes of alerts.heldFor are no alert yet" \
  "$(rules_give "$(state_missing_test 1m '[]' 'Ready:Succeeded:1x40:other')")" passed
check "the releases' conditions there, whatever they say, are no such alert" \
  "$(rules_give "$(state_missing_test 5m '[]' 'Ready:Succeeded:1x40')")" passed
check "the rule and kube-state-metrics name the releases' conditions alike" \
  "$(render --show-only templates/kube-state-metrics.yaml | grep -A3 '^          metricNamePrefix: ""$' >/dev/null &&
    render --show-only templates/kube-state-metrics.yaml | sed -n 's/^            - name: //p')" \
  "$(rules_of | sed -n 's/^ *expr: absent(\([a-z_]*\){namespace="default"})$/\1/p')"

# window_test <eval time> <expected> <job> <Failed true> <Failed false> [<namespace>]
window_test() {
  cat <<EOF
  - interval: 1m
    input_series:
      - series: 'kube_job_failed{namespace="${6:-flux-system}", job_name="$3", condition="true"}'
        values: '$4x200'
      - series: 'kube_job_failed{namespace="${6:-flux-system}", job_name="$3", condition="false"}'
        values: '$5x200'
      - series: 'kube_job_status_start_time{namespace="${6:-flux-system}", job_name="$3"}'
        values: '600x200'
    alert_rule_test:
      - eval_time: $1
        alertname: DeployWindowJobFailed
        exp_alerts: $2
EOF
}
window_alert='
          - exp_labels: {namespace: flux-system, job_name: deploy-window-close-29384756, condition: "true"}
            exp_annotations:
              summary: "Job deploy-window-close-29384756 of the deploy window failed: the window may be left as it was, open or closed"'
check "a failed job of the deploy window is an alert" \
  "$(rules_give "$(window_test 30m "$window_alert" deploy-window-close-29384756 1 0)")" passed
check "a job of the window that did not fail is no alert" \
  "$(rules_give "$(window_test 30m '[]' deploy-window-close-29384756 0 1)")" passed
check "a failed job of the window is no alert an hour after it started: the next run of its kind is due" \
  "$(rules_give "$(window_test 71m '[]' deploy-window-close-29384756 1 0)")" passed
check "the time a failed job of the window stays an alert is alerts.deploy.windowJobAlertSeconds" \
  "$(rules_give "$(window_test 30m '[]' deploy-window-close-29384756 1 0)" --set alerts.deploy.windowJobAlertSeconds=600)" passed
check "another failed job of Flux's namespace is not the window's alert" \
  "$(rules_give "$(window_test 30m '[]' some-other-job 1 0)")" passed
check "a failed job of that name in another namespace is not the window's alert" \
  "$(rules_give "$(window_test 30m '[]' deploy-window-close-29384756 1 0 default)")" passed
check "the window's jobs are looked for in Flux's namespace of the values" \
  "$(rules_give "$(window_test 30m "$(echo "$window_alert" | sed 's/flux-system/flux-elsewhere/')" deploy-window-close-29384756 1 0 \
    flux-elsewhere)" --set flux.namespace=flux-elsewhere)" passed

kube_state() { render --show-only templates/kube-state-metrics.yaml "$@"; }
check "kube-state-metrics is the ready-made one, named by digest" \
  "$(kube_state | grep -cE '^ +image: registry.k8s.io/kube-state-metrics/kube-state-metrics:v[0-9.]+@sha256:[0-9a-f]{64}$')" 1
check "of its own kinds kube-state-metrics reads the Jobs and the pods alone" \
  "$(kube_state | grep -c '^ *- --resources=jobs,pods$')" 1
check "of the pods' labels kube-state-metrics keeps the service's name alone, which the release check selects by" \
  "$(kube_state | sed -n 's/^ *- --metric-labels-allowlist=//p');$(grep -c 'label_app_kubernetes_io_name=' \
    "$CHART/files/release_check.py")" 'pods=[app.kubernetes.io/name];1'
check "the release check asks no other right: it reads the pods from Prometheus" \
  "$(checked --set component=gateway --show-only templates/release-check.yaml | grep -c 'automountServiceAccountToken: false')" 1
check "kube-state-metrics reads the bank's namespace and Flux's, no other" \
  "$(kube_state --namespace bank --set flux.namespace=flux-elsewhere | sed -n 's/^ *- --namespaces=//p')" "bank,flux-elsewhere"
check "of the custom kinds kube-state-metrics reads the HelmRelease alone, each condition with its type and reason" \
  "$(kube_state | sed -n '/^kind: ConfigMap$/,/^---$/p' | grep -E 'groupVersionKind|path:|type:|reason:|valueFrom:' |
    sed 's/^ *//' | tr '\n' ' ')" \
  "- groupVersionKind: {group: helm.toolkit.fluxcd.io, version: v2, kind: HelmRelease} type: Gauge \
path: [status, conditions] type: [type] reason: [reason] valueFrom: [status] "
check "in the bank's namespace kube-state-metrics may list and watch the Jobs, the pods and the HelmReleases, and nothing else" \
  "$(kube_state | sed -n '/^kind: Role$/,/^---$/p' | sed -n '/^rules:$/,$p' | grep -v '^$\|^---$' | sed 's/^ *//' | tr '\n' ' ')" \
  "rules: - apiGroups: [\"batch\"] resources: [\"jobs\"] verbs: [\"list\", \"watch\"] \
- apiGroups: [\"\"] resources: [\"pods\"] verbs: [\"list\", \"watch\"] \
- apiGroups: [\"helm.toolkit.fluxcd.io\"] resources: [\"helmreleases\"] verbs: [\"list\", \"watch\"] "
check "over the whole cluster kube-state-metrics may list and watch the CustomResourceDefinitions, and nothing else" \
  "$(kube_state | sed -n '/^kind: ClusterRole$/,/^---$/p' | sed -n '/^rules:$/,$p' | grep -v '^$\|^---$' | sed 's/^ *//' |
    tr '\n' ' ')" \
  'rules: - apiGroups: ["apiextensions.k8s.io"] resources: ["customresourcedefinitions"] verbs: ["list", "watch"] '
check "the chart gives kube-state-metrics no other right" "$(kube_state | grep -c '^kind: \(Cluster\)\?Role$')" 2
check "Prometheus scrapes kube-state-metrics as it does the exporters: by the annotation and the port named metrics" \
  "$(kube_state | grep -c -e '^        prometheus.io/scrape: "true"$' -e '^            - {name: metrics, containerPort: 8080}$')" 2
check "kube-state-metrics belongs to the platform's release alone" \
  "$(for part in platform gateway; do kube_state --set component=$part | grep -c '^kind: Deployment$' || true; done | tr '\n' ' ')" \
  "1 0 "
check "the chart's right over the whole cluster is the nodes and their metrics; the pods of Flux are not the chart's to read" \
  "$(render --show-only templates/prometheus.yaml | sed -n '/^kind: ClusterRole$/,/^---$/p' | sed -n 's/^ *resources: //p' |
    tr '\n' ' ')" \
  '["nodes"] ["nodes/metrics"] '
check "from the kubelet Prometheus keeps each container's memory and CPU, and from cAdvisor only this namespace's wait for a core" \
  "$(render --show-only templates/prometheus-config.yaml --namespace bank | sed -n 's/^ *regex: //p' |
    grep '^container_' | tr '\n' ' ')" \
  'container_memory_working_set_bytes|container_cpu_usage_seconds_total container_pressure_cpu_waiting_seconds_total;bank '
check "Prometheus reads cAdvisor at its own interval, not the exporters' one" \
  "$(render --show-only templates/prometheus-config.yaml --set exporters.cadvisorScrapeInterval=45s |
    grep -A1 'job_name: cadvisor' | grep -c 'scrape_interval: 45s')" 1
check "Prometheus sends its alerts to Alertmanager" \
  "$(render --show-only templates/prometheus-config.yaml --set alertmanager.port=9999 | grep -A3 'alertmanagers:' |
    grep -c 'targets: \["alertmanager:9999"\]')" 1
check "the certificate's alert stays with cert-manager on" \
  "$(rules_of --set certManager.enabled=true | grep -c 'alert: CertificateExpiresSoon')" 1

alertmanager() { render --show-only templates/alertmanager.yaml "$@"; }
mailed() {
  alertmanager --set alertmanager.mail.to=deploy@example.invalid --set alertmanager.mail.from=no-reply@example.invalid \
    --set alertmanager.mail.smarthost=smtp.example.invalid:587 "$@"
}
check "Alertmanager has a memory limit" \
  "$(alertmanager --set alertmanager.memory=48Mi | grep -c 'limits: {memory: 48Mi}')" 1
check "without an address nothing is mailed" "$(alertmanager | grep -c 'email_configs\|smtp_' || true)" 0
check "with an address the alerts, the ones that wait for a hand, a deploy's good end and its failure are mailed there" \
  "$(mailed | grep -c 'to: "deploy@example.invalid"')" 4
refuses "an address to mail without a server" "alertmanager.mail.smarthost is needed" \
  --set alertmanager.mail.to=deploy@example.invalid --set alertmanager.mail.from=no-reply@example.invalid
check "the SMTP login is the invites' Mailjet keys unless the values name another" \
  "$(mailed --set keys.mailjetApiKey=key --set keys.mailjetApiSecret=secret | grep 'smtp_auth' | sed 's/^ *//' | tr '\n' ' ')" \
  'smtp_auth_username: "key" smtp_auth_password: "secret" '
check "a deploy's good end is the passed test of the chain's last release" \
  "$(mailed --set alertmanager.deploy.lastRelease=last | grep -B1 'receiver: deploy-done' | head -1 | sed 's/^ *//')" \
  "- matchers: ['name=\"last\"', 'reason=\"TestSucceeded\"']"
check "a failed upgrade, a failed test and a rollback of one release make one group of mails" \
  "$(mailed | grep -B1 -A2 'receiver: deploy-failed' | sed 's/^ *//' | tr '\n' ' ')" \
  "- matchers: ['reason=~\"InstallFailed|UpgradeFailed|TestFailed|RollbackSucceeded|RollbackFailed\"'] \
receiver: deploy-failed group_by: [name] group_wait: 2m "
check "Flux's other events are not mailed" \
  "$(mailed | grep -A1 "matchers: \['kind=\"HelmRelease\"'\]" | tail -1 | sed 's/^ *//')" 'receiver: unmailed'
check "a Flux event outlives the timeout of a release, so a failure is there for its rollback's mail" \
  "$(mailed | grep -c '^      resolve_timeout: 15m$')" 1
mkdir -p "$copy/alertmanager"
mailed | python3 -c '
import json, sys
config, texts = sys.stdin.read().split("\n---\n")[0].split("  alertmanager.yml: |\n", 1)[1].split("\n  mail.tmpl: ", 1)
texts = json.loads(texts.strip().split("\n")[0])
config = "\n".join(line[4:] for line in config.split("\n")).replace("/etc/alertmanager/", "")
open(sys.argv[1] + "/alertmanager.yml", "w").write(config + "\n")
open(sys.argv[1] + "/mail.tmpl", "w").write(texts)' "$copy/alertmanager"
check "Alertmanager loads its config and the mail texts" \
  "$(amtool_run "$copy/alertmanager" check-config alertmanager.yml >/dev/null 2>&1 && echo loaded || echo refused)" loaded
receiver_of() { amtool_run "$copy/alertmanager" config routes test --config.file=alertmanager.yml "$@" 2>&1 | tail -1; }
check "the passed test of the chain's last release is mailed as the deploy's good end" \
  "$(receiver_of kind=HelmRelease name=control reason=TestSucceeded)" deploy-done
check "the passed test of a release before the last is not mailed" \
  "$(receiver_of kind=HelmRelease name=gateway reason=TestSucceeded)" unmailed
check "the last release's upgrade, its test still ahead, is not mailed" \
  "$(receiver_of kind=HelmRelease name=control reason=UpgradeSucceeded)" unmailed
for reason in InstallFailed UpgradeFailed TestFailed RollbackSucceeded RollbackFailed; do
  check "$reason of a release is mailed as a failed deploy" "$(receiver_of kind=HelmRelease name=gateway "reason=$reason")" \
    deploy-failed
done
check "an alert of Prometheus is mailed as an alert" "$(receiver_of alertname=NodeMemoryLow)" alerts
check "the disk's alert is mailed as an alert" "$(receiver_of alertname=NodeDiskUsedHigh)" alerts
check "the alert of Postgres' temporary files is mailed as an alert" "$(receiver_of alertname=PostgresTempFilesHigh)" alerts
check "the partition maintenance's alert is mailed as an alert" \
  "$(receiver_of alertname=PartitionMaintenanceFailing job=gateway)" alerts
check "helm-controller's metric gone missing is mailed as an alert" "$(receiver_of alertname=DeployMetricMissing)" alerts
urgent_severity=$(rules_of | sed -n '/alert: DeployStalled$/,/alert: /s/^ *severity: //p')
check "a stalled release is mailed as one that waits for a hand" \
  "$(receiver_of alertname=DeployStalled "severity=$urgent_severity" name=gateway)" urgent
check "the releases' conditions gone missing are mailed as an alert" "$(receiver_of alertname=DeployStateMissing)" alerts
check "a failed job of the window is mailed as an alert" "$(receiver_of alertname=DeployWindowJobFailed)" alerts
headers_of() {
  sed -n "/^  - name: $1\$/,/^  - name: /p" "$copy/alertmanager/alertmanager.yml" | sed -n '/^ *headers:$/,/^ *html:/p' |
    grep -v '^ *#\|headers:\|Subject:\|html:' | sed 's/^ *//' | tr '\n' ' '
}
check "a mail that waits for a hand is marked as of the highest importance for the mail programs" \
  "$(headers_of urgent)" 'Importance: high X-Priority: "1" '
for receiver in alerts deploy-done deploy-failed; do
  check "a mail of $receiver is not marked as of the highest importance" "$(headers_of "$receiver")" ""
done

# mail <receiver> <Subject | text> <alert> ..., an alert being "<label>=<value>,...|<message>".
mail() {
  receiver="$1"
  part="$2"
  shift 2
  python3 -c '
import json, sys
alerts = []
for minute, alert in enumerate(sys.argv[1:]):
    labels, _, text = alert.partition("|")
    labels = dict(pair.split("=", 1) for pair in labels.split(","))
    alerts.append({"status": "firing", "labels": labels, "startsAt": "2026-11-26T10:%02d:00Z" % minute,
                   "annotations": {"message" if "kind" in labels else "summary": text}})
common = {key: value for key, value in alerts[0]["labels"].items() if all(a["labels"].get(key) == value for a in alerts)}
json.dump({"status": "firing", "alerts": alerts, "commonLabels": common}, sys.stdout)' "$@" >"$copy/alertmanager/data.json"
  written=$(sed -n "/^  - name: $receiver\$/,/^  - name: /p" "$copy/alertmanager/alertmanager.yml" |
    sed -n "s/^ *$part: '\(.*\)'\$/\1/p")
  amtool_run "$copy/alertmanager" template render --template.glob=mail.tmpl --template.data=data.json \
    --template.text="$written" 2>&1
}
# event <reason> <release> <chart commit>
event() { echo "kind=HelmRelease,namespace=bank,name=$2,reason=$1,revision=0.1.0+$3.7|Helm ${1} said so"; }
NEW=abcdef123456
OLD=0123456789ab
check "the mail of a deploy's good end names the commit and OK" \
  "$(mail deploy-done Subject "$(event TestSucceeded control "$NEW")")" "deploy $NEW: OK"
check "the mail of a failed release names the commit that failed and the release" \
  "$(mail deploy-failed Subject "$(event UpgradeFailed gateway "$NEW")")" "deploy $NEW: FAILED at gateway"
check "the mail of a failed release that was rolled back says so, with the commit that failed" \
  "$(mail deploy-failed Subject "$(event UpgradeFailed gateway "$NEW")" "$(event RollbackSucceeded gateway "$OLD")")" \
  "deploy $NEW: ROLLED BACK at gateway"
check "the mail of a failed test that was rolled back says so, whichever event came first" \
  "$(mail deploy-failed Subject "$(event RollbackSucceeded gateway "$OLD")" "$(event TestFailed gateway "$NEW")")" \
  "deploy $NEW: ROLLED BACK at gateway"
check "the mail of a failed release whose rollback failed says so" \
  "$(mail deploy-failed Subject "$(event UpgradeFailed gateway "$NEW")" "$(event RollbackFailed gateway "$OLD")")" \
  "deploy $NEW: ROLLBACK FAILED at gateway"
check "the mail of a rollback without its failure names the commit as the one gone back to" \
  "$(mail deploy-failed Subject "$(event RollbackSucceeded gateway "$OLD")")" \
  "deploy: ROLLED BACK at gateway (rollback to $OLD)"
check "the mail of a failed rollback without its failure names the commit as the one to go back to" \
  "$(mail deploy-failed Subject "$(event RollbackFailed gateway "$OLD")")" \
  "deploy: ROLLBACK FAILED at gateway (rollback to $OLD)"
check "the mail of one alert names the alert" \
  "$(mail alerts Subject 'alertname=NodeMemoryLow|The node is low')" "alert: NodeMemoryLow"
check "the mail of an alert that holds for several names the alert and their number" \
  "$(mail alerts Subject 'alertname=ContainerMemoryNearLimit,container=ledger|Container ledger is near' \
    'alertname=ContainerMemoryNearLimit,container=gateway|Container gateway is near')" \
  "alert: ContainerMemoryNearLimit (2)"
check "the text of an alert's mail is the time and the summary of each" \
  "$(mail alerts text 'alertname=ContainerMemoryNearLimit,container=ledger|Container ledger is near' \
    'alertname=ContainerMemoryNearLimit,container=gateway|Container gateway is near')" \
  "2026-11-26 10:00:00 UTC  Container ledger is near
2026-11-26 10:01:00 UTC  Container gateway is near"
check "the text of a good end's mail is the event, with no word of a rollback" \
  "$(mail deploy-done text "$(event TestSucceeded control "$NEW")")" \
  "2026-11-26 10:00:00 UTC  TestSucceeded  control
Helm TestSucceeded said so"
check "the text of a failed test's mail says where the release check's line is, and that the rollback's mail follows" \
  "$(mail deploy-failed text "$(event TestFailed gateway "$NEW")")" \
  "2026-11-26 10:00:00 UTC  TestFailed  gateway
Helm TestFailed said so
The event does not carry the line of the release check; it is the last line of
  kubectl --namespace bank logs job/release-check-gateway

No rollback is reported yet: a mail follows when it ends. Without one the release is stalled and is handled by hand:
  kubectl --namespace bank get helmrelease gateway"
check "the text of a rolled back release's mail is both events, with no word of a rollback to come" \
  "$(mail deploy-failed text "$(event UpgradeFailed gateway "$NEW")" "$(event RollbackSucceeded gateway "$OLD")")" \
  "2026-11-26 10:00:00 UTC  UpgradeFailed  gateway
Helm UpgradeFailed said so

2026-11-26 10:01:00 UTC  RollbackSucceeded  gateway
Helm RollbackSucceeded said so"
stalled='alertname=DeployStalled,severity=critical,namespace=bank,name=gateway,reason=MissingRollbackTarget|Release gateway is stalled'
check "the subject of a stalled release's mail says that it needs a hand now, and where" \
  "$(mail urgent Subject "$stalled")" "NEEDS A HAND NOW: DeployStalled at gateway"
check "the text of a stalled release's mail gives the command that goes forward and the way back" \
  "$(mail urgent text "$stalled")" \
  "2026-11-26 10:00:00 UTC  Release gateway is stalled
Flux leaves the release as it is, and the releases after it wait. What it says:
  kubectl --namespace bank get helmrelease gateway
Forward, the pointer's version once more:
  at=\$(date +%s); kubectl --namespace bank annotate --overwrite helmrelease gateway reconcile.fluxcd.io/requestedAt=\$at reconcile.fluxcd.io/forceAt=\$at
Back: move the deploy pointer to the commit before. Not helm rollback: helm-controller refuses it."
# The route's group_by or its nearest parent's; amtool's routes test gives no grouping.
grouped_by() {
  python3 -c '
import re, sys
lines = open(sys.argv[1]).read().split("\n")
def group_by_of(at, indent):
    if indent > 2:
        first = max(n for n in range(at + 1) if lines[n].startswith(" " * (indent - 2) + "- "))
        route = [lines[first].replace("- ", "  ", 1)] + lines[first + 1:]
    else:
        route = lines[lines.index("route:") + 1:]
    for line in route:
        if len(line) - len(line.lstrip()) < indent:
            break
        if re.fullmatch(" " * indent + r"group_by: \[.*\]", line):
            return line.strip()[len("group_by: ["):-1].split(", ")
    # A sub-route is a list item: its fields are 4 columns right of its parent route.
    return group_by_of(at, indent - 4)
named = next(at for at, line in enumerate(lines) if re.fullmatch(r" *(?:- )?receiver: " + sys.argv[2], line))
print("\n".join(group_by_of(named, len(lines[named]) - len(lines[named].lstrip(" -")))))' "$1" "$2"
}
printf '%s\n' 'route:' '  receiver: root' '  group_by: [alertname]' '  routes:' \
  '    - receiver: parent' '      group_by: [name, reason]' '      routes:' \
  '        - receiver: child' '        - receiver: named' '          group_by: [revision]' \
  '    - receiver: sibling' 'receivers:' '  - name: root' >"$copy/alertmanager/nested.yml"
check "a route that names no group_by groups as the route above it does, the root only when none between names one" \
  "$(for route in root parent child named sibling; do grouped_by "$copy/alertmanager/nested.yml" "$route" | tr '\n' ' '; done)" \
  "alertname name reason name reason revision alertname "
# Alertmanager mails as one the alerts alike in the labels the route groups by.
TAB=$(printf '\t')
subjects_of() {
  route="$1"
  shift
  grouped_by "$copy/alertmanager/alertmanager.yml" "$route" >"$copy/alertmanager/grouped-by"
  python3 -c '
import sys
grouped_by = open(sys.argv[1]).read().split()
mails = {}
for alert in sys.argv[2:]:
    labels = dict(pair.split("=", 1) for pair in alert.partition("|")[0].split(","))
    mails.setdefault(tuple(labels.get(label, "") for label in grouped_by), []).append(alert)
for alerts in mails.values():
    print("\t".join(alerts))' "$copy/alertmanager/grouped-by" "$@" >"$copy/alertmanager/mails"
  while IFS= read -r alerts; do
    # The line is split at its tabs on purpose.
    # shellcheck disable=SC2086,SC2005
    (IFS="$TAB"; set -- $alerts; unset IFS; echo "$(mail "$route" Subject "$@" </dev/null)")
  done <"$copy/alertmanager/mails"
}
stalled_too=$(echo "$stalled" | sed 's/name=gateway/name=ledger/;s/Release gateway/Release ledger/')
check "two releases stalled at once are two mails, each naming its release" \
  "$(subjects_of urgent "$stalled" "$stalled_too")" \
  "NEEDS A HAND NOW: DeployStalled at gateway
NEEDS A HAND NOW: DeployStalled at ledger"
check "two alerts of one name that wait for no hand are one mail" \
  "$(subjects_of alerts 'alertname=ContainerMemoryNearLimit,container=ledger|Container ledger is near' \
    'alertname=ContainerMemoryNearLimit,container=gateway|Container gateway is near')" \
  "alert: ContainerMemoryNearLimit (2)"
check "the alert whose mail carries the release's commands is one of the rules" \
  "$(rules_of | grep -c "alert: $(sed -n 's/^.*eq .Labels.alertname "\([A-Za-z]*\)".*$/\1/p' "$original/files/alertmanager-mail.tmpl")\$")" 1
mailed | grep -o 'reason=~\?"[A-Za-z|]*"' | sed 's/^.*"\(.*\)"$/\1/' | tr '|' '\n' | sort -u >"$copy/alertmanager/routed"
named=$(grep -o 'reason "[A-Za-z]*"' "$original/files/alertmanager-mail.tmpl" | sed 's/^reason "\(.*\)"$/\1/' | sort -u)
check "the mail texts tell four reasons of Flux's events apart" "$(echo "$named" | wc -l)" 4
check "every reason the mail texts tell apart is one Alertmanager mails" \
  "$(echo "$named" | grep -vxFf "$copy/alertmanager/routed" || true)" ""
check "Prometheus and Alertmanager are named by digest" \
  "$(render | grep -cE '^ +image: prom/(prometheus|alertmanager):v[0-9.]+@sha256:[0-9a-f]{64}$')" 2
K3D="$original/../../k3d"
check "the k3d mail values mail to the cluster's mailbox" \
  "$(alertmanager -f "$K3D/mail-values.yaml" | grep -c 'smtp_smarthost: "mail-sink:1025"')" \
  "$(grep -c '^    - {name: smtp, port: 1025}$' "$K3D/mail-sink.yaml")"
check "the cluster's mailbox is named by digest" \
  "$(grep -cE '^ +image: axllent/mailpit:v[0-9.]+@sha256:[0-9a-f]{64}$' "$K3D/mail-sink.yaml")" 1
renders "the k3d values that show every alert at once" -f "$K3D/mail-values.yaml" -f "$K3D/alerts-now-values.yaml"
check "Alertmanager carries the chart's mail texts" \
  "$(alertmanager | grep -c 'mail.tmpl: .*define \\"deploy.failed.subject\\"')" 1
: >"$copy/ledger-lab/files/alertmanager-mail.tmpl"
cp "$original/files/release_check.py" "$original/files/create-topics.sh" "$copy/ledger-lab/files/"
CHART="$copy/ledger-lab"
refuses "empty mail texts" "files/alertmanager-mail.tmpl is empty or missing"
CHART="$original"

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "all passed"
