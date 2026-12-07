# ADR 0024: Deploys without a maintenance window

Status: accepted · Date: 2026-11-27 · Partly supersedes [ADR 0020](0020-gateway-deploys-without-downtime.md), [ADR 0021](0021-one-bank-around-the-clock.md)

## Context

Only the gateway deployed without downtime ([ADR 0020](0020-gateway-deploys-without-downtime.md)); the rest was one
hand-deployed Helm release whose services stopped first, each minute against the error budget
([ADR 0021](0021-one-bank-around-the-clock.md)). Goal: a merge reaches the server by itself and clients do not notice:
during a replacement no transfer over 5 s, no `503`, no gateway pool timeout; a deploy that breaks this undoes itself
and says so. Limits: one 12 GB server, the cluster API only via SSH tunnel, no schema registry for Kafka messages.

## Decision

**Flux pulls a pointer; nothing pushes.** Flux (source, kustomize, helm, notification) follows the branch `deploy`:
one `release.yaml` from `infra/flux/release.sh` naming the `main` commit and six Helm releases of the chart. GitHub
holds no cluster key and vice versa; secrets come from a Secret in the cluster, never git.

**Six releases in a chain, one service at a time**: `platform` (Kafka, Postgres, monitoring), `reporting`, `ledger`,
`gateway`, `generator`, `control`, each once the one before is ready and checked, so at most one extra pod exists and
a failure names its service.
- **Only what changed**: an image tag hashes its inputs (module, `common`, Dockerfile, build files), so an unchanged
  service keeps its pods. Control, which shows the version, restarts every deploy, last.
- **Replacement**: gateway, reporting and generator surge (the generator holds a 5 s sender lease in Postgres so two
  never double the load); control stops first, outside the clients' path; the two ledger pods go one by one, with
  dynamic membership under the cooperative assignor, so only the stopping pod's partitions move, in about a second.

**The newest ready commit of `main`.** `infra/ci/move-pointer.sh` points at the newest first-parent commit after the
running one whose last end-to-end run passed `ReadyToDeploy` and that changes something deployable
(`infra/ci/changed.sh`). The running commit is the version the site reports (`infra/flux/deployed-release.sh`); no
answer leaves the pointer. Commits between are skipped; a commit pointed at before is never pointed at again, so an
operator's move back stays and a failed chain is followed by the next ready commit. The job writes only `deploy`.
Pointers are written at any minute but :19–:22, otherwise the run waits until :23 (`ANY_MINUTE=1` lifts it); it is
started by `ReadyToDeploy` on main, with runs at :05 and :12 for lost events. `ReadyToDeploy` needs CI's tests and
the end-to-end run; a pull request's CI pushes its images and its run names the tree it tested and its base's, so
main skips the scenario for the same pair (`infra/ci/tested-on-pr.sh`) and deploys the images that run tested.

**A deploy starts between :20 and :22 UTC**, after the hour's period closing (:00–:15; over 7 days every verdict came
15.0 minutes after the period's end). The window opens only when `/api/bank/periods` shows the last period closed and
every HelmRelease is at rest (no untaken spec, nothing `Reconciling`, none waiting on a predecessor unless one failed;
a rolled-back failure is at rest); otherwise the hour is skipped with the reason logged, and a job that cannot read
them fails, an alert. The operator can open it by hand ([operations](../guides/operations.md)). Outside the window the
pointer's Kustomization is suspended; a started chain runs on and should end by :55 (alert otherwise). Two CronJobs
open (a patch, as `flux resume` waits) and close (`flux suspend` at :22 and :24) it, read back the state, and have
deadlines short enough that a late job never acts after the other kind; their account may touch only that
Kustomization and read the bank's HelmReleases.

**The guarantee is checked per release; a failure rolls that release back.** Once new pods are ready, the release's
test waits 2 minutes under load and asks Prometheus about the time since that release's own upgrade started (Helm
renders the check with the release), at most those 2 minutes plus the replacement time: exactly 0 transfers over 5 s,
0 refusals, 0 pool timeouts; no answer, or an upgrade start missing or in the future, is "not checked" and fails.
- 5 s, not 3 s (decided 2026-12-06): each Kafka group rebalance while the gateway was replaced held results for about
  3 s, and up to 284 transfers over 3 s rolled the gateway back; the time-to-posting tail is the gate, and the line
  names the count and share over 3 s. The service levels keep both thresholds.
- Own window (decided 2026-12-05): a fixed window looking back 210-240 s made reporting count the Postgres restart of
  the `platform` release before it as its own and stopped the chain. A release that brings the database down itself
  fails its check.
- `platform` (Postgres, Kafka) is checked when the chart or a values file changed: from 30 s after its readiness
  (transfers held by the restart finish by then) until 2 minutes after, the same three counts at 0, so the bank came
  back; its line names when Postgres started.
