#!/bin/sh
# Checks the server's deploy scripts without a cluster, on a scratch server.env of placeholders and a kubectl that
# answers as the cluster. flux-values.sh: the Secret holds the cluster's passwords from db-passwords, a new one for a
# role missing there, the keys, operator, host and image repository, but not the load profile of
# infra/server/values.yaml, no image tag and no version; Alertmanager mails the deploys to DEPLOY_MAIL_TO from the
# domain through Mailjet; each of the six components renders with infra/server/values.yaml and the Secret, as Flux
# gives them; a missing setting, a missing db-passwords, a kubectl that fails and a placeholder password are refused,
# and a second run gives the same Secret. deploy.sh, with a helm that answers as the cluster too: it refuses a cluster
# whose bank Flux deploys, or one it cannot ask, before any helm, passes a cluster without Flux's resource types, and
# gives Alertmanager the same mail.
# Needs helm and python3.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
DEPLOY="$HERE/deploy.sh"
FLUX_VALUES="$HERE/flux-values.sh"
CHART="$HERE/../helm/ledger-lab"
COMPONENTS="platform reporting ledger gateway generator control"
SERVICES="ledger gateway generator control reporting"
SITE_DOMAIN=bank.example.invalid
MAIL_TO=deploy@example.invalid
OPERATOR_MAIL=operator@example.invalid
MAILJET_SMTP=in-v3.mailjet.com:587
REAL_HELM=$(command -v helm)
# Only the scratch server.env sets them.
unset SERVER DOMAIN TURNSTILE_SITE_KEY TURNSTILE_SECRET MAILJET_API_KEY MAILJET_API_SECRET OPERATOR_NAME \
  OPERATOR_ADDRESS OPERATOR_EMAIL DEPLOY_MAIL_TO NAMESPACE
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

# server.env with every setting but those named
write_config() {
  dir="$1"
  shift
  mkdir -p "$dir"
  : >"$dir/server.env"
  for line in "DOMAIN=$SITE_DOMAIN" TURNSTILE_SITE_KEY=site-key TURNSTILE_SECRET=turnstile-secret \
    MAILJET_API_KEY=mailjet-key MAILJET_API_SECRET=mailjet-secret "OPERATOR_NAME='Test Operator'" \
    "OPERATOR_ADDRESS='1 Test Street'" "OPERATOR_EMAIL=$OPERATOR_MAIL" "DEPLOY_MAIL_TO=$MAIL_TO"; do
    skip=false
    for left_out in "$@"; do
      case "$line" in "$left_out="*) skip=true ;; esac
    done
    [ "$skip" = true ] || echo "$line" >>"$dir/server.env"
  done
}

# A YAML file as JSON, read by helm as values.
mkdir -p "$work/json/templates"
printf 'apiVersion: v2\nname: json\nversion: 0.1.0\n' >"$work/json/Chart.yaml"
echo '{{ toJson .Values }}' >"$work/json/templates/json.yaml"
as_json() { "$REAL_HELM" template json "$work/json" --show-only templates/json.yaml -f "$1" | sed '/^---$/d; /^# Source: /d'; }
# value <yaml file> <dotted path>: the value, the sorted keys of a map, or <none>
value() {
  as_json "$1" | python3 -c '
import json, sys
node = json.load(sys.stdin)
for key in sys.argv[1].split("."):
    node = node.get(key) if isinstance(node, dict) else None
if node is None:
    print("<none>")
elif isinstance(node, dict):
    print(" ".join(sorted(node)))
elif isinstance(node, bool):
    print(str(node).lower())
else:
    print(node)
' "$2"
}

# A cluster of stubs. FLUX says what it answers about HelmReleases; CLUSTER_DB_PASSWORDS names the file of its db-passwords as
# kubectl prints it, or is absent or unreachable.
tools="$work/tools"
calls="$work/calls"
mkdir -p "$tools"
cat >"$tools/kubectl" <<'EOF'
#!/bin/sh
echo "kubectl $*" >>"$CALLS"
case "$*" in
  *"get secret db-passwords -o json"*)
    case "$CLUSTER_DB_PASSWORDS" in
      absent) echo 'Error from server (NotFound): secrets "db-passwords" not found' >&2; exit 1 ;;
      unreachable) echo 'Unable to connect to the server: dial tcp 127.0.0.1:16443: i/o timeout' >&2; exit 1 ;;
      *) cat "$CLUSTER_DB_PASSWORDS" ;;
    esac ;;
  *"get helmreleases.helm.toolkit.fluxcd.io"*)
    case "$FLUX" in
      released) echo helmrelease.helm.toolkit.fluxcd.io/control ;;
      none) ;;
      no-crd) echo 'error: the server doesn'"'"'t have a resource type "helmreleases"' >&2; exit 1 ;;
      *) echo 'Unable to connect to the server: dial tcp 127.0.0.1:16443: i/o timeout' >&2; exit 1 ;;
    esac ;;
