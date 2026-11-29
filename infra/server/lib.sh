# shellcheck shell=sh disable=SC2034
# Sourced by the operator scripts: local settings, the server's cluster through the SSH tunnel, psql in its Postgres pod.
CONFIG_DIR="${CONFIG_DIR:-$HOME/.config/ledger-lab}"
SERVER_ENV="$CONFIG_DIR/server.env"
if [ -f "$SERVER_ENV" ]; then
  # shellcheck source=/dev/null
  . "$SERVER_ENV"
fi
KUBECONFIG="${SERVER_KUBECONFIG:-$HOME/.kube/ledger-lab-server.yaml}"
export KUBECONFIG
NAMESPACE="${NAMESPACE:-ledger-lab}"
TUNNEL_PORT="${TUNNEL_PORT:-16443}"
TUNNEL_SOCKET="${TUNNEL_SOCKET:-$CONFIG_DIR/tunnel.sock}"
IMAGE_REPOSITORY=ghcr.io/obabaikin/ledger-lab
PASSWORDS="$CONFIG_DIR/values-server.yaml"
PLACEHOLDER_PASSWORD=change-me
# Mailed invites and the imprint (ADR 0017), the mails of deploys (ADR 0024); the values stay in server.env, outside
# the repository.
REQUIRED_SETTINGS="TURNSTILE_SITE_KEY TURNSTILE_SECRET MAILJET_API_KEY MAILJET_API_SECRET OPERATOR_NAME OPERATOR_ADDRESS OPERATOR_EMAIL DEPLOY_MAIL_TO"
MAILJET_SMTP=in-v3.mailjet.com:587

require_cluster() {
  if [ ! -f "$KUBECONFIG" ]; then
    echo "no kubeconfig at $KUBECONFIG: run infra/server/bootstrap.sh" >&2
    exit 1
  fi
  if ! kubectl get --raw /readyz --request-timeout=5s </dev/null >/dev/null 2>&1; then
    echo "the cluster does not answer; open the tunnel: infra/server/tunnel-open.sh" >&2
    exit 1
  fi
}

require_server() {
  if [ -z "${SERVER:-}" ]; then
    echo "SERVER is not set: add SERVER=<server ip> to $SERVER_ENV" >&2
    exit 1
  fi
}

require_domain() {
  if [ -z "${DOMAIN:-}" ]; then
    echo "DOMAIN is not set: add DOMAIN=<domain> to $SERVER_ENV" >&2
    exit 1
  fi
}

# The notice control holds a maintenance window to, in hours, as the deployed chart set it.
maintenance_notice_hours() {
  notice=$(kubectl --namespace "$NAMESPACE" get deployment control \
    -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="CONTROL_MAINTENANCE_NOTICE")].value}') || return 1
  if ! echo "$notice" | grep -Eqx '[0-9]+h'; then
    echo "control's CONTROL_MAINTENANCE_NOTICE is '$notice', not whole hours: is the chart deployed?" >&2
    return 1
  fi
  echo "${notice%h}"
}

require_settings() {
  for setting in $REQUIRED_SETTINGS; do
    eval "value=\${$setting:-}"
    if [ -z "$value" ]; then
      echo "$setting is not set: add it to $SERVER_ENV (docs/guides/operations.md, mailed invites)" >&2
      exit 1
    fi
  done
}

yaml_string() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/''/g")"; }

# The values from server.env: the invites' keys and operator, and where Alertmanager mails the deploys.
write_keys() {
  cat >"$1" <<EOF
invites:
  turnstileSiteKey: $(yaml_string "$TURNSTILE_SITE_KEY")
  mailFrom: $(yaml_string "no-reply@$DOMAIN")
  operator:
    name: $(yaml_string "$OPERATOR_NAME")
    address: $(yaml_string "$OPERATOR_ADDRESS")
    email: $(yaml_string "$OPERATOR_EMAIL")
keys:
  turnstileSecret: $(yaml_string "$TURNSTILE_SECRET")
  mailjetApiKey: $(yaml_string "$MAILJET_API_KEY")
  mailjetApiSecret: $(yaml_string "$MAILJET_API_SECRET")
alertmanager:
  mail:
    to: $(yaml_string "$DEPLOY_MAIL_TO")
    from: $(yaml_string "no-reply@$DOMAIN")
    smarthost: $(yaml_string "$MAILJET_SMTP")
EOF
}

psql_admin() {
  kubectl --namespace "$NAMESPACE" exec -i postgres-0 -- psql -v ON_ERROR_STOP=1 -q -U admin -d ledgerlab "$@"
}

# Gives every role under passwords: in the chart's values a random password in the local file, keeping those it has:
# a role added to the chart later gets one too, instead of the chart's placeholder.
ensure_passwords() {
  chart_values="$1"
  passwords_file="$2"
  roles=$(sed -n '/^passwords:/,/^[^ ]/s/^  \([a-z][a-z0-9_]*\): .*/\1/p' "$chart_values")
  mkdir -p "$(dirname "$passwords_file")"
  (
    umask 077
    if [ ! -f "$passwords_file" ]; then
      echo "passwords:" >"$passwords_file"
      echo "generated $passwords_file: keep a copy, the database roles are created with these passwords" >&2
    fi
    # A file edited by hand may end without a newline, and the next role would join its last line.
    [ -z "$(tail -c1 "$passwords_file")" ] || echo >>"$passwords_file"
    for role in $roles; do
      if ! grep -q "^  $role: " "$passwords_file"; then
        password=$(openssl rand -hex 24) || exit 1
        echo "  $role: $password" >>"$passwords_file"
        echo "added a password for $role to $passwords_file" >&2
      fi
    done
  )
}
