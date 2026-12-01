#!/bin/sh
# Moves the deploy pointer (the branch deploy, infra/flux/release.sh) to the newest commit of main after the one that
# runs on the server that is ready to deploy: the job ReadyToDeploy of its last e2e run on main passed, and it has something to
# deploy (changed.sh, against the commit that runs). The commits between are passed: the deploy goes from what runs to
# that commit at once (ADR 0024). What runs is the pointer holding the site's version (deployed-release.sh); the site
# that does not answer, or runs a version no pointer holds, leaves the pointer.
# A pointer is never pushed within :19-:22 UTC: Flux applies the pointer within :20-:22 (infra/flux/window.sh) and
# reads the branch every minute, so :19 counts too. A run within those minutes waits until :23 and then decides; a run
# that reaches them while it decides waits until :23 and then pushes what it decided. Any other minute it writes at
# once, a chain running too: Flux applies the pointer at the next window only. ANY_MINUTE=1 lifts the wait.
# A commit the branch deploy has pointed at before is not deployed again: the pointer was moved back from it by hand,
# or its chain failed; the next ready commit after it is the fix.
# What a commit has to deploy and its pointer are decided by that commit's own changed.sh, module-tag.sh and release.sh:
# its images were tagged by its module-tag.sh, whatever main's newest says. Its pointer names the server's values file
# its changed.sh compares (SERVER_VALUES there), which Flux reads from the commit's tree, after the chart's own and
# before the Secret's.
# Usage: SITE_URL=<the site's address> REPOSITORY_URL=<git URL the cluster reads> GITHUB_REPOSITORY=<owner/name>
# [ANY_MINUTE=1] infra/ci/move-pointer.sh, in a clone with the whole history; gh needs GH_TOKEN. Writes nothing but the
# branch deploy.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
REMOTE="${REMOTE:-origin}"
MAIN_BRANCH=main
POINTER_BRANCH=deploy
POINTER_FILE=release.yaml
E2E_WORKFLOW="${E2E_WORKFLOW:-e2e.yml}"
READY_JOB=ReadyToDeploy
READY_PASSED=success
COMPLETED=completed
NO_RUN=none
NO_JOB=no-job
# Above any number of e2e runs one commit gets: its push, the nightly ones until the next merge, reruns by hand.
E2E_RUNS_READ=100
E2E_JOBS_READ=100
SITE_TIMEOUT_SECONDS=20
# changed.sh's exit code for "nothing to deploy".
NOTHING=3
CHANGED=infra/ci/changed.sh
MODULE_TAG=infra/ci/module-tag.sh
RELEASE=infra/flux/release.sh
# The minutes of the hour, UTC, in which Flux may apply a pointer: its window (infra/flux/window.sh), and the minute
# before it, as the branch is read every minute.
FLUX_MINUTES_FROM=19
FLUX_MINUTES_TO=22
WAIT_STEP_SECONDS=10