esac
exit 0
EOF
cat >"$tools/helm" <<'EOF'
#!/bin/sh
echo "helm $*" >>"$CALLS"
case "$1" in
  status) exit 1 ;;
  template) echo "kind: Deployment" ;;
  upgrade)
    if [ "$3" = ledger-lab ]; then
      while [ $# -gt 0 ]; do
        if [ "$1" = -f ]; then cat "$2" >>"$UPGRADE_VALUES"; fi
        shift
      done
    fi ;;
esac
exit 0
EOF
cat >"$tools/curl" <<'EOF'
#!/bin/sh
echo "curl $*" >>"$CALLS"
case "$*" in *ghcr.io/token*) echo '{"token":"anonymous"}' ;; esac
exit 0
EOF
cat >"$tools/git" <<'EOF'
#!/bin/sh
echo "git $*" >>"$CALLS"
EOF
cat >"$tools/ssh" <<'EOF'
#!/bin/sh
echo "ssh $*" >>"$CALLS"
exit 1
EOF
chmod +x "$tools"/*
touch "$work/kubeconfig"

# db-passwords as kubectl prints it: db_passwords <file> <role>=<password> ...
db_passwords() {
  file="$1"
  shift
  data=""
  for pair in "$@"; do
    data="$data${data:+, }\"${pair%%=*}\": \"$(printf '%s' "${pair#*=}" | base64 | tr -d '\n')\""
  done
  echo "{\"apiVersion\": \"v1\", \"kind\": \"Secret\", \"metadata\": {\"name\": \"db-passwords\"}, \"data\": {$data}}" >"$file"
}
roles=$(sed -n '/^passwords:/,/^[^ ]/s/^  \([a-z][a-z0-9_]*\): .*/\1/p' "$CHART/values.yaml" | sort | tr '\n' ' ')
cluster_pairs=""
for role in $roles; do cluster_pairs="$cluster_pairs $role=cluster-$role-password"; done
# shellcheck disable=SC2046,SC2086
db_passwords "$work/db-passwords.json" $cluster_pairs
# Runs flux-values.sh against the stub kubectl and the real helm; the rest of the line is the environment of the run.
kube_tools="$work/kube-tools"
mkdir -p "$kube_tools"
ln -s "$tools/kubectl" "$kube_tools/kubectl"
flux_values() {
  env PATH="$kube_tools:$PATH" CALLS="$calls" SERVER_KUBECONFIG="$work/kubeconfig" CLUSTER_DB_PASSWORDS="$work/db-passwords.json" \
    "$@" "$FLUX_VALUES"
}

config="$work/config"
write_config "$config"
# The laptop's passwords file, which deploy.sh reads and flux-values.sh does not.
printf 'passwords:\n  ledger: laptop-ledger-password\n' >"$config/values-server.yaml"
export CONFIG_DIR="$config"
secret="$work/secret.yaml"
flux_values >"$secret" 2>"$work/flux-values.err"
values="$work/values.yaml"
as_json "$secret" | python3 -c 'import base64, json, sys; sys.stdout.write(base64.b64decode(json.load(sys.stdin)["data"]["values.yaml"]).decode())' >"$values"

check "the Secret is the one every release reads" \
  "$(value "$secret" kind) $(value "$secret" metadata.name) $(value "$secret" metadata.namespace)" \
  "Secret ledger-lab-values ledger-lab"
check "the Secret holds no load profile from infra/server/values.yaml" "$(value "$values" load)" "<none>"
check "the Secret holds no gateway warm-up from infra/server/values.yaml" \
  "$(value "$values" services.gateway.env.GATEWAY_WARMUP_ROUNDS)" "<none>"
