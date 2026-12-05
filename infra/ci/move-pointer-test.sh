#!/bin/sh
# Checks move-pointer.sh on a scratch repository and its clone, with a curl that answers as the site, a gh that answers
# as GitHub's list of e2e runs and a run's jobs, and a date and a sleep that answer for the clock: a run within :19-:22
# UTC, or one that reaches them while it decides, pushes only at :23, unless ANY_MINUTE=1; the commit that runs is the pointer holding the site's version, and
# a site that does not answer or runs a version no pointer holds leaves the pointer; the pointer goes to the newest
# commit of main after the one that runs whose job ReadyToDeploy of its last e2e run passed and that has something to
# deploy against it, passing newer commits whose ReadyToDeploy has not passed, has not finished or is missing, a merge
# counting as one commit; a commit the pointer was at before is not pointed at again; a commit's pointer is written by
# that commit's own scripts and names the server's values file after the chart's, and a commit that changes that file
# alone gets a pointer that checks the platform and every service; and the workflow starts the script when
# ReadyToDeploy finished on
# main, twice an hour before the window and by hand, and gives it time for the wait.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/move-pointer.sh"
RELEASE="$HERE/../flux/release.sh"
WORKFLOW="$HERE/../../.github/workflows/deploy-pointer.yml"
# The scripts a commit decides its own pointer with.
OWN_SCRIPTS="infra/ci/changed.sh infra/ci/module-tag.sh infra/flux/release.sh"
URL=http://git.example.invalid/ledger-lab.git
SERVER_VALUES=infra/server/values.yaml
SITE=http://site.example.invalid
# A minute the pointer may move in, for the checks that are not about the minute.
FREE_MINUTE=5
failures=0
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.invalid
export GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.invalid

check() {
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1: got '$2', expected '$3'"
    failures=$((failures + 1))
  fi
}

tools="$work/tools"
runs="$work/runs"
calls="$work/calls"
mkdir -p "$tools" "$runs"
cat >"$tools/curl" <<'EOF'
#!/bin/sh
echo "curl $*" >>"$CALLS"
[ -n "${SITE_ANSWER:-}" ] || exit 22
printf '%s' "$SITE_ANSWER"
EOF
# The minute of the hour is MINUTE's, or the one in MINUTE_FILE once it is written; any other date is the system's.
cat >"$tools/date" <<EOF
#!/bin/sh
if [ "\$*" = "-u +%M" ]; then
  if [ -n "\${MINUTE_FILE:-}" ] && [ -f "\$MINUTE_FILE" ]; then cat "\$MINUTE_FILE"; else echo "\$MINUTE"; fi
else
  exec $(command -v date) "\$@"
fi
EOF
# Answers with the runs written for the commit asked about, or the jobs written for the run asked about; MEANWHILE is
# what happens while the script asks.
cat >"$tools/gh" <<'EOF'
#!/bin/sh
echo "gh $*" >>"$CALLS"
[ -z "${MEANWHILE:-}" ] || sh -c "$MEANWHILE"
[ -z "${GH_FAILS:-}" ] || exit 1
case "$*" in *head_sha=*) [ -z "${RUNS_FAIL:-}" ] || exit 1 ;; esac
commit=""
for argument in "$@"; do
  case "$argument" in
    head_sha=*) commit="${argument#head_sha=}" ;;
    repos/*/actions/runs/*/jobs) run="${argument%/jobs}"; run="${run##*/}" ;;
  esac
done
if [ -z "$commit" ]; then
  if [ -f "$RUNS/jobs-$run" ]; then cat "$RUNS/jobs-$run"; else echo '{"total_count": 0, "jobs": []}'; fi
elif [ -f "$RUNS/$commit" ]; then
  cat "$RUNS/$commit"
else
  echo '{"total_count": 0, "workflow_runs": []}'