if [ $# -ne 0 ] || [ -z "${SITE_URL:-}" ] || [ -z "${REPOSITORY_URL:-}" ] || [ -z "${GITHUB_REPOSITORY:-}" ]; then
  echo "usage: SITE_URL=<address> REPOSITORY_URL=<git URL> GITHUB_REPOSITORY=<owner/name> $0" >&2
  exit 2
fi

within_flux_minutes() {
  minute=$(date -u +%M)
  minute=${minute#0}
  [ "$minute" -ge "$FLUX_MINUTES_FROM" ] && [ "$minute" -le "$FLUX_MINUTES_TO" ]
}
wait_out_flux_minutes() {
  if [ "${ANY_MINUTE:-}" = 1 ] || ! within_flux_minutes; then
    return 0
  fi
  printf 'within :%02d-:%02d UTC Flux may apply the pointer: waiting until :%02d\n' \
    "$FLUX_MINUTES_FROM" "$FLUX_MINUTES_TO" "$((FLUX_MINUTES_TO + 1))"
  while within_flux_minutes; do
    sleep "$WAIT_STEP_SECONDS"
  done
}
wait_out_flux_minutes

site=$(curl -sf --max-time "$SITE_TIMEOUT_SECONDS" "$SITE_URL/api/site" | jq -er '.version | strings') || site=""
if [ -z "$site" ]; then
  echo "the site does not answer with its version: the pointer stays"
  exit 0
fi

git fetch --quiet --prune --tags "$REMOTE"
main="refs/remotes/$REMOTE/$MAIN_BRANCH"
tip=$(git rev-parse --verify --quiet "refs/remotes/$REMOTE/$POINTER_BRANCH^{commit}") || {
  echo "no branch $POINTER_BRANCH: the first pointer is set by hand"
  exit 0
}

previous=$(mktemp)
release=$(mktemp)
scripts=$(mktemp -d)
trap 'rm -rf "$previous" "$release" "$scripts"' EXIT
if ! "$HERE/../flux/deployed-release.sh" "$site" "$tip" >"$previous" 2>/dev/null; then
  echo "the site runs $site, which no pointer holds: the pointer stays"
  exit 0
fi

# As release.sh writes it.
pointed_commit() { sed -n 's/^  ref: {commit: "\([0-9a-f]*\)"}$/\1/p'; }
deployed=$(pointed_commit <"$previous")
if [ -z "$deployed" ] || ! git rev-list --first-parent "$main" | grep -qxF -- "$deployed"; then
  echo "the commit that runs, '$deployed', is not a commit of $MAIN_BRANCH: the pointer is moved by hand" >&2
  exit 1
fi

# Prints the state of ReadyToDeploy in the commit's last e2e run on main: $NO_RUN, $NO_JOB, or the job's status and
# conclusion.
# Runs of every status are read: a run not completed, a rerun among them, is the last one and holds the pointer.
ready_to_deploy() {
  runs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/workflows/$E2E_WORKFLOW/runs" \
    -f head_sha="$1" -f branch="$MAIN_BRANCH" -F per_page="$E2E_RUNS_READ") || return 1
  # A rerun keeps the run's created_at and gets a new run_started_at.
  run=$(printf '%s\n' "$runs" |
    jq -r '.workflow_runs | sort_by(.run_started_at) | last | if . then "\(.id) \(.status)" else "" end')
  if [ -z "$run" ]; then
    echo "$NO_RUN"
    return 0
  fi
  # The jobs listed are those of the run's latest attempt.
  jobs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/runs/${run%% *}/jobs" -F per_page="$E2E_JOBS_READ") ||
    return 1
  printf '%s\n' "$jobs" | jq -r --arg name "$READY_JOB" --arg run_status "${run#* }" --arg completed "$COMPLETED" \
    --arg no_job "$NO_JOB" '[.jobs[] | select(.name == $name)] | last
      | if . then "\(.status) \(.conclusion)" elif $run_status == $completed then $no_job else $run_status end'
}
pointed_before() {
  for pointer in $(git rev-list "$tip"); do
    git show "$pointer:$POINTER_FILE" 2>/dev/null | pointed_commit
  done | grep -qxF -- "$1"
}
# Leaves the candidate's scripts in $own, laid out as in the repository: they call each other by relative paths; and
# the server's values file its changed.sh compares in $server_values.
own_scripts() {
  own="$scripts/$1"
  mkdir "$own"
  for script in "$CHANGED" "$MODULE_TAG" "$RELEASE"; do
    git cat-file -e "$1:$script" 2>/dev/null || return 1
  done
  git archive "$1" -- "$CHANGED" "$MODULE_TAG" "$RELEASE" | tar -x -C "$own"
  server_values=$(sed -n 's/^SERVER_VALUES=//p' "$own/$CHANGED")
  [ -n "$server_values" ]
}

# A merge counts as the one commit main got, not as the commits of its branch. Newest first: the first ready one wins.
pointer_commit=$(git show "$tip:$POINTER_FILE" | pointed_commit)
for candidate in $(git rev-list --first-parent "$deployed..$main"); do
  # The pointer's own commit, not run yet or failed: an older ready commit would take the deploy back.
  if [ "$candidate" = "$pointer_commit" ]; then
    echo "$candidate: the pointer is there, and no newer commit is ready: the pointer stays"
    exit 0
  fi
  if pointed_before "$candidate"; then
    echo "$candidate: the pointer was there before, passed"
    continue
  fi
  own_scripts "$candidate" || {
    echo "$candidate lacks $CHANGED, $MODULE_TAG, $RELEASE or SERVER_VALUES in $CHANGED: the pointer is moved by hand" >&2
    exit 1
  }
  status=0
  changes=$("$own/$CHANGED" "$deployed" "$candidate") || status=$?
  if [ "$status" -eq "$NOTHING" ]; then
    echo "$candidate: nothing to deploy, passed"
    continue
  fi
  if [ "$status" -ne 0 ]; then
    echo "cannot compare $deployed with $candidate" >&2
    exit 1
  fi
  ready=$(ready_to_deploy "$candidate") || { echo "cannot read the e2e runs of $candidate" >&2; exit 1; }
  case "$ready" in
    "$COMPLETED $READY_PASSED") ;;
    "$NO_RUN")
      echo "$candidate: no e2e run yet, $READY_JOB has not finished, passed"
      continue ;;
    "$NO_JOB")
      echo "$candidate: its last e2e run has no job $READY_JOB, a run from before it, passed"
      continue ;;
    "$COMPLETED "*)
      echo "$candidate: $READY_JOB ${ready#"$COMPLETED "}, passed"
      continue ;;
    *)
      echo "$candidate: $READY_JOB has not finished, passed"
      continue ;;
  esac
  echo "$candidate:"
  echo "$changes"
  PREVIOUS_RELEASE="$previous" "$own/$RELEASE" "$candidate" "$REPOSITORY_URL" "$server_values" >"$release"
  blob=$(git hash-object -w "$release")
  tree=$(printf '100644 blob %s\t%s\n' "$blob" "$POINTER_FILE" | git mktree)
  pointer=$(git commit-tree "$tree" -p "$tip" -m "deploy $candidate")
  # Pushed as decided after the wait, as a pointer written while a chain runs is (ADR 0024).
  wait_out_flux_minutes
  # Not forced: a pointer moved meanwhile, by hand or by another run, is kept and this run fails.
  git push --quiet "$REMOTE" "$pointer:refs/heads/$POINTER_BRANCH"
  echo "pointer moved from $deployed to $candidate"
  exit 0
done
echo "no commit after $deployed is ready to deploy: the pointer stays"
