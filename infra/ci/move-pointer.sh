#!/bin/sh
# Moves the deploy pointer (the branch deploy, infra/flux/release.sh) to the newest commit of main after the one it
# points at that is ready to deploy: the job ReadyToDeploy of its last e2e run passed, and it has something to deploy
# (changed.sh, against the pointer's commit). The commits between are passed: the deploy goes from what runs to that
# commit at once (ADR 0024).
# The pointer moves only once the chain of the pointer before is through: Flux reports the end of its Kustomization,
# which waits for every release of the chain, as a commit status on the pointer's commit (infra/flux/notifications.sh),
# and the pointer stays until that status is success: none yet, pending, or failed (a release was rolled back, or the
# chain did not end in time) all hold it.
# A commit the branch deploy has pointed at before is not deployed again: the pointer was moved back from it by hand.
# What a commit has to deploy and its pointer are decided by that commit's own changed.sh, module-tag.sh and release.sh:
# its images were tagged by its module-tag.sh, whatever main's newest says. Its pointer names the server's values file
# its changed.sh compares (SERVER_VALUES there), which Flux reads from the commit's tree, after the chart's own and
# before the Secret's.
# Usage: REPOSITORY_URL=<git URL the cluster reads> GITHUB_REPOSITORY=<owner/name> infra/ci/move-pointer.sh, in a clone
# with the whole history; gh needs GH_TOKEN. Writes nothing but the branch deploy.
set -eu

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
# The context Flux's commit status of the pointer's Kustomization starts with: kind/name/, then its Provider's id.
FLUX_STATUS_CONTEXT=kustomization/deploy/
FLUX_DONE=success
# changed.sh's exit code for "nothing to deploy".
NOTHING=3
CHANGED=infra/ci/changed.sh
MODULE_TAG=infra/ci/module-tag.sh
RELEASE=infra/flux/release.sh
# Above the statuses one pointer's commit gets: one per end of its Kustomization.
STATUSES_READ=100

if [ $# -ne 0 ] || [ -z "${REPOSITORY_URL:-}" ] || [ -z "${GITHUB_REPOSITORY:-}" ]; then
  echo "usage: REPOSITORY_URL=<git URL> GITHUB_REPOSITORY=<owner/name> $0" >&2
  exit 2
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
# GitHub lists a commit's statuses newest first.
statuses=$(gh api --method GET "repos/$GITHUB_REPOSITORY/commits/$tip/statuses" -F per_page="$STATUSES_READ") ||
  { echo "cannot read the statuses of the pointer's commit $tip" >&2; exit 1; }
chain=$(echo "$statuses" |
  jq -r --arg context "$FLUX_STATUS_CONTEXT" '[.[] | select(.context | startswith($context))] | first | .state // ""')
case "$chain" in
  "$FLUX_DONE") ;;
  "")
    echo "Flux has not reported the end of the chain of the pointer's commit $tip yet: the pointer stays"
    exit 0 ;;
  *)
    echo "Flux reports $chain for the chain of the pointer's commit $tip: the pointer stays"
    exit 0 ;;
esac
git show "$tip:$POINTER_FILE" >"$previous"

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

# A merge counts as the one commit main got, not as the commits of its branch. Newest first: the first ready one wins.
for candidate in $(git rev-list --first-parent "$deployed..$main"); do
  if pointed_before "$candidate"; then
    echo "$candidate: the pointer was there before and was moved back by hand, passed"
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
  # Not forced: a pointer moved meanwhile, by hand or by another run, is kept and this run fails.
  git push --quiet "$REMOTE" "$pointer:refs/heads/$POINTER_BRANCH"
  echo "pointer moved from $deployed to $candidate"
  exit 0
done
echo "no commit after $deployed is ready to deploy: the pointer stays"