fi
EOF
# Each sleep moves the minute in MINUTE_FILE one on.
cat >"$tools/sleep" <<'EOF'
#!/bin/sh
echo "sleep $*" >>"$CALLS"
if [ -n "${MINUTE_FILE:-}" ] && [ -f "$MINUTE_FILE" ]; then
  minute=$(cat "$MINUTE_FILE")
  printf '%02d\n' $(((${minute#0} + 1) % 60)) >"$MINUTE_FILE"
fi
EOF
chmod +x "$tools/curl" "$tools/gh" "$tools/date" "$tools/sleep"

# The site runs the version of the deploy branch's tip: its chain is through.
chain_done() { site_version=$(git show refs/heads/deploy:release.yaml | sed -n 's/^    version: "\(.*\)"$/\1/p' | head -n 1); }
site_version=none

# The e2e runs of a commit, as GitHub lists them, in the order given, and the jobs of each:
# e2e_runs <commit> <ReadyToDeploy>@<started>[@<created>] ...; a run that was not rerun was created when it started.
# <ReadyToDeploy> is the job's conclusion, the run's too; running: the run and the job are in progress; no-job: a run
# that passed, from before the job. The id of the last run given is left in $last_run.
run_ids=0
e2e_runs() {
  commit="$1"
  shift
  list=""
  for run in "$@"; do
    run_ids=$((run_ids + 1))
    last_run=$run_ids
    times="${run#*@}"
    ready="${run%%@*}"
    status=completed
    conclusion="\"$ready\""
    job="{\"name\": \"ReadyToDeploy\", \"status\": \"completed\", \"conclusion\": \"$ready\"}"
    case "$ready" in
      running)
        status=in_progress
        conclusion=null
        job="{\"name\": \"ReadyToDeploy\", \"status\": \"queued\", \"conclusion\": null}" ;;
      no-job)
        conclusion='"success"'
        job="" ;;
    esac
    e2e_job='{"name": "e2e", "status": "completed", "conclusion": "success"}'
    echo "{\"total_count\": 2, \"jobs\": [$e2e_job${job:+, $job}]}" >"$runs/jobs-$run_ids"
    list="$list${list:+, }{\"id\": $run_ids, \"head_sha\": \"$commit\", \"status\": \"$status\", \"conclusion\": $conclusion, \"run_started_at\": \"${times%%@*}\", \"created_at\": \"${times##*@}\"}"
  done
  echo "{\"total_count\": $#, \"workflow_runs\": [$list]}" >"$runs/$commit"
}
passed() { e2e_runs "$1" success@2026-11-26T10:00:00Z; }
failed() { e2e_runs "$1" failure@2026-11-26T10:00:00Z; }

bank="$work/bank"
clone="$work/clone"
git init -q -b main "$bank"
cd "$bank"
git config commit.gpgsign false
commit_change() {
  for path in "$@"; do
    mkdir -p "$(dirname "$path")"
    echo "$path" >>"$path"
  done
  git add -A
  git commit -q -m "$*"
  git rev-parse HEAD
}
# A pointer made by hand, as the first one is: point <commit> [<the pointer deployed in full>].
point() {
  PREVIOUS_RELEASE="${2:-}" "$RELEASE" "$1" "$URL" "$SERVER_VALUES" >"$work/pointed.yaml"
  blob=$(git hash-object -w "$work/pointed.yaml")
  tree=$(printf '100644 blob %s\trelease.yaml\n' "$blob" | git mktree)
  parent=$(git rev-parse --verify --quiet refs/heads/deploy || true)
  git update-ref refs/heads/deploy "$(git commit-tree "$tree" ${parent:+-p "$parent"} -m "by hand $1")"
}
tip() { git rev-parse --verify --quiet refs/heads/deploy || echo none; }
pointed() { git show refs/heads/deploy:release.yaml | sed -n 's/^  ref: {commit: "\(.*\)"}$/\1/p'; }
# Runs the script in the clone at a minute it may move in, the site answering with $site_version; the arguments are the
# environment of the run. Leaves the exit code in $status and the output in $work/output. An ANY_MINUTE of the caller's
# does not reach it.
move() {
  status=0
  : >"$calls"
  (cd "$clone" && env PATH="$tools:$PATH" CALLS="$calls" RUNS="$runs" SITE_URL="$SITE" REPOSITORY_URL="$URL" \
    GITHUB_REPOSITORY=owner/bank MINUTE="$FREE_MINUTE" ANY_MINUTE= \
    SITE_ANSWER="{\"turnstileSiteKey\": null, \"version\": \"$site_version\"}" "$@" "$SCRIPT") \
    >"$work/output" 2>&1 || status=$?
}
stays() {
  check "$1" "$status $(tip)" "0 $before"
}
last_line() { tail -n 1 "$work/output"; }

for script in $OWN_SCRIPTS; do
  mkdir -p "$(dirname "$script")"
  cp "$HERE/../../$script" "$script"
done
base=$(commit_change reporting/build.gradle.kts ledger-service/build.gradle.kts gateway/build.gradle.kts \
  generator/build.gradle.kts control/build.gradle.kts infra/helm/ledger-lab/values.yaml "$SERVER_VALUES")
git clone -q "$bank" "$clone"
# The minute a push reaches the repository at, the one in MINUTE_FILE, or "-" without it.
pushed_at="$work/pushed-at"
cat >.git/hooks/pre-receive <<EOF
#!/bin/sh
if [ -n "\${MINUTE_FILE:-}" ] && [ -f "\$MINUTE_FILE" ]; then cat "\$MINUTE_FILE"; else echo -; fi >"$pushed_at"
EOF
chmod +x .git/hooks/pre-receive
# After the clone: the script has to bring the tags itself, the versions are counted from them.
git tag v1.0.0 "$base"
docs=$(commit_change README.md)
gateway=$(commit_change gateway/First.java)
both=$(commit_change gateway/Second.java generator/Second.java)

passed "$gateway"
move
check "without a deploy branch nothing is written and the run ends well" "$status $(tip)" "0 none"

point "$base"
git show refs/heads/deploy:release.yaml >"$work/base.yaml"
before=$(tip)

passed "$gateway"
move
stays "a site that runs a version no pointer holds leaves the pointer where it is"
check "and the run says so, asking GitHub nothing" "$(last_line) $(grep -c '^gh ' "$calls" || true)" \
  "the site runs none, which no pointer holds: the pointer stays 0"
chain_done
move SITE_ANSWER=
stays "a site that does not answer leaves the pointer where it is"
move SITE_ANSWER='{"turnstileSiteKey": null}'
stays "a site that answers without a version leaves the pointer where it is"
check "the site is asked for its version at /api/site" "$(grep -c "^curl .* $SITE/api/site\$" "$calls")" 1
# Runs the script with the clock at the minute given, the arguments after it its environment; leaves in $result its exit
# code, the commit pointed at, the minute the push reached the repository at and the number of sleeps; puts the pointer
# back.
move_at() {
  minute="$1"
  shift
  rm -f "$pushed_at"
  echo "$minute" >"$work/minute"
  move MINUTE_FILE="$work/minute" "$@"
  result="$status $(pointed) $(cat "$pushed_at" 2>/dev/null || echo none) $(grep -c '^sleep ' "$calls" || true)"
  git update-ref refs/heads/deploy "$before"
}
for minute in 18 23 55 00; do
  move_at "$minute"
  check "a run at :$minute, outside :19-:22 UTC, writes the pointer at once" "$result" "0 $gateway $minute 0"
done
for minute in 19 22; do
  move_at "$minute"
  check "a run at :$minute, within :19-:22 UTC, waits until :23 and then writes the pointer" \
    "$(echo "$result" | cut -d' ' -f1-3)" "0 $gateway 23"
done
move_at 19
check "and says it waits for Flux's minutes to pass, asking neither the site nor GitHub before" \
  "$(head -n 1 "$work/output"); $(head -n 1 "$calls")" \
  "within :19-:22 UTC Flux may apply the pointer: waiting until :23; sleep 10"
check "the wait sleeps ten seconds at a time" "$(grep '^sleep ' "$calls" | sort -u)" "sleep 10"
move_at 18 MEANWHILE="echo 19 >'$work/minute'"
check "a run that reaches :19 while it decides pushes what it decided at :23" "$(echo "$result" | cut -d' ' -f1-3)" \
  "0 $gateway 23"
move_at 20 ANY_MINUTE=1
check "with ANY_MINUTE=1 a run at :20 writes the pointer at once" "$result" "0 $gateway 20 0"
move_at 18 MEANWHILE="echo 19 >'$work/minute'" ANY_MINUTE=1
check "with ANY_MINUTE=1 a run that reaches :19 while it decides pushes at once" "$result" "0 $gateway 19 0"
move GH_FAILS=1
check "an answer GitHub does not give fails the run and leaves the pointer" \
  "$([ "$status" -ne 0 ] && echo failed || echo ended) $(tip)" "failed $before"
move
check "once the site runs the pointer's version, the pointer moves" "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
# A merge commit's message, as GitHub returns it: its line breaks are \n inside the JSON strings.
message='"Merge pull request #1 from owner/branch\n\nFirst line\\\\n of the body\\c"'
printf '%s\n' "{\"total_count\": 1, \"workflow_runs\": [{\"id\": 900, \"status\": \"completed\",
  \"conclusion\": \"success\", \"run_started_at\": \"2026-11-26T10:00:00Z\",
  \"head_commit\": {\"message\": $message}}]}" >"$runs/$gateway"
printf '%s\n' "{\"total_count\": 1, \"jobs\": [{\"name\": \"ReadyToDeploy\", \"status\": \"completed\",
  \"conclusion\": \"success\", \"steps\": [{\"name\": $message}]}]}" >"$runs/jobs-900"
move
check "runs and jobs whose strings hold an escaped line break, as a merge commit's message has, move the pointer" \
  "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"

failed "$gateway"
failed "$both"
move
stays "with no commit after the pointer's whose ReadyToDeploy passed, the pointer stays"
check "and the run says no commit is ready" "$(last_line)" "no commit after $base is ready to deploy: the pointer stays"
check "the run says which commits it passed and why" "$(grep -c -e "^$both: ReadyToDeploy failure, passed$" \
  -e "^$gateway: ReadyToDeploy failure, passed$" -e "^$docs: nothing to deploy, passed$" "$work/output")" 3

passed "$gateway"
failed "$both"
move
check "a newest commit whose ReadyToDeploy failed is passed for an older one that passed" "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" success@2026-11-26T10:00:00Z running@2026-11-26T12:00:00Z
move
check "a newest commit whose last run has not finished is passed, though an earlier run passed" \
  "$status $(pointed) $(grep -c "^$both: ReadyToDeploy has not finished, passed$" "$work/output")" "0 $gateway 1"
git update-ref refs/heads/deploy "$before"
rm "$runs/$both"
move
check "a newest commit without an e2e run is passed" \
  "$status $(pointed) $(grep -c "^$both: no e2e run yet, ReadyToDeploy has not finished, passed$" "$work/output")" \
  "0 $gateway 1"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" no-job@2026-11-26T10:00:00Z
move
check "a newest commit whose last run has no ReadyToDeploy is passed, though the run passed" \
  "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" success@2026-11-26T10:00:00Z failure@2026-11-26T12:00:00Z cancelled@2026-11-26T11:00:00Z
move
check "a commit whose last run failed after one that passed is passed" "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" failure@2026-11-26T12:00:00Z success@2026-11-26T10:00:00Z
move
check "a failed run that started last counts, though GitHub lists a passed one after it" "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" success@2026-11-26T10:00:00Z failure@2026-11-26T13:00:00Z@2026-11-26T09:00:00Z
move
check "a run created first and rerun last counts as the last one: its failure passes the commit" \
  "$status $(pointed)" "0 $gateway"
git update-ref refs/heads/deploy "$before"
e2e_runs "$both" success@2026-11-26T13:00:00Z@2026-11-26T09:00:00Z failure@2026-11-26T10:00:00Z
move
check "a rerun's ReadyToDeploy wins over the first run's: a run created first and rerun green last makes it ready" \
  "$status $(pointed)" "0 $both"
git update-ref refs/heads/deploy "$before"
failed "$both"
passed "$gateway"
move
check "the e2e runs asked about are those of the e2e workflow for that commit on main, then the jobs of the last one" \
  "$(grep -A1 "head_sha=$gateway" "$calls")" \
  "gh api --method GET repos/owner/bank/actions/workflows/e2e.yml/runs -f head_sha=$gateway -f branch=main -F per_page=100
gh api --method GET repos/owner/bank/actions/runs/$last_run/jobs -F per_page=100"
git update-ref refs/heads/deploy "$before"

move RUNS_FAIL=1
check "an answer GitHub does not give about the e2e runs fails the run and leaves the pointer" \
  "$([ "$status" -ne 0 ] && echo failed || echo ended) $(tip)" "failed $before"
passed "$gateway"
operator=$(git commit-tree "$before^{tree}" -p "$before" -m meanwhile)
move MEANWHILE="git -C '$bank' update-ref refs/heads/deploy $operator"
check "a pointer moved by hand while the run was deciding is kept and the run fails" \
  "$([ "$status" -ne 0 ] && echo failed || echo ended) $(tip)" "failed $operator"
git update-ref refs/heads/deploy "$before"

third=$(commit_change reporting/Third.java)
later_docs=$(commit_change docs/notes.md)
passed "$both"
passed "$third"
failed "$later_docs"
main_before=$(git rev-parse refs/heads/main)
move
check "of three ready commits after the pointer's, the newest gets the pointer, one commit on deploy on the one before" \
  "$status $(pointed) $(git rev-list --count "$before..refs/heads/deploy") $(git rev-parse refs/heads/deploy^)" \
  "0 $third 1 $before"
check "a newer commit that is not ready is passed" \
  "$(grep -c "^$later_docs: ReadyToDeploy failure, passed$" "$work/output")" 1
check "the commits older than the one chosen are not asked about" "$(grep -c -e "$both" -e "$gateway" "$calls" || true)" 0
PREVIOUS_RELEASE="$work/base.yaml" "$RELEASE" "$third" "$URL" "$SERVER_VALUES" >"$work/expected.yaml"
check "the pointer is the commit's release.yaml, its checks decided against the pointer holding the site's version" \
  "$(git show refs/heads/deploy:release.yaml | cmp -s - "$work/expected.yaml" && echo same || echo differs)" same
check "every release of the pointer reads the server's values file after the chart's, then the Secret" \
  "$(git show refs/heads/deploy:release.yaml | tr '\n' '|' |
    grep -oF "|      valuesFiles:|        - infra/helm/ledger-lab/values.yaml|        - $SERVER_VALUES|  valuesFrom:|" |
    wc -l | tr -d ' ')" 6
check "so the services whose tags changed since that pointer, of the commits passed too, get the release check" \
  "$(grep -c '^    releaseCheck: {enabled: true}$' "$work/expected.yaml")" 3
check "the pointer's commit holds release.yaml alone" "$(git ls-tree -r --name-only refs/heads/deploy)" release.yaml
check "the run writes the deploy branch alone" \
  "$(git rev-parse refs/heads/main) $(git for-each-ref --format='%(refname)' | tr '\n' ' ')" \
  "$main_before refs/heads/deploy refs/heads/main refs/tags/v1.0.0 "
git show refs/heads/deploy:release.yaml >"$work/third.yaml"

before=$(tip)
move
stays "while the site runs the version before, a ready commit older than the pointer's does not take the pointer back"
check "and the run says the pointer is at the newest ready commit" "$(last_line)" \
  "$third: the pointer is there, and no newer commit is ready: the pointer stays"
passed "$later_docs"
move
check "a ready commit newer than the pointer's goes, compared with what runs, not with the pointer" \
  "$status $(pointed) $(git show refs/heads/deploy:release.yaml | grep -c '^    releaseCheck: {enabled: true}$')" \
  "0 $later_docs 3"
check "so a service whose tag the running chain gives it already is checked again, its pod staying as it is" \
  "$(git show refs/heads/deploy:release.yaml |
    awk '/^    services: / { tag = $0; next } /^    releaseCheck: \{enabled: true\}$/ { print tag }' |
    grep -xF -f "$work/third.yaml" | sed 's/^    services: {\([a-z]*\): .*/\1/' | tr '\n' ' ')" \
  "reporting gateway generator "
