#!/bin/sh
# The deploy window: the hours' minutes in which a new pointer may start a deploy, :20-:22 UTC, after the closing of
# the hour's period has ended (ADR 0024). Outside it the Kustomization that applies the pointer is suspended; a chain of
# releases that has started is not held by it and runs to its end.
# The window opens only when the last period that is over has finished closing, reconciled or failed (its state in
# control's /api/bank/periods); while it is still closing the hour is skipped, and the job's log says so. A job that
# cannot read the periods fails and leaves the window closed. The operator opens it without the check by hand
# (docs/guides/operations.md).
# It opens also only when every HelmRelease of the bank is at rest; while one is being installed, tested or rolled back
# the hour is skipped and the log names it. A release that failed and was rolled back is at rest, and so are the ones
# that wait for it: the failed part stays old and the next ready commit may go. A job that cannot read the releases fails.
# Prints the manifest of the two CronJobs that open and close the window and of their rights; install.sh applies it.
# NAMESPACE is the bank's; CHART_VALUES names the chart's values file, whose services.control.port is control's port.
# WINDOW_OPENS and WINDOW_CLOSES take the place of the two schedules (cron, UTC); moved schedules need
# WINDOW_START_DEADLINE_SECONDS and WINDOW_ACTIVE_DEADLINE_SECONDS that together stay below the window's length, below
# the time it stays closed and below the time between the two closing runs.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
NAMESPACE="${NAMESPACE:-ledger-lab}"
CHART_VALUES="${CHART_VALUES:-$HERE/../helm/ledger-lab/values.yaml}"
FLUX_NAMESPACE=flux-system
POINTER=deploy
# The CLI of the Flux that install.sh puts in the cluster: the app version of its FLUX_CHART_VERSION, 2.10.0 for the
# chart 2.20.0.
FLUX_CLI_IMAGE=ghcr.io/fluxcd/flux-cli:v2.10.0@sha256:1a5178b1770052d6e88ab1c7c8434c5ac9bca8a8ab984dcaf6b9df31814ce9f2
MEMORY=64Mi
ACCOUNT=deploy-window
OPENS="${WINDOW_OPENS:-20 * * * *}"
# The second run closes a window whose first closing failed or was skipped before a pointer written from :23 is applied
# mid-chain; it starts after the first has ended.
CLOSES="${WINDOW_CLOSES:-22,24 * * * *}"
# A run missed for longer, as after the node was down, is skipped. Shorter than the window and than the time it stays
# closed, so of the missed runs at most the latest starts and the Kustomization is left as the later schedule says.
START_DEADLINE_SECONDS="${WINDOW_START_DEADLINE_SECONDS:-30}"
# A job, its retries included, ends this long after it was created, also when its pod never started, as while the
# image is pulled. With the start deadline it stays below the window, the time it stays closed and the 120 s between
# the two closing runs, so a late job never acts after the job of the other kind and the second closing run is not
# skipped as overlapping the first; the spare 30 s of the 120 hold the 30 s a stopped pod is given to end.
ACTIVE_DEADLINE_SECONDS="${WINDOW_ACTIVE_DEADLINE_SECONDS:-60}"
SUSPENDED=true
RESUMED=false
# flux resume waits for the reconciliation, 5 minutes by default, and fails when the wait runs out; its retry then
# opened a window that had closed meanwhile. The patch removes the pause and returns.
RESUME="kubectl --namespace $FLUX_NAMESPACE patch kustomization $POINTER --type merge \\
                    --patch '{\"spec\":{\"suspend\":$RESUMED}}'"
PERIODS_READ_SECONDS=20
# The newest period that is over, alone.
PERIODS_LIMIT=1

port=$(sed -n '/^services:$/,/^[a-z]/p' "$CHART_VALUES" | sed -n '/^  control:$/,/^  [a-z]/s/^    port: \([0-9]*\)$/\1/p')
if [ -z "$port" ]; then
  echo "no services.control.port in $CHART_VALUES" >&2
  exit 1
