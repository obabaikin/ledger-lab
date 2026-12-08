#!/bin/sh
# Checks tested-on-pr.sh on a scratch repository whose main merges a pull request as GitHub does, with a stub gh that
# knows the artifacts and runs listed in files.
set -eu

SCRIPT="$(cd "$(dirname "$0")" && pwd)/tested-on-pr.sh"
NOT_FOUND=3
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export GITHUB_REPOSITORY=owner/bank
export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.invalid
export GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.invalid
export ARTIFACTS="$work/artifacts" RUNS="$work/runs" CALLS="$work/calls" PULLS="$work/pulls"
: >"$ARTIFACTS"
: >"$PULLS"
mkdir -p "$RUNS" "$work/bin"

# ARTIFACTS: "<artifact name> <run id>" per line; RUNS/<id>: the run as GitHub's API gives it;
# PULLS: "<number> <head branch> <head commit> <state>" per pull request.
cat >"$work/bin/gh" <<'STUB'
#!/bin/sh
echo "gh $*" >>"$CALLS"
[ -z "${GH_FAILS:-}" ] || { echo "HTTP 502" >&2; exit 1; }
name="" head="" state="" query="" previous=""
for argument in "$@"; do
  case "$argument" in name=*) name="${argument#name=}" ;; esac
  case "$previous" in --head) head="$argument" ;; --state) state="$argument" ;; --jq) query="$argument" ;; esac
  previous="$argument"
done
case "$*" in
  *actions/artifacts*)
    awk -v name="$name" 'BEGIN { printf "{\"artifacts\": ["; n = 0 }
      $1 == name { printf "%s{\"name\": \"%s\", \"workflow_run\": {\"id\": %s}}", (n++ ? ", " : ""), $1, $2 }
      END { print "]}" }' "$ARTIFACTS" ;;
  *actions/runs/*) cat "$RUNS/${2##*/}" ;;
  "pr list"*)
    [ -z "${GH_PR_LIST_FAILS:-}" ] || { echo "HTTP 502" >&2; exit 1; }
    awk -v head="$head" -v state="$state" 'BEGIN { printf "["; n = 0 }
      $2 == head && $4 == state { printf "%s{\"number\": %s, \"headRefOid\": \"%s\"}", (n++ ? ", " : ""), $1, $3 }
      END { print "]" }' "$PULLS" | jq -r "$query" ;;
  *) exit 2 ;;
esac
STUB
chmod +x "$work/bin/gh"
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
# run <id> [<conclusion> [<event> [<workflow path> [<head repository> [<pull requests>]]]]]
run() {
  pulls=${6:-'[{"number": 7}]'}
  cat >"$RUNS/$1" <<EOF
{"id": $1, "path": "${4:-.github/workflows/e2e.yml}", "event": "${3:-pull_request}", "conclusion": "${2:-success}",
 "head_repository": {"full_name": "${5:-$GITHUB_REPOSITORY}"}, "repository": {"full_name": "$GITHUB_REPOSITORY"},
 "head_branch": "feature", "head_sha": "$feature_head", "pull_requests": $pulls}
EOF
}
# leaves <artifact name of the commit> <run id>
leaves() { echo "$("$SCRIPT" --artifact "$1") $2" >>"$ARTIFACTS"; }
# Prints "<exit code> <output>".
found() {
  status=0
  out=$("$SCRIPT" "$@" 2>/dev/null) || status=$?
  echo "$status $out"
}

git init -q -b main "$work/repo"
cd "$work/repo"
git config commit.gpgsign false
echo one >ledger.txt
git add -A && git commit -qm start
echo two >>ledger.txt
git commit -qam "main moves"
main=$(git rev-parse HEAD)
git checkout -q -b feature
echo gateway >gateway.txt
git add -A && git commit -qm feature
feature_head=$(git rev-parse HEAD)
# The pull request's run tests GitHub's merge of the branch into main; the merge on main is another commit.
git checkout -q --detach "$main"
git merge -q --no-ff -m "test merge" feature
tested=$(git rev-parse HEAD)
git checkout -q main
git merge -q --no-ff -m "Merge pull request #7" feature
merged=$(git rev-parse HEAD)

check "the artifact names the commit's tree and its first parent's tree" "$("$SCRIPT" --artifact "$merged")" \
  "tested-$(git rev-parse "$merged^{tree}")-$(git rev-parse "$main^{tree}")"
check "a commit no pull request's run tested is not found" "$(found "$merged")" "$NOT_FOUND "

run 11
leaves "$tested" 11
check "main's merge of a pull request whose run passed its merge over the same main is found" "$(found "$merged")" \
  "0 PR #7 run 11"
check "the commit is HEAD by default" "$(found)" "0 PR #7 run 11"

# Once a pull request is merged, GitHub gives its runs with no pull_requests.
run 11 success pull_request .github/workflows/e2e.yml "$GITHUB_REPOSITORY" "[]"
{
  echo "5 feature 0000000000000000000000000000000000000000 merged"
  echo "6 feature $feature_head open"
  echo "7 feature $feature_head merged"
  echo "8 other $feature_head merged"
} >"$PULLS"
check "a merged pull request's run is named by its branch's merged pull request with the run's head" \
  "$(found "$merged")" "0 PR #7 run 11"
: >"$PULLS"
check "a merged pull request's run that its branch does not name is found without a number" "$(found "$merged")" \
  "0 PR #? run 11"
check "a GitHub that does not list the branch's pull requests still finds the run, without a number" \
  "$(GH_PR_LIST_FAILS=1 found "$merged")" "0 PR #? run 11"
run 11

git checkout -q -b later "$main"
echo three >>ledger.txt
git commit -qam "main moves again"
git checkout -q main
over_later=$(git commit-tree "$merged^{tree}" -p "$(git rev-parse later)" -p feature -m "the same tree over a later main")
check "the same tree over another main than the run tested is not found: main runs the scenario" \
  "$(found "$over_later")" "$NOT_FOUND "

: >"$ARTIFACTS"
git checkout -q --detach "$main"
echo stale >gateway.txt
git add -A && git commit -qm "an older head of the branch"
older=$(git rev-parse HEAD)
git checkout -q main
run 12
leaves "$older" 12
check "a run that tested another tree over the same main is not found" "$(found "$merged")" "$NOT_FOUND "

: >"$ARTIFACTS"
run 13 failure
leaves "$tested" 13
check "a failed run is not found" "$(found "$merged")" "$NOT_FOUND "
run 14
leaves "$tested" 14
check "a passed run beside a failed one of the same tree is found" "$(found "$merged")" "0 PR #7 run 14"

for kind in "push run:success push" "other workflow:success pull_request .github/workflows/ci.yml" \
    "fork:success pull_request .github/workflows/e2e.yml someone/bank"; do
  : >"$ARTIFACTS"
  # shellcheck disable=SC2086
  run 15 ${kind#*:}
  leaves "$tested" 15
  check "an artifact of the tree in a ${kind%%:*} is not found" "$(found "$merged")" "$NOT_FOUND "
done

check "a GitHub that does not answer fails the call, not \"not found\"" "$(GH_FAILS=1 found "$merged")" "2 "
check "a commit without a parent is not found" "$(found "$(git rev-list --max-parents=0 HEAD)")" "$NOT_FOUND "
check "an unknown commit fails the call" "$(found no-such-commit)" "2 "
check "a call without the repository is refused" "$(GITHUB_REPOSITORY='' found "$merged")" "2 "

[ "$failures" -eq 0 ] || { echo "$failures failed"; exit 1; }
echo "all passed"
