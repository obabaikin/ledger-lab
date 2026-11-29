#!/bin/sh
# Moves the deploy pointer (the branch deploy, infra/flux/release.sh) to the next commit of main that has something to
# deploy, one commit a run, so every commit of main is deployed over the one before it. The pointer stays while the site
# reports another version than the pointer's (its chain is not through, or was rolled back), while the site does not
# answer, and while the job ReadyToDeploy of the commit's last e2e run has not passed: not run yet, not finished,
# failed, or a run from before that job. A commit with nothing to deploy (changed.sh) is
# passed without a pointer of its own: the site keeps the version of the last pointer, so the next run is not held.
# A commit the branch deploy has pointed at before is not deployed again: the pointer was moved back by hand, and it
# stays until the operator moves it forward, to that commit or a later one.
# What a commit has to deploy and its pointer are decided by that commit's own changed.sh, module-tag.sh and release.sh:
# its images were tagged by its module-tag.sh, whatever main's newest says. Its pointer names the server's values file
# its changed.sh compares (SERVER_VALUES there), which Flux reads from the commit's tree, after the chart's own and
# before the Secret's.
# A run outside :55-:09 UTC, the minutes between the hour's chain and the next window, leaves the pointer and asks
# nothing; ANY_MINUTE=1 lifts that for the operator's run by hand.
# Usage: SITE_URL=<the site's address> REPOSITORY_URL=<git URL the cluster reads> GITHUB_REPOSITORY=<owner/name>
# [ANY_MINUTE=1] infra/ci/move-pointer.sh, in a clone with the whole history; gh needs GH_TOKEN. Writes nothing but the
# branch deploy.
# Known limit: control reports a version as soon as its pod runs, while its own release check (the chart's
# releaseCheck.settleSeconds and its queries) is still to end; a run within that time takes the chain for done and may
# move the pointer although control is then rolled back. A run within :55-:09 comes after the hour's chain has had its
# time; the limit is left for a run with ANY_MINUTE=1 while a chain is running.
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
# The minutes of the hour, UTC, a run may move the pointer in; the span wraps over the full hour.
POINTER_MINUTES_FROM=55
POINTER_MINUTES_TO=9

if [ $# -ne 0 ] || [ -z "${SITE_URL:-}" ] || [ -z "${REPOSITORY_URL:-}" ] || [ -z "${GITHUB_REPOSITORY:-}" ]; then
  echo "usage: SITE_URL=<address> REPOSITORY_URL=<git URL> GITHUB_REPOSITORY=<owner/name> $0" >&2
  exit 2
fi

minute=$(date -u +%M)
minute=${minute#0}
if [ "${ANY_MINUTE:-}" != 1 ] && [ "$minute" -lt "$POINTER_MINUTES_FROM" ] && [ "$minute" -gt "$POINTER_MINUTES_TO" ]; then
  printf 'outside :%02d-:%02d UTC (now :%02d): the pointer stays\n' "$POINTER_MINUTES_FROM" "$POINTER_MINUTES_TO" "$minute"
  exit 0
fi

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
# The pointer deployed in full is the newest one holding the site's version; the chain is through when that is the tip.
if ! "$HERE/../flux/deployed-release.sh" "$site" "$tip" >"$previous" ||
    ! git show "$tip:$POINTER_FILE" | cmp -s - "$previous"; then
  echo "the site runs $site, not the pointer's version: the pointer stays"
  exit 0
fi

# As release.sh writes it.
pointed_commit() { sed -n 's/^  ref: {commit: "\([0-9a-f]*\)"}$/\1/p'; }
deployed=$(pointed_commit <"$previous")
if [ -z "$deployed" ] || ! git rev-list --first-parent "$main" | grep -qxF -- "$deployed"; then
  echo "the pointer's commit '$deployed' is not a commit of $MAIN_BRANCH: the pointer is moved by hand" >&2
  exit 1
fi

# Prints the state of ReadyToDeploy in the commit's last e2e run: $NO_RUN, $NO_JOB, or the job's status and conclusion.
# Runs of every status are read: a run not completed, a rerun among them, is the last one and holds the pointer.
ready_to_deploy() {
  runs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/workflows/$E2E_WORKFLOW/runs" \
    -f head_sha="$1" -F per_page="$E2E_RUNS_READ") || return 1
  # A rerun keeps the run's created_at and gets a new run_started_at.
  run=$(echo "$runs" |
    jq -r '.workflow_runs | sort_by(.run_started_at) | last | if . then "\(.id) \(.status)" else "" end')
  if [ -z "$run" ]; then
    echo "$NO_RUN"
    return 0
  fi
  # The jobs listed are those of the run's latest attempt.
  jobs=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/runs/${run%% *}/jobs" -F per_page="$E2E_JOBS_READ") ||
    return 1
  echo "$jobs" | jq -r --arg name "$READY_JOB" --arg run_status "${run#* }" --arg completed "$COMPLETED" \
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

# A merge counts as the one commit main got, not as the commits of its branch.
for candidate in $(git rev-list --first-parent --reverse "$deployed..$main"); do
  if pointed_before "$candidate"; then
    echo "the pointer was at $candidate before and was moved back by hand: the operator moves it forward; the pointer stays"
    exit 0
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
  echo "$candidate:"
  echo "$changes"
  ready=$(ready_to_deploy "$candidate") || { echo "cannot read the e2e runs of $candidate" >&2; exit 1; }
  case "$ready" in
    "$COMPLETED $READY_PASSED") ;;
    "$NO_RUN")
      echo "no e2e run of $candidate yet: $READY_JOB of $candidate has not finished: the pointer stays"
      exit 0 ;;
    "$NO_JOB")
      echo "the last e2e run of $candidate has no job $READY_JOB, a run from before it: the pointer stays"
      exit 0 ;;
    "$COMPLETED "*)
      echo "$READY_JOB of $candidate: ${ready#"$COMPLETED "}: the pointer stays"
      exit 0 ;;
    *)
      echo "$READY_JOB of $candidate has not finished: the pointer stays"
      exit 0 ;;
  esac
  PREVIOUS_RELEASE="$previous" "$own/$RELEASE" "$candidate" "$REPOSITORY_URL" "$server_values" >"$release"
  blob=$(git hash-object -w "$release")
  tree=$(printf '100644 blob %s\t%s\n' "$blob" "$POINTER_FILE" | git mktree)
  pointer=$(git commit-tree "$tree" -p "$tip" -m "deploy $candidate")
  # Not forced: a pointer moved meanwhile, by hand or by another run, is kept and this run fails.
  git push --quiet "$REMOTE" "$pointer:refs/heads/$POINTER_BRANCH"
  echo "pointer moved from $deployed to $candidate"
  exit 0
done
echo "nothing to deploy after $deployed"