failed "$later_docs"
git update-ref refs/heads/deploy "$before"
chain_done
move
stays "with nothing ready after the pointer's commit, the pointer stays"
check "and the run says so" "$(last_line)" "no commit after $third is ready to deploy: the pointer stays"

point "$gateway" "$work/third.yaml"
chain_done
before=$(tip)
passed "$both"
move
check "a commit the pointer was at before is not pointed at again: after a move back by hand the newest other one is" \
  "$status $(pointed)" "0 $both"
check "the run says it passed that commit" \
  "$(grep -c "^$third: the pointer was there before, passed$" "$work/output")" 1
check "and no e2e run is asked about for it" "$(grep -c "$third" "$calls" || true)" 0
point "$third" "$work/third.yaml"
chain_done
before=$(tip)
move
stays "with only commits the pointer was at before after its commit, the pointer stays"

git checkout -q -b feature
first_of_branch=$(commit_change control/Branch.java)
commit_change control/Branch.java >/dev/null
git checkout -q main
git merge -q --no-ff -m merge feature
merge=$(git rev-parse HEAD)
passed "$first_of_branch"
failed "$merge"
move
stays "a merge is taken as the one commit of main, not the commits of its branch, whose own e2e passed"
passed "$merge"
move
check "a merge whose ReadyToDeploy passed gets the pointer" "$status $(pointed)" "0 $merge"
git show refs/heads/deploy:release.yaml >"$work/merge.yaml"
chain_done