check "the Secret holds no certificate issuer from infra/server/values.yaml" "$(value "$values" ingress.tls)" "<none>"
check "the Secret holds a password for every role of the chart" "$(value "$values" passwords) " "$roles"
cluster_passwords=""
secret_passwords=""
for role in $roles; do
  cluster_passwords="$cluster_passwords cluster-$role-password"
  secret_passwords="$secret_passwords $(value "$values" "passwords.$role")"
done
check "the Secret's passwords are the cluster's db-passwords, not the laptop's file" \
  "$secret_passwords" "$cluster_passwords"
check "with every role in db-passwords no password is added" "$(grep -c 'added a password' "$work/flux-values.err" || true)" 0
check "the Secret holds the keys" \
  "$(value "$values" keys.turnstileSecret) $(value "$values" keys.mailjetApiKey) $(value "$values" keys.mailjetApiSecret)" \
  "turnstile-secret mailjet-key mailjet-secret"
check "the Secret holds the invites and the operator" \
  "$(value "$values" invites.turnstileSiteKey) $(value "$values" invites.mailFrom) $(value "$values" invites.operator.email)" \
  "site-key no-reply@$SITE_DOMAIN $OPERATOR_MAIL"
check "the Secret holds the host" "$(value "$values" ingress.host)" "$SITE_DOMAIN"
check "the Secret holds the image repository" "$(value "$values" image.repository)" ghcr.io/obabaikin/ledger-lab
check "the Secret holds no version" "$(value "$values" version)" "<none>"
check "the Secret holds no common image tag" "$(value "$values" image.tag)" "<none>"
for service in $SERVICES; do
  check "the Secret holds no image tag of $service" "$(value "$values" "services.$service.tag")" "<none>"
done
check "Alertmanager mails the deploys to DEPLOY_MAIL_TO, not to the operator's public address" \
  "$(value "$values" alertmanager.mail.to)" "$MAIL_TO"
check "Alertmanager mails from the domain" "$(value "$values" alertmanager.mail.from)" "no-reply@$SITE_DOMAIN"
check "Alertmanager mails through Mailjet's SMTP" "$(value "$values" alertmanager.mail.smarthost)" "$MAILJET_SMTP"

for component in $COMPONENTS; do
  if "$REAL_HELM" template "$component" "$CHART" -f "$HERE/values.yaml" -f "$values" --set component="$component" \
    >/dev/null 2>"$work/render.err"; then
    check "$component renders with infra/server/values.yaml and the Secret's values" ok ok
  else
    check "$component renders with infra/server/values.yaml and the Secret's values" "$(cat "$work/render.err")" ok
  fi
done
whole=$("$REAL_HELM" template ledger-lab "$CHART" -f "$HERE/values.yaml" -f "$values")
check "Alertmanager's config rendered from the Secret mails through Mailjet" \
  "$(echo "$whole" | sed -n 's/^ *smtp_smarthost: //p')" "\"$MAILJET_SMTP\""
check "Alertmanager's config rendered from the Secret mails to DEPLOY_MAIL_TO alone" \
  "$(echo "$whole" | sed -n 's/^ *- to: //p' | sort -u)" "\"$MAIL_TO\""

flux_values >"$work/secret-again.yaml" 2>/dev/null
check "a second run gives the same Secret" "$(cmp -s "$secret" "$work/secret-again.yaml" && echo same)" same

refused() {
  status=0
  "$@" >"$work/refused.out" 2>"$work/refused.err" || status=$?
  echo "$status $(wc -c <"$work/refused.out" | tr -d ' ')"
}
write_config "$work/no-mail" DEPLOY_MAIL_TO
check "without DEPLOY_MAIL_TO flux-values.sh exits 1 and prints nothing" "$(refused flux_values CONFIG_DIR="$work/no-mail")" "1 0"
check "without DEPLOY_MAIL_TO flux-values.sh names the setting" \
  "$(grep -c 'DEPLOY_MAIL_TO is not set' "$work/refused.err")" 1
write_config "$work/no-domain" DOMAIN
check "without DOMAIN flux-values.sh exits 1" "$(refused flux_values CONFIG_DIR="$work/no-domain")" "1 0"
# shellcheck disable=SC2046,SC2086
db_passwords "$work/placeholder.json" $(echo $cluster_pairs | sed 's/ledger=[^ ]*/ledger=change-me-ledger/')
check "a placeholder password in db-passwords: flux-values.sh exits 1 and prints nothing" \
  "$(refused flux_values CLUSTER_DB_PASSWORDS="$work/placeholder.json")" "1 0"
