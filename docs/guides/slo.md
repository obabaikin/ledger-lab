# Service level objectives

An SLI is a measured share of good events; an SLO is its objective over a UTC calendar month; the error budget
is 1 − SLO, the share the SLO leaves for failures.

The bank promises three things. The page shows the SLIs of the first two with their SLOs and error budgets; the third is
the verdict of every period.

| Objective | SLI (what is measured) | SLO (over a calendar month) |
|---|---|---|
| Availability | share of the clients' requests that got an answer | 99.9 % |
| Posted within 3 s | share of transfers from acceptance to result within 3 s | 99.9 % |
| Posted within 5 s | share of transfers from acceptance to result within 5 s | 99.95 % |
| Correctness | share of periods that reconcile `BALANCED` | 100 % |

Each budget grows with the load. The availability budget is the failed requests it allows: 0.1 % of the requests,
rounded down. The budget of a time to posting SLO is the transfers it allows over the threshold: 0.1 % of the
transfers for 3 s, 0.05 % for 5 s ([ADR 0028](../adr/0028-posting-targets-from-measured-months.md)).

- **A month that is over** has the budget of what it judged; the page shows how much of it was used.
- **The month under way** has the budget of the volume forecast for all of it: `judged before today × whole month / time
  counted before today`. It changes once a day, at 00:00 UTC. The page shows how much is left. Only the volume is
  forecast: the shares and the failures are as counted. Before a midnight with 24 h counted the forecast is of the month
  before, `its judged × whole month / its time counted`, as the load of a night alone is too low. There is none if that
  month has less than 24 h counted or nothing judged.
- **A month counted from a later day** (the bank's first) starts on that day, for its budget and its forecast.
- The page shows any of the last 12 months ([ADR 0027](../adr/0027-service-levels-by-calendar-month.md)).

## Availability

SLI: share of the judged requests that got an answer. SLO: 99.9 %.

- The generator plays the bank's clients and counts their requests and answers by minute; control keeps the minutes
  and judges them. The unit is a request, an attempt: a retry is a request of its own minute.
- An answer is `2xx` or `4xx`. A failure is a `503 busy`, a `503` from an instance shutting down, another server error,
  a timeout and a failed connection. A `503 busy` tells the client to retry later, but the client did not get what it
  asked for: it is a failure, and the same answer fails a deploy's check
  ([ADR 0024](../adr/0024-deploys-without-a-maintenance-window.md)).
- Over the judged requests of the month the share is `(judged − failed) / judged`. Exactly 99.90 % meets the SLO.
  Without a judged request in the month the page says "not measured", not 100 %.
- The page also shows the share of requests refused as busy.
- An hour summed up before the version that counts requests is counted from its own sums, whole, by the same rules
  as a minute: planned if a minute of it was planned, else outside if a minute of it was outside, else judged, with
  its errors and busy refusals failed. In a month counted from a later day the page says since when.
- Why shares of requests, not minutes: the first rule counted a minute bad when fewer than 99 % of its requests got an
  answer. A pause of 2 s made a minute bad, and the same pause across :59 and :00 made two; a budget of 43 bad minutes
  said nothing about how many clients were refused. A threshold in time also hides a partial failure: 0.5 % of
  requests failing for a whole day leaves every minute good. A share of requests weighs every request once, as the
  time to posting weighs every transfer ([ADR 0025](../adr/0025-availability-as-a-share-of-requests.md)).

## Time to posting

SLI: share of judged transfers posted within 3 s, and within 5 s. SLO: 99.9 % within 3 s, 99.95 % within 5 s.

- The metric is the gateway's `gateway.transfer.latency`: from the gateway accepting a transfer to the gateway recording
  its result from the ledger, posted or rejected. Both of the gateway's replicas publish it as a histogram with a bucket
  at each threshold, 3 s and 5 s, so the transfers within a threshold are counted exactly and add up over the replicas.
- Over the judged transfers of the month: the share within 3 s is `within 3 s / judged`, the SLO 99.9 %; the share within
  5 s is `within 5 s / judged`, the SLO 99.95 %. Both share the same judged transfers. A transfer of exactly 3.0 s is
  within 3 s: the bucket `le="3.0"` includes its bound. Exactly 99.90 % meets the SLO.
- Control reads each minute's transfers and the two buckets from Prometheus 30 s after the minute ends and keeps
  trying for an hour; a minute keeps what it read first. A minute Prometheus did not answer for within the hour is not
  counted. Without a judged transfer in the month the page says "not measured", not 100 %.
- The counts start with the version that has the buckets at 3 s and 5 s: in a month counted from a later day
  the page says since when.
- Why shares of transfers, not minutes: a minute-based rule with a 1 % bound counted a minute bad for a few slow
  transfers among thousands, and its 43-minute budget said nothing about how many transfers waited. A share of
  transfers weighs every transfer once.
- Why a share within a threshold, not a p99: a summary's p99 is a moving window that cannot be read for exactly the past
  minute, nor added up over replicas. Three ways of reading it gave 5.5, 5.6 and 12.9 % bad minutes for the same six
  hours ([p99 analysis](../results/2026-11-14-p99-analysis.md)).
- The thresholds and SLOs are one setting of the chart, `slo.posting`, read by both the gateway and control.

## Correctness

SLI: share of periods that reconcile `BALANCED`. SLO: 100 %, no budget — one period that does not reconcile breaks it.

Every period's verdict is `BALANCED`: the ledger's books, the bank's events and the clients' journal agree. This holds
during crashes and loads above the limits too. It has no budget: one period that does not reconcile breaks it.

## What does not use the budget

Both objectives leave out the same minutes, by the rules below, and take out everything of such a minute: every
request for availability, the answered ones too, and every transfer for the time to posting, the fast ones too. The
page shows how many requests and transfers were left out, planned and outside the bounds.

The minutes left out:

- **Announced maintenance.** A minute in a window declared at least 3 hours before its start is planned.
- **Outside the bounds.** A minute is outside the bounds if it meets
  - a crash set off from the page, from the crash to 60 s after it, or
  - a load raised above 1300 transfers per second, from its start to 30 s after its end.

  Loads up to 1300 per second are promised and judged. Above that, visitors test the bank past its limits: refusals and
  slow transfers may come, but the books must still balance.
- **Unless the bank falls over.** If a service restarts in place during such an event, beyond what the event itself
  explains, every minute of the event is judged. A restart in place is a process of one of the project's services (the
  bank, the generator, control) starting again under the same pod: killed for its memory, crashed, or failing its
  liveness probe. A pod's first start is a new pod, not a restart.
  - A crash from the page stops the JVM of each ledger pod, and Kubernetes starts it again in the same pod. Control
    records which pods it crashed, so each of them may start once. A second start of a crashed pod, or a start of any
    other pod, makes the crash judged.
  - A load above the limit explains no restart: any restart makes it judged.
  - Starts count from the event's start to 60 s after its end, as a JVM comes up some tens of seconds after it went down.
  - Control has no access to Kubernetes. It reads each pod's `process_start_time_seconds` from Prometheus in windows of
    2 s, shorter than a JVM takes to start, and keeps every value once: the value is the start itself, so each start is
    counted once however the scrapes fall.
