#!/bin/sh
# Finds a pull request's passed e2e run that tested a commit's tree over its first parent's tree, so main need not run
# the scenario again: such a run leaves the artifact named by tested-artifact (e2e.yml).
# Usage: GITHUB_REPOSITORY=<owner/repo> infra/ci/tested-on-pr.sh [<commit>]; prints "PR #<number> run <id>";
#        infra/ci/tested-on-pr.sh --artifact [<commit>] prints the artifact's name for the commit.
# Exits 0 if found, 3 if not, else on error.
set -eu

E2E_WORKFLOW=.github/workflows/e2e.yml
ARTIFACT_PREFIX=tested
ARTIFACTS_READ=100
PASSED=success
PULL_REQUEST=pull_request
MERGED=merged
UNKNOWN_PR="?"
# Not 1: a failure that set -e turns into an exit must never read as "not tested".
NOT_FOUND=3
FAILED=2
USAGE="usage: GITHUB_REPOSITORY=<owner/repo> $0 [--artifact] [<commit>]"

name_only=no
if [ "${1:-}" = --artifact ]; then
  name_only=yes
  shift
fi
if [ $# -gt 1 ] || { [ "$name_only" = no ] && [ -z "${GITHUB_REPOSITORY:-}" ]; }; then
  echo "$USAGE" >&2
  exit "$FAILED"
fi
commit="${1:-HEAD}"

tree=$(git rev-parse --verify --quiet "$commit^{tree}") || { echo "no commit $commit" >&2; exit "$FAILED"; }
if ! base_tree=$(git rev-parse --verify --quiet "$commit^1^{tree}"); then
  echo "$commit has no parent to have been tested over" >&2
  exit "$NOT_FOUND"
fi
artifact="$ARTIFACT_PREFIX-$tree-$base_tree"
if [ "$name_only" = yes ]; then
  echo "$artifact"
  exit 0
fi

artifacts=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/artifacts" -f name="$artifact" \
  -F per_page="$ARTIFACTS_READ") || exit "$FAILED"
for run in $(printf '%s\n' "$artifacts" | jq -r '.artifacts[] | .workflow_run.id' | sort -u); do
  details=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run") || exit "$FAILED"
  # Only this repository's own pull requests: a fork's run may carry a workflow of its own.
  passed=$(printf '%s\n' "$details" | jq -c --arg path "$E2E_WORKFLOW" --arg passed "$PASSED" \
    --arg event "$PULL_REQUEST" --arg repository "$GITHUB_REPOSITORY" '
      select(.path == $path and .event == $event and .conclusion == $passed
             and .head_repository.full_name == $repository and .repository.full_name == $repository)')
  [ -n "$passed" ] || continue
  number=$(printf '%s\n' "$passed" | jq -r '.pull_requests[0].number // empty')
  if [ -z "$number" ]; then
    # GitHub empties a run's pull_requests once its pull request is merged; the branch's merged one with the run's head
    # is the run's.
    number=$(gh pr list --repo "$GITHUB_REPOSITORY" --head "$(printf '%s\n' "$passed" | jq -r .head_branch)" \
      --state "$MERGED" --json number,headRefOid \
      --jq "map(select(.headRefOid == \"$(printf '%s\n' "$passed" | jq -r .head_sha)\")) | .[0].number // \"$UNKNOWN_PR\"") \
      || number="$UNKNOWN_PR"
  fi
  echo "PR #$number run $run"
  exit 0
done
echo "no passed e2e run of a pull request tested $artifact" >&2
exit "$NOT_FOUND"
