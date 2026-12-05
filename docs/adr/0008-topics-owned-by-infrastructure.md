# ADR 0008: Kafka topics are owned by infrastructure

Status: accepted · Date: 2026-10-09 · Updated: 2026-10-09

**Context.** Services declared their topics as `NewTopic` beans: a consumer starting first got a
one-partition auto-created topic or failing listeners, and `KafkaAdmin` adds partitions on request,
so a config typo would silently move keys and break per-account ordering.

**Decision.** `infra/kafka/create-topics.sh --if-not-exists` (`kafka-init` in Compose, a Helm Job
on Kubernetes, consumers waiting in an init container) alone owns partition counts and replication;
an existing topic with another layout fails it. The chart's `kafka.partitions` also goes to control,
which starts runs only once the ledger holds that many ([ADR 0012](0012-invites-quota-and-the-run-queue.md)).
Retention is 12 hours, below control's 24 hours before cleaning a run, so a group rereading from the
start never brings a cleaned run's rows back. Auto-creation is off, services fail on a missing topic
(`missing-topics-fatal`), and integration tests create their own topics.

**Consequences.** Start order no longer matters. Changing a partition count moves keys, so it is a
deliberate infrastructure change. One more local step, run by `docker compose up`.
