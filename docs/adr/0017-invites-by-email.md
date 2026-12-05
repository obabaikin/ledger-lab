# ADR 0017: Invites by email

Status: accepted · Date: 2026-10-25

## Context

With hand-made invites only (ADR 0012) a visitor could not try the bank alone. Anyone should get a
link within a minute, while a bot must neither mail addresses of its choice from the site's domain
nor learn which addresses the site knows.

## Decision

- **A request, not an account.** `POST /api/invite-requests` mails `/?ref=<token>`; no sign-up,
  password or cookie. Only the address's shape is checked (else `400`).
- **The same answer for any address**: `202`; only the global limit answers `429 daily-limit`.
- **Limits over a sliding 24 hours, in mails**: 3 links per address, then one notice of when the
  oldest leaves the window, then nothing; 50 mails in all. Refused requests are not recorded, so they
  cannot move the window. Checks and writes share one advisory lock.
- **The same link while it works**, extended to 7 days from the request, with no new quota. **The
  visit confirms the address** (ADR 0012).
- **An outbox, at least once**: a scheduled sender claims mails with `FOR UPDATE SKIP LOCKED` and
  sends via Mailjet's HTTP API, retrying errors and `429` up to 5 times. Tracking is off per mail, or
  the token would pass the provider's redirect.
- **Turnstile in front**, checked before anything is recorded (`403 verification-failed`, `503 busy`).
  **Retention**: 30 days after the address's last use; logs never name address or token.
- **Deletion by the mailed link** `/delete?ref=<token>`, by `POST /api/address-deletions` on a button
  press (`202` with the time, or `404 unknown-link`); it happens 24 hours later, so the address's
  mails keep counting toward its limit.

## Considered and rejected

- **"Unknown address" or a distinct over-limit answer**: tells a bot which addresses exist.
- **A confirmation mail first**: the visit already proves the address. **SMTP**: an HTTP API on 443
  needs no mail port and answers each send. **A calendar day for limits**: fresh at midnight.
- **Limits without Turnstile**: a bot could spend the daily limit on others' addresses. **A provider
  without per-mail tracking off**: the token would pass its redirect.
- **A form to delete any address**: needs Turnstile and an uncertain mail. **Deleting at once**:
  resets the limit. **Deleting on `GET`**: mail scanners open links.

## Consequences

A visitor gets a link without the author; a sender crash may duplicate a mail. The daily limit is
shared: once a bot spends it, real visitors wait too. After deletion the address is new, and once
may get up to twice its limit in one window.