- Only changed services are checked; `platform` and all services when the chart or the server's values file changed.
- Exempt as in the service levels ([SLO guide](../guides/slo.md)), passing as "not checked": a page crash until 60 s
  after it, load above 1300 TPS until 30 s after it.
- A release not ready within 10 minutes or failing its test is rolled back by Flux and stops the chain (on k3d a crash
  of both ledger pods during the gateway's check rolled back only the gateway). The next merged pull request, the fix
  or a revert, deploys by itself. Flux also restores chart fields changed by hand.

**Outcome by mail** via Alertmanager: `deploy <commit>: OK`, `FAILED at <service>`, `ROLLED BACK at <service>`, plus
alerts (chain running at :55, node MemAvailable < 300 MiB, container above 90 % of its limit, expiring certificate).

**A stalled release waits for a hand.** A node restart mid-upgrade left the gateway `Stalled`
(`MissingRollbackTarget`); the operator goes forward (forced reconcile) or back (pointer), as helm-controller refuses
`helm rollback`. kube-state-metrics exposes release conditions, and it is mailed as `NEEDS A HAND NOW`.

**Memory.** Flux controllers get 1.25 × their k3d peak (kustomize 96 MiB, helm 68, source 64, notification 56),
Alertmanager and kube-state-metrics 64 MiB each; the generator went from 1280 to 1080 MiB.

## Known trade-offs

- **Limits exceed the server during the gateway swap**: about 0.3 GB above the node before the OS, about 0.7 GB since
  Postgres got 384 MiB more on 2026-12-05 ([the sum](../guides/operations.md#memory)). Watched by the memory alerts;
  the first alert or OOM kill means finding memory or a bigger server.
- **The check counts refusals, not every lost answer**: on k3d failed connections came only with node restarts or
  test crashes. Revisit on the server.
- **The platform's check does not judge its restart**: replacing Kafka or Postgres still stops the bank for seconds
  (error budget, decided 2026-11-30); a chart change makes the chain about 2 minutes longer.
- `increase()` misses a refusal before a new pod's first scrape; a new metric must ship a commit before the check reads
  it; the load gauge has no samples while control restarts.
- Secret changes are not checked; drift is corrected hourly; a hand-added field the chart does not set stays.
- The order rests on the clock: a chain past :55 keeps the next window closed; a pointer waits up to an hour.
- **A pointer written during a chain checks more than it changes**: a chance spike (a transfer over 5 s) can roll back
  an unchanged service. Comparing with the last pointer instead is planned.
- One node, no canary: a new version takes all traffic at once.

## Considered

- **An orchestrator of our own**: built first; its reviews found about 124 defects, mostly in rare shell paths.
  Dropped for the standard tool; its check queries were kept.
- **Argo CD with Argo Rollouts**: 348 MiB in 8 pods plus 0.4–0.5 GiB in k3s on k3d, against 127 MiB and 63 MiB for
  Flux with Flagger: no room.
- **Flagger**: without a mesh or ingress before the gateway its canary gets no traffic share, and it runs up to three
  gateway pods. Revisit with a mesh, an ingress or a second node.
- **One Helm release under Flux**: every changed JVM starts at once; a rollback takes all back.
- **Every `main` commit in order**: built and replaced; field rules and the end-to-end test keep contract order, and a
  queue of merges took as many hours.
- **Flux commit status and `repository_dispatch`**: built and dropped; needs a GitHub write token in the cluster and
  adds failure modes. Revisit if the minutes hold deploys back too long.
- **No pointer written within :20–:55**: dropped, as GitHub ran the :05 and :12 schedules late or not at all.
- **GitHub merge queue** to test each merge once: offered to organizations' repositories only, and this one is a
  personal account's. Revisit when the repository moves to an organization.
- **Kargo**: not measured; the queue is one tested script. Revisit if it starts to fail.
- **Blue/green**: twice the bank's memory. **Pushing from CI**: a key outside the server or a runner on its node.
- **GitHub as Flux's source in the end-to-end test**: a PR's merge commit is on no branch, so a bare repository is
  served via `git http-backend` (`infra/k3d/git-http.py`). Revisit if Flux reads a local repository or `git://`.
- **Delaying the failure mail instead of kube-state-metrics**: cannot tell stalled from slow.
- **Kafka's CLI to leave static membership**: Kafka 4.2.1 has none; a one-off class did it
  (see the git history of [operations](../guides/operations.md#moving-the-server-to-flux)).

## Consequences

- A merge needs no hand, and several merges an hour deploy as one; contract changes keep the field rules, since a
  deploy may skip commits.
- A chain took 13–19 minutes on k3d with every service checked, about 7 with two, 2–3 with none.
- The server moves to Flux once, by hand (rehearsed on k3d: every pod kept, the hour `BALANCED`).
- The other services no longer stop on a deploy (ADR 0020, ADR 0021).
- Production would add several nodes, a canary with a traffic share and a schema registry.
