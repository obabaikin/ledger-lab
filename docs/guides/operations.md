# Operations

Docker Compose on the host: [README](../../README.md#running-locally).

## Running in local Kubernetes

Needs JDK 25, Docker, k3d 5.9.0, kubectl 1.36.4, Helm 4.3.0. Control on `localhost:8083`.

```bash
infra/k3d/up.sh     # cluster, images, chart from the working tree; --set periodMinutes=10 for short periods
infra/k3d/down.sh   # deletes the cluster and its volumes
```

## Running on a server

```bash
infra/terraform/tf.sh plan|apply                      # firewall and DNS only; the server is ordered by hand
SERVER=<ip> infra/server/bootstrap.sh                 # hardening and k3s
infra/server/tunnel-open.sh                           # kubectl through the tunnel; tunnel-close.sh ends it
infra/server/deploy.sh <release tag>                  # fresh install only
git tag -a vX.Y.Z <sha> && git push origin vX.Y.Z     # a release tag, after the merge's CI run
infra/server/maintenance.sh add|list|cancel           # maintenance windows, declare 3 h ahead (SLO)
```

### Moving from runs to one bank

Done: a fresh install, see [ADR 0021](../adr/0021-one-bank-around-the-clock.md) and this file's git history.

## Deploys through Flux

CI moves the branch `deploy` to the newest ready commit of `main`; Flux applies it at :20-:22 UTC
([ADR 0024](../adr/0024-deploys-without-a-maintenance-window.md)).

```bash
infra/flux/install.sh https://github.com/<owner>/<repository>   # FLUX_INSTALL_TIMEOUT=15m on a slow network
infra/server/flux-values.sh | kubectl -n ledger-lab apply -f -  # the Secret ledger-lab-values, before the first pointer
```

**Move the pointer by hand** (first pointer, after a rollback, to go back; not within :19-:22):

```bash
version=$(curl -s https://<domain>/api/site | jq -r .version)
infra/flux/deployed-release.sh "$version" origin/deploy > <deployed.yaml>
PREVIOUS_RELEASE=<deployed.yaml> infra/flux/release.sh <commit> https://github.com/<owner>/<repository> \
  infra/server/values.yaml > release.yaml   # commit on top of deploy, push without force
```

**Hold deploys** (`false` resumes; a started chain runs on):

```bash
kubectl -n flux-system patch kustomization deploy --type merge -p '{"spec":{"suspend":true}}'
kubectl -n flux-system patch cronjob deploy-window-open -p '{"spec":{"suspend":true}}'
```

**Open the window by hand** (only within :20-:22; the job at :22 pauses it again):
`kubectl -n flux-system patch kustomization deploy --type merge -p '{"spec":{"suspend":false}}'`.

**When a deploy stops** (`ROLLED BACK`: move the pointer forward or back; `NEEDS A HAND NOW`: retry, never
`helm rollback`):

```bash
kubectl -n ledger-lab logs job/release-check-<release>   # why the check failed
at=$(date +%s); kubectl -n ledger-lab annotate --overwrite helmrelease <service> \
  reconcile.fluxcd.io/requestedAt=$at reconcile.fluxcd.io/forceAt=$at   # retry a stalled release
kubectl -n flux-system logs job/<deploy-window-open-...>   # DeployWindowJobFailed: the window stayed closed
```

Other mails: `ROLLBACK FAILED` (act as for `NEEDS A HAND NOW`), `DeployMetricMissing`/`DeployStateMissing` (Flux's
metrics or kube-state-metrics are gone: deploys are not watched). The Secret `ledger-lab-values` holds the server's
values with passwords; `flux-values.sh` refuses `change-me` or a missing `db-passwords`.

**A migration that locks a table** ([ADR 0026](../adr/0026-idempotency-keys-in-a-hash-index.md)) is applied before
the merge, in a declared maintenance window; the running gateway serves on the new schema:

```bash
infra/server/maintenance.sh add <from> <to>   # 3 h ahead
infra/server/gateway-migrate.sh <commit>      # in the window: stops the generator, migrates, starts the generator
```

Then merge; Flux deploys under load as usual, and the new gateway's Flyway finds the schema up to date. The script
refuses outside a window, starts the generator again when Flyway fails, and prints Flyway's log. It suspends Flux's
generator release while it runs; if the script was killed, resume it:
`kubectl -n ledger-lab patch helmreleases.helm.toolkit.fluxcd.io generator --type merge -p '{"spec":{"suspend":false}}'`.

**In k3d:** `infra/k3d/flux.sh [<commit>] [<values file>...]`; end-to-end: `infra/e2e/scenario.py run --base <commit>`;
the server scripts with `SERVER_KUBECONFIG="$(k3d kubeconfig write ledger-lab)"`.

### Memory

Limits in MiB during the gateway's swap:

| | MiB |
|---|---|
| The chart's pods: services 5,208, Kafka 1,268, Postgres 1,858, Prometheus 462, Alertmanager 64, three exporters 64 each | 9,052 |
| The second gateway pod | 1,768 |
| Flux's four controllers | 284 |
| Traefik 256, cert-manager 320 | 576 |
| CoreDNS, k3s's own limit | 170 |
| The gateway's release check | 64 |
| k3s and containerd, measured | 1,340 |
| Together, against the node's 11,406 | 13,254 |

The limits exceed the node by 1,848 MiB; `NodeMemoryLow` and `ContainerMemoryNearLimit` watch it.

k3s system pods, measured peak ([results](../results/2026-10-23-server-baseline.md)): CoreDNS 63 MiB, metrics-server
71 MiB, the three with local-path under 200 MiB.

### Moving the server to Flux

Done on 2026-11-29; see [ADR 0024](../adr/0024-deploys-without-a-maintenance-window.md) and this file's git history.

## Invites

### Mailed invites

`~/.config/ledger-lab/server.env` (besides `SERVER`, `DOMAIN`), required by `deploy.sh` and `flux-values.sh`:

```sh
TURNSTILE_SITE_KEY=<site key> TURNSTILE_SECRET=<secret key>
MAILJET_API_KEY=<API key> MAILJET_API_SECRET=<secret key>
OPERATOR_NAME='<name>' OPERATOR_ADDRESS='<postal address>' OPERATOR_EMAIL=<contact address>
DEPLOY_MAIL_TO=<address>
```

Without the keys (k3d) the link is in `control.invite_mails`.

### By hand

```sql
INSERT INTO control.invite_tokens (token, expires_at) VALUES ('<random token>', now() + interval '30 days');
```

## Working on the page

```bash
cd control/page && npm ci && npm run types && npm run dev   # Vite on localhost:5173, /api proxied to localhost:8083
```
