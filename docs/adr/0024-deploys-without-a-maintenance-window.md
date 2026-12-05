# ADR 0024: Deploys without a maintenance window

Status: accepted · Date: 2026-11-27 · Partly supersedes [ADR 0020](0020-gateway-deploys-without-downtime.md), [ADR 0021](0021-one-bank-around-the-clock.md)

## Context

The gateway already deploys without downtime ([ADR 0020](0020-gateway-deploys-without-downtime.md)). Everything else
was one Helm release, chosen and deployed by hand with a tag: every changed service restarted at once, and the other
services stopped before their new version started. On a bank that runs around the clock
([ADR 0021](0021-one-bank-around-the-clock.md)) a deploy is the most frequent planned disturbance, and its minutes
count against the error budget unless a maintenance window was declared 3 hours ahead.

The goal: a merge reaches the server by itself, and the bank's clients do not notice. While a service is replaced no
transfer takes longer than 3 s to its result, no request is refused with 503 and the gateway's connection pool never
times out; a deploy that breaks this undoes itself and says so. The limits: one server with 12 GB, so no second copy of
the bank; the cluster's API is reached only through an SSH tunnel, so nothing outside can push to it; and the Kafka
messages between the services have no schema registry, so their compatibility rests on the order of the deploys.

## Decision

**Flux pulls a pointer; nothing pushes to the cluster.** Flux runs in the cluster with four controllers (source,
kustomize, helm, notification) and follows the branch `deploy` of the public repository. The branch holds one file,
`release.yaml`, written by `infra/flux/release.sh`: the commit of `main` to run and six Helm releases of the one chart
at that commit. GitHub holds no key of the cluster, and the cluster none of GitHub. Passwords and keys reach the
releases from a Secret in the cluster, never from git.

**Six releases in a chain, one service at a time.** `platform` (Kafka, Postgres, monitoring, what the services share),
then `reporting`, `ledger`, `gateway`, `generator`, `control`; each depends on the one before, and the chart renders
only the objects of its release. A release starts once the one before is ready on the new revision and has passed its
check. Measured on k3d before the check existed, with a commit that changed only the ledger: the gateway's release
started 34 s after the ledger's second new pod was ready, not before. So at most one extra pod of a service exists at
any moment, and a failure names its service.

- **Only what changed.** A service's image tag is a hash of what its image is built from (its module, `common` for
  the bank's services, the Dockerfile, the build files). A service whose tag stays keeps its pods; the end-to-end test
  checks that by their uids. Control restarts on every deploy, as it shows the version, and it is the last of the
  chain.
- **How each is replaced.** The gateway, reporting and the generator start the new pod beside the old one, which stops
  once the new one is ready. Two generators would double the load, so one holds a sender lease in Postgres (5 s,
  renewed every second) and the new pod stays silent until the old one lets go. Control stops first: it is outside the
  clients' path. The ledger's two pods are replaced one after the other. The ledger joins its Kafka group dynamically
  under the cooperative assignor: a stopping pod leaves the group and only its partitions move, in about a second
  (measured on k3d), and a new pod reports ready only once it holds partitions.

