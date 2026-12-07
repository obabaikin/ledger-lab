#!/bin/sh
# Waits until a job of the commit's last CI run (.github/workflows/ci.yml) has ended; exits 0 only if it passed.
# Usage: GITHUB_REPOSITORY=<owner/repo> infra/ci/ci-job.sh <job> <commit> <event> <branch>
# The event and branch tell a push to main from a tag or a pull request on the same commit.
set -eu

CI_WORKFLOW=.github/workflows/ci.yml
POLL_SECONDS="${POLL_SECONDS:-30}"
RUNS_READ=100
JOBS_READ=100
USAGE="usage: GITHUB_REPOSITORY=<owner/repo> $0 <job> <commit> <event> <branch>"

if [ -z "${GITHUB_REPOSITORY:-}" ] || [ $# -ne 4 ]; then
  echo "$USAGE" >&2
  exit 2
fi
job="$1"
commit="$2"
event="$3"
branch="$4"

while :; do
  runs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/runs" -f head_sha="$commit" -f event="$event" \
    -f branch="$branch" -F per_page="$RUNS_READ")
  run=$(printf '%s\n' "$runs" |
    jq -r --arg path "$CI_WORKFLOW" '[.workflow_runs[] | select(.path == $path)] | max_by(.created_at) | .id // empty')
  state=""
  if [ -n "$run" ]; then
    jobs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/runs/$run/jobs" -F per_page="$JOBS_READ")
    state=$(printf '%s\n' "$jobs" | jq -r --arg name "$job" \
      '[.jobs[] | select(.name == $name)] | last | if . then "\(.status) \(.conclusion)" else "" end')
  fi
  case "$state" in
    "completed success") echo "CI's $job job passed (run $run)"; exit 0 ;;
    completed*) echo "CI's $job job ended as: ${state#completed } (run $run)" >&2; exit 1 ;;
    *) echo "CI's $job job: ${state:-not started}"; sleep "$POLL_SECONDS" ;;
  esac
done
