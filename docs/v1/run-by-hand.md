# A run by hand

What control does for a run, against the services' internal APIs. Start the services as in the
[README](README.md#running-locally).

```bash
RUN=$(uuidgen)
curl -s -X POST localhost:8080/internal/runs/$RUN/accounts -H 'content-type: application/json' \
  -d '{"accountCount":100,"openingBalanceCents":1000000,"blockedAccounts":2,"dailyLimitCents":5000000}'
curl -s -X POST localhost:8082/internal/simulations -H 'content-type: application/json' \
  -d "{\"runId\":\"$RUN\",\"tps\":200,\"durationSeconds\":10,\"accountCount\":100,\"blockedAccounts\":2}"
curl -s localhost:8082/internal/simulations/$RUN         # what the clients were told
curl -s localhost:8081/internal/runs/$RUN/summary        # what the gateway accepted, published, posted
curl -s localhost:8080/internal/runs/$RUN/reconciliation # the ledger's own checks
curl -s -X POST localhost:8081/internal/runs/$RUN/close  # once the generator has ended
curl -s localhost:8082/internal/simulations/$RUN/reconciliation # the clients' journal against the statement
```

The client-facing API is published as OpenAPI ([`gateway/openapi.json`](../../gateway/openapi.json)); the generator
knows the bank only through it ([ADR 0011](../adr/0011-contract-boundaries.md)). How a client reads the answer
([ADR 0006](../adr/0006-gateway-idempotency-outbox-and-waiting.md)): 200 is final (`POSTED` or `REJECTED`), 202 not
final yet, 409 the period is closed, another 4xx is never retried, and a 5xx or no answer is **unknown**, retried with
the same `transferId`. Unknown is never reported as failed, which would invite a second payment; the statement of a
closed period settles it: listed means accepted, absent means never accepted
([ADR 0009](../adr/0009-closing-a-period-and-the-statement.md)).