# This commit's module-tag.sh and release.sh differ from the ones the run is started from, and the commit after it
# changes them again.
sed -i 's/^TAG_LENGTH=12$/TAG_LENGTH=10/' infra/ci/module-tag.sh
sed -i 's/^RELEASE_TIMEOUT=10m$/RELEASE_TIMEOUT=11m/' infra/flux/release.sh
git add -A
git commit -q -m 'tags of 10 characters, a longer timeout'
own_rule=$(git rev-parse HEAD)
sed -i 's/^TAG_LENGTH=10$/TAG_LENGTH=8/' infra/ci/module-tag.sh
sed -i 's/^RELEASE_TIMEOUT=11m$/RELEASE_TIMEOUT=12m/' infra/flux/release.sh
git add -A
git commit -q -m 'tags of 8 characters, a still longer timeout'
later_rule=$(git rev-parse HEAD)
passed "$own_rule"
before=$(tip)
move
check "a commit's pointer is written by its own release.sh, not the one the run is started from or a later commit's" \
  "$status $(pointed) $(git show refs/heads/deploy:release.yaml | grep -c '^  timeout: 11m$')" "0 $own_rule 6"
check "a commit's pointer names its images by its own module-tag.sh" \
  "$(git show refs/heads/deploy:release.yaml | grep -cE '^    services: \{[a-z]+: \{tag: "[0-9a-f]{10}"\}\}$')" 5
