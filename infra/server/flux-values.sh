#!/bin/sh
# Prints the Secret every release of the server reads its values from (infra/flux/release.sh): what the server keeps
# out of git. The passwords are the ones the cluster runs with, from its db-passwords; a role of the chart missing there
# gets a new one, named on stderr. The keys, the invites' operator and the mail come from server.env, the host from
# DOMAIN. The load profile stays in git: the pointer names infra/server/values.yaml, read before this Secret.
# Writes nothing to the cluster: infra/server/flux-values.sh | kubectl -n ledger-lab apply -f -
# Needs helm, which merges the values as a release does, and the tunnel to the cluster.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=lib.sh
. "$HERE/lib.sh"

CHART="$ROOT/infra/helm/ledger-lab"
# As infra/flux/release.sh names the Secret and Flux the key it reads from it.
SECRET_VALUES=ledger-lab-values
VALUES_KEY=values.yaml
# As the chart's templates/secret.yaml names it.
DB_PASSWORDS=db-passwords

if [ $# -ne 0 ]; then
  echo "usage: $0 | kubectl -n $NAMESPACE apply -f -" >&2
  exit 2
fi
require_domain
require_settings
require_cluster

# mktemp -d makes it its owner's only; it holds the keys.
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# dash runs the EXIT trap on exit, not on a signal; exiting on one runs it.
trap 'exit 1' INT TERM HUP

if ! kubectl --namespace "$NAMESPACE" get secret "$DB_PASSWORDS" -o json >"$WORK/db-passwords.json" 2>"$WORK/kubectl.err"; then
  if grep -q NotFound "$WORK/kubectl.err"; then
    echo "no Secret $DB_PASSWORDS in $NAMESPACE: the bank is installed by infra/server/deploy.sh first" >&2
  else
    echo "cannot read the Secret $DB_PASSWORDS: $(cat "$WORK/kubectl.err")" >&2
  fi
  exit 1
fi

# A chart that prints its values: helm reads the files and the --set as it does for the bank's chart.
mkdir -p "$WORK/merge/templates"
printf 'apiVersion: v2\nname: merge\nversion: 0.1.0\n' >"$WORK/merge/Chart.yaml"
echo '{{ toYaml .Values }}' >"$WORK/merge/templates/values.yaml"
cat >"$WORK/merge/templates/passwords.yaml" <<'EOF'
passwords:
{{- range $role, $password := .Values.data }}
  {{ $role }}: {{ b64dec $password | toJson }}
{{- end }}
EOF
helm template merge "$WORK/merge" --show-only templates/passwords.yaml -f "$WORK/db-passwords.json" |
  sed '/^---$/d; /^# Source: /d' >"$WORK/passwords.yaml"
ensure_passwords "$CHART/values.yaml" "$WORK/passwords.yaml"
write_keys "$WORK/keys.yaml"

helm template merge "$WORK/merge" --show-only templates/values.yaml -f "$WORK/passwords.yaml" -f "$WORK/keys.yaml" \
  --set image.repository="$IMAGE_REPOSITORY" --set ingress.host="$DOMAIN" >"$WORK/merged.yaml"
sed '/^---$/d; /^# Source: /d' "$WORK/merged.yaml" >"$WORK/values.yaml"

manifest=$(helm template ledger-lab "$CHART" -f "$HERE/values.yaml" -f "$WORK/values.yaml")
if printf '%s\n' "$manifest" | grep -q "$PLACEHOLDER_PASSWORD"; then
  echo "a placeholder password would reach the server: $DB_PASSWORDS in $NAMESPACE holds one" >&2
  exit 1
fi

cat <<EOF
apiVersion: v1
kind: Secret
metadata:
  name: $SECRET_VALUES
  namespace: $NAMESPACE
type: Opaque
data:
  $VALUES_KEY: $(base64 <"$WORK/values.yaml" | tr -d '\n')
EOF