fi
PERIODS_URL="http://control.$NAMESPACE:$port/api/bank/periods?limit=$PERIODS_LIMIT"
# The states of a period whose closing has ended, control's PeriodState that are final.
CLOSING_ENDED='"state":"(RECONCILED|FAILED)"'
# Per HelmRelease of the bank: name;generation;observedGeneration;Ready;Ready's reason;Reconciling. helm-controller
# keeps Reconciling True while it installs, upgrades, tests or rolls back, and also while a release waits for the one
# before it (Ready False, DependencyNotReady), whose observedGeneration then stays below its generation; a failure whose
# rollback has ended leaves Ready False without Reconciling.
RELEASE_FIELDS='{range .items[*]}{.metadata.name};{.metadata.generation};{.status.observedGeneration};{.status.conditions[?(@.type=="Ready")].status};{.status.conditions[?(@.type=="Ready")].reason};{.status.conditions[?(@.type=="Reconciling")].status}{"\n"}{end}'
WAITING="\$5 == \"DependencyNotReady\""
FAILED_AT_REST="\$2 == \$3 && \$4 == \"False\" && !($WAITING) && \$6 != \"True\""
# Busy: a release waiting for one before it while none has failed, as in the seconds between two releases of a chain;
# or one not waiting with a spec the controller has not taken yet; or one at work. A waiting release's generations
# differ, so they are not read for it.
UNSETTLED="\$1 != \"\" && ($WAITING ? failed == \"\" : \$2 != \$3)"
AT_WORK="\$1 != \"\" && !($WAITING) && \$6 == \"True\""
BUSY="($UNSETTLED) || ($AT_WORK)"
# helm-controller's hourly reconciliation of a release with nothing new keeps Reconciling True, the generations equal,
# well under a second: a release busy at the first read is read again after this pause, which with the read of the
# periods stays within the job's life. At work then counts only if it was busy at the first read too; unsettled always.
RELEASES_REREAD_SECONDS=15
READ_BUSY="read_busy() {
                    releases=\$(kubectl --namespace $NAMESPACE get helmreleases -o jsonpath='$RELEASE_FIELDS') || {
                      echo 'cannot read the releases of the bank: the window stays closed' >&2
                      exit 1
                    }
                    failed=\$(echo \"\$releases\" | awk -F';' '$FAILED_AT_REST { print \$1 }')
                    busy=\$(echo \"\$releases\" | awk -F';' -v failed=\"\$failed\" '$BUSY { print \$1 }')
                    unsettled=\$(echo \"\$releases\" | awk -F';' -v failed=\"\$failed\" '$UNSETTLED { print \$1; exit }')
                  }"
OPEN_IF_CLOSED="periods=\$(wget -q -T $PERIODS_READ_SECONDS -O - '$PERIODS_URL') || {
                    echo 'cannot read the periods from control: the window stays closed' >&2
                    exit 1
                  }
                  if ! echo \"\$periods\" | grep -qE '$CLOSING_ENDED'; then
                    echo 'skipped: the last period that is over is still closing: the window stays closed this hour'
                    exit 0
                  fi
                  $READ_BUSY
                  read_busy
                  if [ -n \"\$busy\" ]; then
                    first=\$busy
                    sleep $RELEASES_REREAD_SECONDS
                    read_busy
                    busy=\$(printf '%s\\n--\\n%s\\n' \"\$first\" \"\$busy\" |
                      awk '\$0 == \"--\" { later = 1; next } !later { was[\$0] = 1; next } was[\$0] { print; exit }')
                    busy=\${unsettled:-\$busy}
                  fi
                  if [ -n \"\$busy\" ]; then
                    echo \"skipped: a release is still being installed, \$busy: the window stays closed this hour\"
                    exit 0
                  fi
                  echo 'the last period that is over has finished closing and the releases are at rest: the window opens'
                  $RESUME"
SUSPEND="flux suspend kustomization $POINTER --namespace $FLUX_NAMESPACE"

cat <<EOF
apiVersion: v1
kind: ServiceAccount
metadata:
  name: $ACCOUNT
  namespace: $FLUX_NAMESPACE
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: $ACCOUNT
  namespace: $FLUX_NAMESPACE
rules:
  - apiGroups: [kustomize.toolkit.fluxcd.io]
    resources: [kustomizations]
    resourceNames: [$POINTER]
    verbs: [get, patch]
  # flux suspend lists before it patches, and a list cannot be narrowed to one name.
  - apiGroups: [kustomize.toolkit.fluxcd.io]
    resources: [kustomizations]
    verbs: [list]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: $ACCOUNT
  namespace: $FLUX_NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: $ACCOUNT
subjects:
  - kind: ServiceAccount
    name: $ACCOUNT
    namespace: $FLUX_NAMESPACE
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: $ACCOUNT
  namespace: $NAMESPACE
rules:
  - apiGroups: [helm.toolkit.fluxcd.io]
    resources: [helmreleases]
    verbs: [get, list]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: $ACCOUNT
  namespace: $NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: $ACCOUNT
subjects:
  - kind: ServiceAccount
    name: $ACCOUNT
    namespace: $FLUX_NAMESPACE
EOF

window_job() {
  cat <<EOF
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: $ACCOUNT-$1
  namespace: $FLUX_NAMESPACE
spec:
  schedule: "$2"
  timeZone: Etc/UTC
  concurrencyPolicy: Forbid
  startingDeadlineSeconds: $START_DEADLINE_SECONDS
  successfulJobsHistoryLimit: 1
  failedJobsHistoryLimit: 1
  jobTemplate:
    spec:
      backoffLimit: 2
      activeDeadlineSeconds: $ACTIVE_DEADLINE_SECONDS
      template:
        spec:
          serviceAccountName: $ACCOUNT
          restartPolicy: Never
          securityContext:
            runAsNonRoot: true
            runAsUser: 65534
            seccompProfile: {type: RuntimeDefault}
          containers:
            - name: flux
              image: $FLUX_CLI_IMAGE
              command: [sh, -euc]
              # The command exits 0 also when it left the Kustomization as it was, so the job reads the state it was to
              # leave.
              args:
                - |
                  $3
                  suspended=\$(kubectl --namespace $FLUX_NAMESPACE get kustomization $POINTER \\
                    -o jsonpath='{.spec.suspend}')
                  if [ "\${suspended:-$RESUMED}" != $4 ]; then
                    echo "$ACCOUNT-$1 left the Kustomization $POINTER with suspend '\$suspended', not $4" >&2
                    exit 1
                  fi
              securityContext:
                allowPrivilegeEscalation: false
                capabilities: {drop: [ALL]}
              resources:
                requests: {memory: $MEMORY}
                limits: {memory: $MEMORY}
EOF
}
window_job open "$OPENS" "$OPEN_IF_CLOSED" "$RESUMED"
window_job close "$CLOSES" "$SUSPEND" "$SUSPENDED"
