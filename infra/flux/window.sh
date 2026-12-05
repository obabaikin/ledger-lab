#!/bin/sh
# Prints the CronJobs that open the deploy window at :20 UTC and close it at :22 (ADR 0024); install.sh applies it.
# It opens only once the last finished period has closed and every bank HelmRelease rests; else the hour is skipped.
# NAMESPACE is the bank's; CHART_VALUES names the chart's values file (services.control.port).
# WINDOW_OPENS and WINDOW_CLOSES override the schedules; then both deadlines below must stay below the window.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
NAMESPACE="${NAMESPACE:-ledger-lab}"
CHART_VALUES="${CHART_VALUES:-$HERE/../helm/ledger-lab/values.yaml}"
FLUX_NAMESPACE=flux-system
POINTER=deploy
# The app version of install.sh's FLUX_CHART_VERSION.
FLUX_CLI_IMAGE=ghcr.io/fluxcd/flux-cli:v2.10.0@sha256:1a5178b1770052d6e88ab1c7c8434c5ac9bca8a8ab984dcaf6b9df31814ce9f2
MEMORY=64Mi
ACCOUNT=deploy-window
OPENS="${WINDOW_OPENS:-20 * * * *}"
# Closes a window whose first closing failed before a pointer written from :23 is applied mid-chain.
CLOSES="${WINDOW_CLOSES:-22,24 * * * *}"
# Shorter than the window, so of runs missed (node down) at most the latest starts.
START_DEADLINE_SECONDS="${WINDOW_START_DEADLINE_SECONDS:-30}"
# With the start deadline below the window and the 120 s between closing runs, a late job never acts after the
# other kind; 30 s of it are the stopped pod's grace.
ACTIVE_DEADLINE_SECONDS="${WINDOW_ACTIVE_DEADLINE_SECONDS:-60}"
SUSPENDED=true
RESUMED=false
# flux resume waits for the reconciliation and its retry reopened a closed window; the patch returns at once.
RESUME="kubectl --namespace $FLUX_NAMESPACE patch kustomization $POINTER --type merge \\
                    --patch '{\"spec\":{\"suspend\":$RESUMED}}'"
PERIODS_READ_SECONDS=20
PERIODS_LIMIT=1

port=$(sed -n '/^services:$/,/^[a-z]/p' "$CHART_VALUES" | sed -n '/^  control:$/,/^  [a-z]/s/^    port: \([0-9]*\)$/\1/p')
if [ -z "$port" ]; then
  echo "no services.control.port in $CHART_VALUES" >&2
  exit 1
fi
PERIODS_URL="http://control.$NAMESPACE:$port/api/bank/periods?limit=$PERIODS_LIMIT"
CLOSING_ENDED='"state":"(RECONCILED|FAILED)"'
# helm-controller keeps Reconciling True while it works and while a release waits for the one before it.
RELEASE_FIELDS='{range .items[*]}{.metadata.name};{.metadata.generation};{.status.observedGeneration};{.status.conditions[?(@.type=="Ready")].status};{.status.conditions[?(@.type=="Ready")].reason};{.status.conditions[?(@.type=="Reconciling")].status}{"\n"}{end}'
WAITING="\$5 == \"DependencyNotReady\""
FAILED_AT_REST="\$2 == \$3 && \$4 == \"False\" && !($WAITING) && \$6 != \"True\""
UNSETTLED="\$1 != \"\" && ($WAITING ? failed == \"\" : \$2 != \$3)"
AT_WORK="\$1 != \"\" && !($WAITING) && \$6 == \"True\""
BUSY="($UNSETTLED) || ($AT_WORK)"
# The hourly look at an unchanged release keeps Reconciling True under a second, so a busy release is read twice.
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
              # It exits 0 also when it left the Kustomization as it was.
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
