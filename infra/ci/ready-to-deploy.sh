#!/bin/sh
# ReadyToDeploy's verdict (e2e.yml) from its needed jobs: every one passed. On main only success passes, except the
# e2e job skipped for a commit a pull request's run tested (infra/ci/tested-on-pr.sh); elsewhere skipped passes too.
# Usage: NEEDS='<toJSON(needs)>' ON_MAIN=true|false TESTED='<PR #n run id or empty>' infra/ci/ready-to-deploy.sh
set -eu

E2E_JOB=e2e
USAGE="usage: NEEDS=<json> ON_MAIN=true|false [TESTED=<PR #n run id>] $0"

case "${ON_MAIN:-}" in true | false) ;; *) echo "$USAGE" >&2; exit 2 ;; esac
[ -n "${NEEDS:-}" ] || { echo "$USAGE" >&2; exit 2; }
TESTED="${TESTED:-}"

if [ "$ON_MAIN" = true ]; then passed=success; else passed="success skipped"; fi
not_passed=$(printf '%s\n' "$NEEDS" | jq -r --arg passed "$passed" --arg e2e "$E2E_JOB" --arg tested "$TESTED" '
  ($passed | split(" ")) as $ok | to_entries[]
  | select(.value.result as $r | ($ok | index($r) | not)
           and ((.key == $e2e and $r == "skipped" and $tested != "") | not))
  | "\(.key): \(.value.result)"')
if [ -n "$not_passed" ]; then
  echo "not passed:" >&2
  echo "$not_passed" >&2
  exit 1
fi
if [ -n "$TESTED" ]; then
  echo "every needed job passed; the scenario was tested on $TESTED"
else
  echo "every needed job passed ($passed)"
fi