**The newest ready commit of `main`.** `infra/ci/move-pointer.sh` moves the pointer to the newest first-parent commit
of `main` after the one that runs whose job `ReadyToDeploy` of its last end-to-end run passed (the one job that needs
every check the commit has to pass) and that has something to deploy against the one that runs: a change to what the
server renders, a module's image, the chart or the server's values file, or to the script that writes the pointer
(`infra/ci/changed.sh`). What runs is the pointer holding the version the site reports (`infra/flux/deployed-release.sh`;
control is the last release of the chain, so it reports a pointer's version only once the whole chain is through); a
site that does not answer leaves the pointer. The commits between are passed, and the deploy goes from what runs to
that commit at once. A commit the pointer was at before is not pointed at again, so the operator's move back is not
undone by the next run, and a commit whose chain failed is followed by the next ready one; while no commit newer than
the pointer's is ready the pointer stays, so an older ready one never takes it back. The job writes nothing but the
branch `deploy`; `main` takes pull requests only.

- **The order is held by time.** Flux applies the pointer only within :20-:22 (below), so a pointer is written at
  once at any minute but :19-:22 (:19 too, as Flux reads the branch every minute). A run within those minutes waits
  until :23 and then decides; a run that reaches them while it decides waits until :23 and pushes what it decided.
  A pointer written while a chain runs is applied at the next window, and is decided against the version the site
  still reports, so a service the running chain has already updated gets a release check again (Consequences).
  `ANY_MINUTE=1` lifts the wait.
- **Who starts it.** `ReadyToDeploy` finished on main (`workflow_run` of `e2e.yml`, whose last job it is); runs at
  :05 and :12 of every hour only for a lost event. No run by hand is part of a deploy.

**A deploy starts between minute 20 and 22 of the hour (UTC).** The closing of the hour's period runs from :00 to :15:
over 7 days on the server (167 periods) every verdict came 15.0 minutes after the period's end, median, p90 and
maximum alike, all `RECONCILED`. So the window opens at :20, and only once control's `/api/bank/periods` reports the
closing of the last period that is over ended, `RECONCILED` or `FAILED`; while it is still closing the hour is
skipped and the opening job's log says why, and a job that cannot read the periods fails, which is an alert, and
leaves the window closed. It also opens only when every HelmRelease of the bank is at rest, as helm-controller's
conditions tell: none has a spec it has not taken yet (`observedGeneration` behind `generation`), none has
`Reconciling` True (it installs, upgrades, tests or rolls back), and none waits (`Ready` False, `DependencyNotReady`)
for a release before it unless one has failed; a chain that ran past :55 into the next :20 so skips the hour, and the
log names the release. A release that failed and was rolled back (`Ready` False, not reconciling) is at rest, and so
are the ones behind it: the failed service stays old and the next ready commit may go. A job that cannot read the
releases fails and leaves the window closed. The operator opens the window without that check by hand
([operations](../guides/operations.md)). Outside the window the Kustomization that applies the pointer is suspended; a
chain that has started is not held by it and runs to its end, which is to come by :55. Nothing stops a chain at :55:
each release has 10 minutes to become ready, so six give at most 60; a chain with every service checked took 13 to
19 minutes on k3d, and one still running at :55 is an alert. Two CronJobs open and close the window. Opening is a patch that removes the pause and returns, as
`flux resume` waits for the reconciliation and its retry once opened a window that had closed meanwhile; closing is
`flux suspend`, at :22 and again at :24, so a first closing that failed or was skipped does not leave the window open
for a pointer written from :23. Each job reads back the state it was to leave and fails otherwise, and their deadlines (30 s to start,
60 s to end, and 30 s for a stopped pod) stay within the window's 2 minutes and the 2 minutes between the closing
runs, so a late job never acts after the job of the other kind. Their
account may get and patch that one Kustomization, list the Kustomizations of Flux's namespace, and get and list the
HelmReleases of the bank's namespace. This gives the hour
a fixed order: the period's closing until :15, the start at :20, an alert when a chain still runs at :55.

**The guarantee is checked per release; a failure rolls that release back.** Flux runs the release's test once its
new pods are ready: a Job that waits 2 minutes, so the new version is judged under load, and then asks Prometheus about
the time since that release's own upgrade started, at most those 2 minutes and the time set for replacing the service's
pods (90 or 120 s). Exactly 0 transfers over 3 s, 0 refusals (the gateway's `503 busy`, and the `503` of a stopping
gateway as its clients counted it) and 0 pool timeouts keep the guarantee. The check only asks Prometheus and prints
one line; no answer or an empty one is "not checked" and fails.

- The window starts at the release's own upgrade (decided 2026-12-05), as Helm renders the check's Job with the release
  and `helm test` runs it as stored: before, a fixed window looked back 210 to 240 s whatever the release did, and
  reporting, upgraded in seconds after a `platform` release that restarted Postgres, counted that outage as its own
  (`>3s 26, pool timeouts 11`), was rolled back and stopped the chain. A release that brings the database down itself
  fails its check. An upgrade start missing or after the check's time is "not checked" and fails.
- `platform` (Postgres, Kafka) is checked too when the chart or a values file given changed: from the moment it is
  ready until 2 minutes after, the same three counts at 0, so the bank came back after a restart of the database or of
  Kafka. The outage of the restart itself is not judged, as it counts against the error budget like any other
  (decided 2026-11-30); a bank that does not come back rolls `platform` back. Its line names when Postgres started, if
  it did during the upgrade, from the Postgres exporter's start time:
  `platform: guarantee kept in the last 121 s since it was ready; postgres started at …`.
- Only a service whose tag differs from the last pointer deployed in full is checked, and `platform` and every service
  when the chart or a values file the pointer names (the server's) differs from that pointer's. A release without a
  check does not wait.
- The check leaves out what the service levels leave out ([SLO guide](../guides/slo.md)): a crash from the page until
  60 s after it, and a load raised above 1300 transfers per second until 30 s after its end. Such a check passes as
  "not checked". One difference: the service levels judge such a load after all if an instance restarted during it;
  the check does not look at restarts, since a rollout restarts instances itself.
- A release that is not ready within 10 minutes or fails its test is rolled back to its last revision by Flux and
  stays failed, so the releases after it do not start. On k3d a crash of both ledger pods during the gateway's check
  gave `gateway: guarantee broken in the last 240 s: >3s 1946`: the gateway went back, the ledger kept its new
  version, the generator and control were not touched. The failure is mailed; control did not get the pointer's
  version, so the site still reports the one before, and the pointer goes to the next ready commit, the fix.
- **After a rollback the next merged pull request is the fix or a revert**: it is the newest commit and is deployed by
  itself, and the operator who moved the pointer back does not have to move it again.
- Flux also restores a field of the chart that was changed by hand in the cluster.

**The operator learns the outcome by mail.** Flux's events go to Alertmanager (one pod), which mails the ends of a
deploy: `deploy <commit>: OK` after control's release, `FAILED at <service>`, `ROLLED BACK at <service>`. Prometheus
alerts go the same way: a chain still running at :55, the node's available memory below 300 MiB, a container above
90 % of its memory limit, a certificate about to expire.

**A release that is stalled waits for a hand.** A node restarted in the middle of an upgrade left the gateway on its
new version with a failed check and nothing to roll back to (`Stalled`, `MissingRollbackTarget`); Flux then does
nothing more. No automatic way out is built: the operator decides, forward (one forced reconciliation) or back (the
pointer), and `helm rollback` by hand is not a way, as helm-controller owns the release's fields and refuses it.
kube-state-metrics publishes the releases' conditions, and a stalled release that was not rolled back is mailed as
`NEEDS A HAND NOW` with the highest importance and both ways on in its text.

**Memory.** Each Flux controller is limited to at least 1.25 × its peak over seven chains in five hours on k3d:
kustomize 96 MiB (peak 76), helm 68 (54), source 64 (48), notification 56 (43). Alertmanager and kube-state-metrics get
64 MiB each (13 and 19 MiB measured). The generator was cut from 1280 to 1080 MiB to make room.

## Known trade-offs

- **The memory limits exceed the server while the gateway is replaced.** With the second gateway pod the limits of
  all pods, plus k3s and containerd as measured, come to about 0.3 GB above the node's memory, before the OS's own
  processes; on 2026-12-05 this rose to about 0.7 GB when Postgres got 384 MiB more for its files' cache
  ([the sum](../guides/operations.md#memory)). Limits are ceilings, not use, so this is watched instead of
  fixed: the alerts on the node's available memory and on a container near its limit. The first such alert or a kill
  by the kernel means finding the memory or a larger server.
- **The check counts refusals, not every lost answer.** A request the client could not connect or got no answer to
  counts against availability but not in the check. On k3d over 6 hours and about 8 replacements of the gateway such
  answers came only in minutes with a node restart or a crash by the test. To revisit when the server is moved:
  whether an ordinary rollout there produces them.
- **The platform's check does not judge its restart.** Replacing Kafka or Postgres still stops the bank for seconds;
  the check only asks that the bank is back once `platform` is ready, and a chart change makes the chain about
  2 minutes longer for it.
- **The first seconds of a new pod.** A counter that a new pod first reports above zero is not seen by `increase()`,
  so a refusal before the pod's first scrape, a second, is missed.
- **A new metric of the check comes one commit before the check reads it.** The check asks the control that is still
  running; a metric it does not publish yet is an empty answer, and the first checked service is rolled back.
- **The load gauge has no samples while control restarts.** Between the old pod's last scrape and the new pod's
  first read of its pulses the check judges the window by its other samples; accepted, as a control that is back
  tells a pulse from the pulses kept, to the end of its aftermath.
- **What the cluster's Secret changes is not checked**, and a changed database password restarts no pod.
- **Drift is corrected at the release's interval of an hour**, and a field added by hand that the chart does not set
  is not removed.
- **The order rests on the clock.** A chain that runs past :55 holds the next window closed (its releases are not at
  rest), and the alert at :55 has told the operator.
- **A pointer waits for the next :20**, up to an hour, and a run that starts within :19-:22 waits up to 4 minutes.
- **A pointer written while a chain runs checks more than it changes**: the services that chain updated are checked
  again in the next one, each check about 2 minutes longer for the chain. The check judges the whole bank's guarantee
  over its window, so a chance spike in it (a transfer over 3 s, a `503`, a pool timeout) rolls back a service that did
  not change, stops the chain, mails `ROLLED BACK`, and that commit is not pointed at again. Rare: about 9 transfers
  over 3 s in 30 days outside the move. Comparing with the last pointer instead of the site's version is planned.
- **One node, no canary.** A new version takes all the traffic at once and is judged afterwards.

## Considered

- **An orchestrator of our own.** Built first: a script that released one service per step and a poller on the server.
  Its reviews found about 124 defects, most in shell paths taken rarely (a stop mid-step, a resume). Dropped for the
  standard tool; the queries of its check and the end-to-end checks of money were kept.
- **Argo CD with Argo Rollouts.** Measured on k3d: 348 MiB in 8 pods and 0.4–0.5 GiB more in k3s itself, against
  127 MiB in 5 pods and 63 MiB more for Flux with Flagger. The server has no room for it.
- **Flagger.** Without a service mesh or an ingress in front of the gateway its canary gets no share of the traffic,
  and it runs up to three gateway pods (its documentation). A thin check under `helm test` took its place; the
  queries are knowledge of the bank in any tool. To revisit with a mesh or an ingress in front of the gateway, or a
  second node.
- **One Helm release under Flux.** Every changed JVM starts at once, and a rollback takes them all back.
- **Every commit of `main` in order, one a run**, so each is deployed over the one before it, as a change of a
  contract between the services was made in two commits, the reader first. Built first and replaced: the order of a
  contract's change is kept by the rules of its fields (a reader tolerates a field it does not know, a field is added
  before it is read), not by the queue; the step from one version to the next is checked by the end-to-end test commit
  by commit; and a queue of several merges took as many hours, each waiting for the site to report the version of the
  one before.
- **Flux's commit status and `repository_dispatch` for "the chain before is through".** Flux's notification-controller
  can set a commit status on the pointer's commit when its Kustomization, waiting for every release, is ready, and send
  a dispatch that starts the pointer's job. Built and dropped: the dispatch needs a GitHub token with write access to
  the repository's contents in the cluster, and the status, the dispatch, the token's Secret and a switch for k3d
  added flags and ways to fail; the order is held by the minutes instead (decided by the author: the fewer flags, the
  fewer errors). To revisit if the minutes hold deploys back too long.
- **No pointer written within :20-:55**, while a chain may be running, so the site's version always told what the last
  chain left. Built and dropped: `ReadyToDeploy` on main mostly ends within those minutes, and GitHub started the
  scheduled runs at :05 and :12 late or not at all (2026-11-30: 01:05, 01:12, 03:05), so the pointer stood until it
  was moved by hand.
- **Kargo for the queue of commits.** Not measured; the queue is one CI script with tests. To revisit if that script
  starts to fail.
- **Blue/green.** Twice the bank's memory.
- **Pushing from CI**, with an SSH key in GitHub Actions or a self-hosted runner on the server: a key to the server
  kept outside it, or a runner's memory and jobs on the bank's one node. Flux pulls and needs neither.
- **GitHub as Flux's source in the end-to-end test.** A pull request's merge commit is on no branch there, and the
  test must not write a pointer to GitHub. Flux reads a bare repository on the runner instead, served over HTTP by a
  small wrapper around `git http-backend` (`infra/k3d/git-http.py`), as Flux takes no `git://` URL. To revisit
  if Flux reads a local repository or `git://`.
- **Delaying the failure's mail instead of kube-state-metrics.** helm-controller sends no event and has no metric for
  a stalled release; a delay would still not tell stalled from slow.
- **Kafka's CLI for the move away from static membership.** Kafka 4.2.1 has no command that removes static members;
  a small class in the ledger's image does it once and is to be deleted after the move
  ([operations](../guides/operations.md#moving-the-server-to-flux)).

## Consequences

- A merge needs no hand: CI builds the images that are missing, the end-to-end test deploys the commit over its
  parent, the pointer moves when `ReadyToDeploy` finished on main, the chain runs in the next window and the mail says
  how it ended. Several merges in an hour are deployed as one, the newest that is ready.
- A change of a contract between the services keeps the rules of its fields, as a deploy may pass commits.
- A chain with every service checked took 13 to 19 minutes on k3d, with two about 7, with none 2 to 3.
- The server is moved to Flux once, by hand; in the rehearsal on k3d Flux took the running bank over with every pod
  kept (same uids), and the hour of the move ended `BALANCED`. Until then it is deployed with `deploy.sh` as before.
- Of [ADR 0020](0020-gateway-deploys-without-downtime.md), "the other services still stop on a deploy" no longer
  holds; of [ADR 0021](0021-one-bank-around-the-clock.md), that the other services stop briefly.
- What production would add: several nodes, a canary with a share of the traffic, and a schema registry in place of
  the order of commits.