chain_done
passed "$later_rule"
move
check "and the commit after it gets its pointer by its own scripts in turn" \
  "$(pointed) $(git show refs/heads/deploy:release.yaml | grep -c '^  timeout: 12m$')" "$later_rule 6"
chain_done
served=$(commit_change "$SERVER_VALUES")
passed "$served"
move
check "a commit that changes only infra/server/values.yaml has something to deploy: it gets the pointer" \
  "$status $(pointed)" "0 $served"
check "and its pointer checks the platform and every service" \
  "$(git show refs/heads/deploy:release.yaml | grep -c '^    releaseCheck: {enabled: true}$')" 6
chain_done
before=$(tip)
git rm -q infra/ci/changed.sh
git commit -q -m 'no changed.sh'
move
check "a commit without the scripts that decide its pointer fails the run and leaves the pointer" \
  "$([ "$status" -ne 0 ] && echo failed || echo ended) $(tip)" "failed $before"

point "$first_of_branch" "$work/merge.yaml"
chain_done
by_hand=$(tip)
move
check "a pointer set by hand to a commit that is not one of main's own fails the run and stays" \
  "$([ "$status" -ne 0 ] && echo failed || echo ended) $(tip)" "failed $by_hand"

status=0
(cd "$clone" && env PATH="$tools:$PATH" CALLS="$calls" GITHUB_REPOSITORY=owner/bank "$SCRIPT") \
  >/dev/null 2>&1 || status=$?