- A minute that is both in a maintenance window and outside the bounds counts as planned.
- Deploys and the bank's own failures are judged. A deploy is also checked on its own, per service and against a
  stricter rule: no transfer over 5 s, no `503` and no pool timeout while a service is replaced, or the service is
  rolled back ([ADR 0024](../adr/0024-deploys-without-a-maintenance-window.md)). That check leaves out the same crashes
  and loads, without the rule on restarts: a rollout restarts instances itself.

## Known limits

- A process that dies before Prometheus first scrapes it leaves no start time and is not counted. The pod is then down
  again, so its next start, or the failed requests after the event, are still judged.
- A crash from the page during a load above the limit makes the load judged: its pods' starts are explained for the
  crash's window, not for the load's. Such minutes are judged: the error is on the strict side.
- During a deploy that adds a bucket, an old gateway replica publishes the histogram without it. Control counts a
  minute's transfers only on the replicas that publish both buckets, so the old replica's transfers are left out of
  both the judged transfers and those within the thresholds, rather than read as slow.
- A deploy of the ledger moves a stopping instance's partitions to the other one in about a second (measured on k3d):
  the instance leaves its Kafka group, and only its own partitions move
  ([ADR 0024](../adr/0024-deploys-without-a-maintenance-window.md)). A crashed instance does not leave the group: its
  partitions are given out again once Kafka's session timeout of 10 s notices it, so the transfers of those seconds can
  take over 3 s; a crash from the page is left out of the budgets.
- One node. In production a crashed pod would sit inside the objectives, with replicas across zones absorbing it. Here
  a crash stops the whole ledger for a while, so the crash button is left out of the budgets, and correctness under it
  is an objective of its own.
- A retry after a failure is a request of its own: one refused transfer retried twice weighs three failures, if all
  three fail. The clients retry with a backoff, after a `503 busy` no sooner than its `Retry-After`, so a retry is
  what a client would meet, and a bank that refuses for longer fails more requests.
- A maintenance window declared in time takes its requests out of the budget. Google's SRE practice counts planned
  downtime against the budget too; here a window is rare and announced to every visitor on the page.

## Where it is in the code

- The gateway's histogram: `gateway/src/main/java/com/ledgerlab/gateway/service/TransferLatency.java`.
- Reading the minutes and the pods' starts from Prometheus:
  `control/src/main/java/com/ledgerlab/control/availability/PostingCollector.java`; the queries, the transfers counted
  only on replicas with both buckets: `control/src/main/java/com/ledgerlab/control/metrics/BankMetrics.java`.
- Counting the clients' requests by minute:
  `generator/src/main/java/com/ledgerlab/generator/load/ResponseMinutes.java`.
- Judging the minutes, their requests and their transfers, both objectives in one query:
  `control/src/main/java/com/ledgerlab/control/availability/AvailabilityRepository.java`.
- The shares and the budgets used: `control/src/main/java/com/ledgerlab/control/availability/Availability.java`.
- The check of a deploy: `infra/helm/ledger-lab/files/release_check.py`; what tells it of a load above the promised
  rate: `control/src/main/java/com/ledgerlab/control/load/LoadAbovePromise.java`.
