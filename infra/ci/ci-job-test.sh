#!/bin/sh
# Checks ci-job.sh with a stub gh whose CI run and job states come from files, one more answer per poll, and a stub
# sleep that only counts.
set -eu

SCRIPT="$(cd "$(dirname "$0")" && pwd)/ci-job.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export GITHUB_REPOSITORY=owner/bank
export STATES="$work/states" CALLS="$work/calls" POLLS="$work/polls"
mkdir -p "$work/bin"

# STATES: per poll, "<status> <conclusion>" of the job, "none" for no job yet, "no-run" for no CI run yet; the last
# line holds on. CI_PATH names the run's workflow file.
cat >"$work/bin/gh" <<'STUB'
#!/bin/sh
echo "gh $*" >>"$CALLS"
[ -z "${GH_FAILS:-}" ] || { echo "HTTP 502" >&2; exit 1; }
poll=$(($(cat "$POLLS" 2>/dev/null || echo 0)))
state=$(sed -n "$((poll + 1))p" "$STATES")
[ -n "$state" ] || state=$(tail -n 1 "$STATES")
case "$*" in
  */jobs*)
    echo "$((poll + 1))" >"$POLLS"
    if [ "$state" = none ]; then echo '{"jobs": []}'; exit 0; fi
    status="${state% *}"
    conclusion="${state#* }"
    [ "$conclusion" = null ] || conclusion="\"$conclusion\""
    echo "{\"jobs\": [{\"name\": \"other\", \"status\": \"completed\", \"conclusion\": \"failure\"},
      {\"name\": \"tests\", \"status\": \"$status\", \"conclusion\": $conclusion}]}" ;;
  *actions/runs\ *)
    if [ "$state" = no-run ]; then
      echo "$((poll + 1))" >"$POLLS"
      echo '{"workflow_runs": []}'
      exit 0
    fi
    echo "{\"workflow_runs\": [
      {\"id\": 40, \"path\": \"${CI_PATH:-.github/workflows/ci.yml}\", \"created_at\": \"2026-12-07T10:00:00Z\"},
      {\"id\": 41, \"path\": \"${CI_PATH:-.github/workflows/ci.yml}\", \"created_at\": \"2026-12-07T10:05:00Z\"},
      {\"id\": 42, \"path\": \".github/workflows/e2e.yml\", \"created_at\": \"2026-12-07T10:09:00Z\"}]}" ;;
  *) exit 2 ;;
esac
STUB
cat >"$work/bin/sleep" <<'STUB'
#!/bin/sh
echo "sleep $*" >>"$CALLS"
STUB
chmod +x "$work/bin/gh" "$work/bin/sleep"
PATH="$work/bin:$PATH"

failures=0
check() {
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAILED: $1 (got \"$2\", expected \"$3\")"
    failures=$((failures + 1))
  fi
}
# waits <state per poll>...; prints "<exit code> <sleeps>".
waits() {
  printf '%s\n' "$@" >"$STATES"
  rm -f "$POLLS"
  : >"$CALLS"
  status=0
  "$SCRIPT" tests abc123 push main >/dev/null 2>&1 || status=$?
  echo "$status $(grep -c '^sleep ' "$CALLS" || true)"
}

check "a passed job ends the wait at once" "$(waits 'completed success')" "0 0"
check "a failed job fails the wait" "$(waits 'completed failure')" "1 0"
check "a cancelled job fails the wait" "$(waits 'completed cancelled')" "1 0"
check "a skipped job fails the wait: it did not pass" "$(waits 'completed skipped')" "1 0"
check "no CI run, then no job, then a running one are waited out until it passes" \
  "$(waits no-run none 'in_progress null' 'completed success')" "0 3"
check "a job that fails after running fails the wait" "$(waits 'queued null' 'in_progress null' 'completed failure')" "1 2"
check "the newest CI run of the commit is asked for its jobs, not another workflow's run" \
  "$(waits 'completed success' >/dev/null; grep -c 'actions/runs/41/jobs' "$CALLS")" 1
check "the runs are asked for by commit, event and branch" \
  "$(waits 'completed success' >/dev/null; grep -c -- '-f head_sha=abc123 -f event=push -f branch=main' "$CALLS")" 1

check "the job's failure names its conclusion and the run" \
  "$(printf '%s\n' 'completed failure' >"$STATES"; rm -f "$POLLS"; "$SCRIPT" tests abc123 push main 2>&1 >/dev/null)" \
  "CI's tests job ended as: failure (run 41)"
status=0
GH_FAILS=1 "$SCRIPT" tests abc123 push main >/dev/null 2>&1 || status=$?
check "a GitHub that does not answer fails the wait" "$status" 1
status=0
"$SCRIPT" tests abc123 push >/dev/null 2>&1 || status=$?
check "a call without the branch is refused" "$status" 2

[ "$failures" -eq 0 ] || { echo "$failures failed"; exit 1; }
echo "all passed"