check "a call without the repository's URL is refused" "$status $(tip)" "2 $by_hand"

check "the workflow starts a run when ReadyToDeploy finished on main, by the hour and by hand" \
  "$(sed -n '/^on:$/,/^$/p' "$WORKFLOW" | grep -E '^  [a-z_]+:' | tr -d ' \n')" \
  "workflow_run:schedule:workflow_dispatch:"
check "the finished run it starts on is e2e's, which ends with ReadyToDeploy, on main" \
  "$(sed -n '/^  workflow_run:$/,/^  [a-z_]*:$/p' "$WORKFLOW" | grep -E '^    ' | tr -s ' ' | tr '\n' ';')" \
  " workflows: [e2e]; types: [completed]; branches: [main];"
check "the hourly runs, for a lost event, are at :05 and :12, two tries before the window" \
  "$(sed -n '/^  schedule:$/,/^  [a-z_]*:$/s/^    - cron: //p' "$WORKFLOW")" "'5,12 * * * *'"
check "the job has 10 minutes: a wait of up to 4 minutes for Flux's minutes to pass, and the run" \
  "$(grep -c '^    timeout-minutes: 10$' "$WORKFLOW")" 1
check "the job gets the site's address" "$(grep -cF "SITE_URL: \${{ vars.DEPLOY_SITE_URL }}" "$WORKFLOW")" 1

if [ "$failures" -gt 0 ]; then
  echo "$failures failed"
  exit 1
fi
echo "all passed"
