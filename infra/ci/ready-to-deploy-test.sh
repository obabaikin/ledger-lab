#!/bin/sh
# Checks ready-to-deploy.sh by the needed jobs' results, and that e2e.yml's ReadyToDeploy needs CI's tests.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/ready-to-deploy.sh"
WORKFLOW="$HERE/../../.github/workflows/e2e.yml"
TESTED="PR #7 run 11"

failures=0
check() {
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAILED: $1 (got \"$2\", expected \"$3\")"
    failures=$((failures + 1))
  fi
}
# needs <images-ready> <ci-tests> <e2e>
needs() {
  echo "{\"images-ready\": {\"result\": \"$1\", \"outputs\": {}}, \"ci-tests\": {\"result\": \"$2\", \"outputs\": {}},
    \"e2e\": {\"result\": \"$3\", \"outputs\": {}}}"
}
# verdict <on main> <tested> <images-ready> <ci-tests> <e2e>; prints "<exit code> <last line>".
verdict() {
  status=0
  out=$(NEEDS="$(needs "$3" "$4" "$5")" ON_MAIN="$1" TESTED="$2" "$SCRIPT" 2>&1) || status=$?
  echo "$status $(printf '%s\n' "$out" | tail -n 1)"
}

check "on main every needed job passed: ready" "$(verdict true '' success success success | cut -d' ' -f1)" 0
check "on main with CI's tests failed: not ready, and the job says which" \
  "$(verdict true '' success failure success)" "1 ci-tests: failure"
check "on main with CI's tests failed, though a pull request's run tested the tree: not ready" \
  "$(verdict true "$TESTED" success failure skipped)" "1 ci-tests: failure"
check "on main the scenario skipped for a tree a pull request's run passed: ready, naming the run" \
  "$(verdict true "$TESTED" success success skipped)" "0 every needed job passed; the scenario was tested on $TESTED"
check "on main the scenario skipped with no pull request's run named: not ready" \
  "$(verdict true '' success success skipped)" "1 e2e: skipped"
check "on main a pull request's run does not excuse a failed scenario" \
  "$(verdict true "$TESTED" success success failure)" "1 e2e: failure"
check "on main the images not ready: not ready" "$(verdict true '' failure success skipped | cut -d' ' -f1)" 1
check "on main a skipped CI's tests wait: not ready" "$(verdict true '' success skipped success)" "1 ci-tests: skipped"
check "on a pull request a skipped job counts as passed" \
  "$(verdict false '' success skipped success)" "0 every needed job passed (success skipped)"
check "on a pull request a failed scenario: not ready" "$(verdict false '' success skipped failure)" "1 e2e: failure"
status=0
NEEDS="$(needs success success success)" ON_MAIN=yes "$SCRIPT" >/dev/null 2>&1 || status=$?
check "an ON_MAIN that is neither true nor false is refused" "$status" 2

ready=$(sed -n '/^  ready-to-deploy:$/,/^  [a-z-]*:$/p' "$WORKFLOW")
check "ReadyToDeploy needs the job that waits for CI's tests, beside the images and the scenario" \
  "$(printf '%s\n' "$ready" | sed -n 's/^    needs: //p')" "[images-ready, ci-tests, e2e]"
# shellcheck disable=SC2016
check "the job that ReadyToDeploy needs waits for CI's tests job of the commit on main" \
  "$(sed -n '/^  ci-tests:$/,/^  [a-z-]*:$/p' "$WORKFLOW" |
    grep -cE '^      TESTS_JOB: tests$|^        run: infra/ci/ci-job.sh "\$TESTS_JOB" "\$GITHUB_SHA" push main$')" 2
check "ReadyToDeploy's verdict is this script's, told the pull request's run" \
  "$(printf '%s\n' "$ready" | grep -cE '^        run: infra/ci/ready-to-deploy.sh$|TESTED: \$\{\{ needs\.images-ready\.outputs\.tested \}\}$')" 2

[ "$failures" -eq 0 ] || { echo "$failures failed"; exit 1; }
echo "all passed"