check "a placeholder password in db-passwords: flux-values.sh says so" \
  "$(grep -c 'placeholder password .*db-passwords' "$work/refused.err")" 1
check "flux-values.sh takes no arguments" "$(refused "$FLUX_VALUES" extra | cut -d' ' -f1)" 2

# shellcheck disable=SC2046,SC2086
db_passwords "$work/missing-monitor.json" $(echo $cluster_pairs | sed 's/monitor=[^ ]*//')
missing_status=0
flux_values CLUSTER_DB_PASSWORDS="$work/missing-monitor.json" >"$work/missing.yaml" 2>"$work/missing.err" ||
  missing_status=$?
check "a role missing in db-passwords: flux-values.sh prints the Secret" "$missing_status" 0
as_json "$work/missing.yaml" | python3 -c 'import base64, json, sys; sys.stdout.write(base64.b64decode(json.load(sys.stdin)["data"]["values.yaml"]).decode())' >"$work/missing-values.yaml"
check "a role missing in db-passwords gets a new password" \
  "$(value "$work/missing-values.yaml" passwords.monitor | grep -cE '^[0-9a-f]{48}$')" 1
check "a role missing in db-passwords is named" "$(grep -c 'added a password for monitor' "$work/missing.err")" 1
check "a password db-passwords holds is kept while another is added" \
  "$(value "$work/missing-values.yaml" passwords.ledger)" cluster-ledger-password
check "no db-passwords: flux-values.sh exits 1 and prints nothing" "$(refused flux_values CLUSTER_DB_PASSWORDS=absent)" "1 0"
check "no db-passwords: flux-values.sh says deploy.sh installs the bank first" \
  "$(grep -c 'no Secret db-passwords in ledger-lab: the bank is installed by infra/server/deploy.sh first' "$work/refused.err")" 1
check "a kubectl that fails: flux-values.sh exits 1 and prints nothing" "$(refused flux_values CLUSTER_DB_PASSWORDS=unreachable)" "1 0"
check "a kubectl that fails: flux-values.sh passes kubectl's error on" \
  "$(grep -c 'cannot read the Secret db-passwords: Unable to connect' "$work/refused.err")" 1


deploy() {
  : >"$calls"
  : >"$work/upgrade-values"
  status=0
  env PATH="$tools:$PATH" CALLS="$calls" UPGRADE_VALUES="$work/upgrade-values" FLUX="$1" \
    SERVER_KUBECONFIG="$work/kubeconfig" CONFIG_DIR="${2:-$config}" \
    "$DEPLOY" v9.9.9 >"$work/deploy.out" 2>"$work/deploy.err" || status=$?
  echo "$status"
}
helm_calls() { grep -c '^helm ' "$calls" || true; }

check "a HelmRelease in the bank's namespace: deploy.sh exits 1" "$(deploy released)" 1
check "a HelmRelease in the bank's namespace: deploy.sh calls no helm" "$(helm_calls)" 0
check "a HelmRelease in the bank's namespace: deploy.sh says Flux deploys it" \
  "$(grep -c 'the cluster is deployed by Flux: .*docs/guides/operations.md, Deploys through Flux' "$work/deploy.err")" 1
check "a cluster without Flux's resource types: deploy.sh deploys" "$(deploy no-crd)" 0
check "a cluster without Flux's resource types: deploy.sh upgrades the release" \
  "$(grep -c '^helm upgrade --install ledger-lab ' "$calls")" 1
check "Flux's resource types without a HelmRelease: deploy.sh deploys" "$(deploy none)" 0
check "deploy.sh gives Alertmanager the deploy mail as the Secret does" \
  "$(grep -cE "^    (to: '$MAIL_TO'|from: 'no-reply@$SITE_DOMAIN'|smarthost: '$MAILJET_SMTP')$" "$work/upgrade-values")" 3
check "a kubectl that fails otherwise: deploy.sh exits 1" "$(deploy unreachable)" 1
check "a kubectl that fails otherwise: deploy.sh calls no helm" "$(helm_calls)" 0
check "a kubectl that fails otherwise: deploy.sh passes kubectl's error on" \
  "$(grep -c 'cannot tell whether Flux deploys the cluster: Unable to connect' "$work/deploy.err")" 1
check "without DEPLOY_MAIL_TO deploy.sh exits 1 before the cluster" "$(deploy none "$work/no-mail") $(helm_calls)" "1 0"

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "all passed"
