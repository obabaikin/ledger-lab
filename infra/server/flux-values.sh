#!/bin/sh
# Prints the Secret every release of the server reads its values from (infra/flux/release.sh): the same values
# deploy.sh gives the chart, from the same files, but the image tags and the version, which the pointer sets.
# Writes nothing to the cluster: infra/server/flux-values.sh | kubectl -n ledger-lab apply -f -
# Needs helm, which merges the values as a release does.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=lib.sh
. "$HERE/lib.sh"

CHART="$ROOT/infra/helm/ledger-lab"
# As infra/flux/release.sh names the Secret and Flux the key it reads from it.
SECRET_VALUES=ledger-lab-values
VALUES_KEY=values.yaml

if [ $# -ne 0 ]; then
  echo "usage: $0 | kubectl -n $NAMESPACE apply -f -" >&2
  exit 2
fi
require_domain
require_settings

# mktemp -d makes it its owner's only; it holds the keys.
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# dash runs the EXIT trap on exit, not on a signal; exiting on one runs it.
trap 'exit 1' INT TERM HUP

ensure_passwords "$CHART/values.yaml" "$PASSWORDS"
write_keys "$WORK/keys.yaml"

# A chart that prints its values: helm merges the files and the --set as it does for the bank's chart.
mkdir -p "$WORK/merge/templates"
printf 'apiVersion: v2\nname: merge\nversion: 0.1.0\n' >"$WORK/merge/Chart.yaml"
echo '{{ toYaml .Values }}' >"$WORK/merge/templates/values.yaml"
helm template merge "$WORK/merge" --show-only templates/values.yaml \
  -f "$HERE/values.yaml" -f "$PASSWORDS" -f "$WORK/keys.yaml" \
  --set image.repository="$IMAGE_REPOSITORY" --set ingress.host="$DOMAIN" >"$WORK/merged.yaml"
sed '/^---$/d; /^# Source: /d' "$WORK/merged.yaml" >"$WORK/values.yaml"

manifest=$(helm template ledger-lab "$CHART" -f "$WORK/values.yaml")
if echo "$manifest" | grep -q "$PLACEHOLDER_PASSWORD"; then
  echo "a placeholder password would reach the server: every role in $CHART/values.yaml needs one in $PASSWORDS" >&2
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
