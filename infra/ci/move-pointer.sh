#!/bin/sh
# Moves the deploy pointer to the newest main commit whose last e2e ReadyToDeploy passed and that has something to
# deploy against what runs; commits between are passed (ADR 0024).
# Never pushes within :19-:22 UTC, when Flux may apply it (infra/flux/window.sh); such a run waits until :23.
# A commit pointed at before is not deployed again: it was rolled back by hand or its chain failed.
# Each commit is decided by its own changed.sh, module-tag.sh and release.sh, which tagged its images.
# Usage: SITE_URL=<the site's address> REPOSITORY_URL=<git URL the cluster reads> GITHUB_REPOSITORY=<owner/name>
# [ANY_MINUTE=1] infra/ci/move-pointer.sh, in a full-history clone; gh needs GH_TOKEN.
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
# Above the e2e runs one commit gets: push, nightly ones, reruns.
E2E_RUNS_READ=100
E2E_JOBS_READ=100
SITE_TIMEOUT_SECONDS=20
NOTHING=3
CHANGED=infra/ci/changed.sh
MODULE_TAG=infra/ci/module-tag.sh
RELEASE=infra/flux/release.sh
# Flux's window and the minute before it, as the branch is read every minute.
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

pointed_commit() { sed -n 's/^  ref: {commit: "\([0-9a-f]*\)"}$/\1/p'; }
deployed=$(pointed_commit <"$previous")
if [ -z "$deployed" ] || ! git rev-list --first-parent "$main" | grep -qxF -- "$deployed"; then
  echo "the commit that runs, '$deployed', is not a commit of $MAIN_BRANCH: the pointer is moved by hand" >&2
  exit 1
fi

# Prints $NO_RUN, $NO_JOB, or ReadyToDeploy's status and conclusion in the commit's last e2e run on main.
# A run not completed is the last one and holds the pointer.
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
# Laid out as in the repository, since they call each other by relative paths.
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

# A merge counts as one commit. Newest first.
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
  wait_out_flux_minutes
  # Not forced: a pointer moved meanwhile is kept and this run fails.
  git push --quiet "$REMOTE" "$pointer:refs/heads/$POINTER_BRANCH"
  echo "pointer moved from $deployed to $candidate"
  exit 0
done
echo "no commit after $deployed is ready to deploy: the pointer stays"
