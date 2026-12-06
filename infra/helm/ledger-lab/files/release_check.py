#!/usr/bin/env python3
"""The release check after an upgrade: did the guarantee hold under load while a service's new version rolled out and
settled, or, after the platform's (Postgres, Kafka), from shortly after the platform was ready until it settled, so the
bank came back. Asks Prometheus only; prints one line and exits 0 (kept, or not checked because of chaos or of a load
above the promised one) or 1 (broken, or not checked)."""

import json
import math
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

EXIT_KEPT = 0
EXIT_FAILED = 1

DEFAULT_SETTLE_SECONDS = 120

# A service's window starts at its own upgrade, so an outage an earlier release left is not counted against it; the
# platform's starts once it is ready, as its database restart is planned and only a bank that stays down fails it.
SINCE_UPGRADE = "upgrade"
SINCE_READY = "ready"

PROMETHEUS_TIMEOUT_SECONDS = 10
QUERY_PATH = "/api/v1/query"

GATE_BUCKET = "5.0"
MEASURED_BUCKET = "3.0"
ALL_BUCKET = "+Inf"
ALL_TRANSFERS = 'sum(increase(gateway_transfer_latency_seconds_bucket{{le="' + ALL_BUCKET + '"}}[{r}s]))'


def over_name(bucket):
    return f">{float(bucket):g}s"


def over_query(bucket):
    return ALL_TRANSFERS + ' - sum(increase(gateway_transfer_latency_seconds_bucket{{le="' + bucket + '"}}[{r}s]))'


REFUSED = 'sum(increase(gateway_transfers_total{{outcome="refused"}}[{r}s]))'
# A stopping gateway's 503 counts against availability (docs/guides/slo.md) after its last scrape: read the client's.
REFUSED_AS_STOPPING = 'sum(increase(generator_responses_total{{job="generator", kind="stopping"}}[{r}s]))'

# Every series is registered at start, so an empty answer means not scraped, never zero.
GUARANTEES = (
    (over_name(GATE_BUCKET), over_query(GATE_BUCKET), 0),
    ("503", REFUSED + " + " + REFUSED_AS_STOPPING, 0),
    ("pool timeouts", 'sum(increase(hikaricp_connections_timeout_total{{job="gateway"}}[{r}s]))', 0),
)
CHAOS_SERIES = 'control_chaos_events_total{job="control"}'
# NaN while control cannot read its pulses.
LOAD_SERIES = 'control_load_above_promise{job="control"}'

# Named on the platform's line only; it judges nothing, so an empty answer just means it is not scraped.
DATABASE_START_SERIES = 'pg_postmaster_start_time_seconds{job="postgres-exporter"}'
DATABASE_START_QUERY = f"max({DATABASE_START_SERIES})"

LABEL_CHAOS = "not checked (chaos)"
LABEL_LOAD = "not checked (load)"
LABEL_NOT_CHECKED = "not checked"
NOTE_DATABASE_START_UNKNOWN = "the database's start time is not scraped"


def measured_words(fetch, prometheus_url, window, at):
    over = round(query_value(fetch, prometheus_url, over_query(MEASURED_BUCKET).format(r=window), at))
    total = round(query_value(fetch, prometheus_url, ALL_TRANSFERS.format(r=window), at))
    share = f" ({over / total:.2%})" if total else ""
    return f"; {over_name(MEASURED_BUCKET)} {over} of {total}{share}"


def chaos_query(seconds):
    return f"sum(increase({CHAOS_SERIES}[{seconds}s]))"


def load_query(seconds):
    return f"max(max_over_time({LOAD_SERIES}[{seconds}s]))"


def load_known_query(seconds):
    """NaN when a sample of the window is NaN: max_over_time skips a NaN beside a number, sum_over_time does not."""
    return f"sum(sum_over_time({LOAD_SERIES}[{seconds}s]))"


class NotChecked(Exception):
    pass


def http_fetch(url):
    with urllib.request.urlopen(url, timeout=PROMETHEUS_TIMEOUT_SECONDS) as response:
        return response.read()


def query_value(fetch, prometheus_url, promql, at, empty_is_none=False):
    """The single number a sum() query returns, or NotChecked naming why there is none; None for an empty answer when
    empty_is_none."""
    params = urllib.parse.urlencode({"query": promql, "time": f"{at:.3f}"})
    try:
        raw = fetch(f"{prometheus_url.rstrip('/')}{QUERY_PATH}?{params}")
    except urllib.error.HTTPError as e:
        e.close()
        raise NotChecked(f"Prometheus answered HTTP {e.code}") from e
    except (urllib.error.URLError, OSError) as e:
        raise NotChecked(f"Prometheus unreachable: {e}") from e
    try:
        body = json.loads(raw)
    except ValueError as e:
        raise NotChecked("Prometheus answer is not JSON") from e
    if not isinstance(body, dict) or body.get("status") != "success":
        error = body.get("error", "no status") if isinstance(body, dict) else "no status"
        raise NotChecked(f"Prometheus status not success: {error}")
    result = (body.get("data") or {}).get("result")
    if not isinstance(result, list):
        raise NotChecked(f"malformed answer for {promql}")
    if not result and empty_is_none:
        return None
    if len(result) != 1:
        raise NotChecked(f"{len(result)} series for {promql}")
    try:
        value = float(result[0]["value"][1])
    except (KeyError, IndexError, TypeError, ValueError) as e:
        raise NotChecked(f"malformed answer for {promql}") from e
    if math.isnan(value) or math.isinf(value):
        raise NotChecked(f"no number for {promql}")
    return value


def whole_seconds(env, name, default=None):
    text = env.get(name)
    if text is None or text == "":
        if default is None:
            raise NotChecked(f"{name} is not set")
        return default
    try:
        seconds = int(text)
    except ValueError as e:
        raise NotChecked(f"{name} is not a whole number: {text}") from e
    if seconds < 0:
        raise NotChecked(f"{name} is negative: {text}")
    return seconds


def judged_window(env, upgrade_started, settle, sleep, clock):
    """Waits the settle time; returns (the time of the queries, the window's seconds before it, its words on the
    line)."""
    since = env.get("JUDGED_SINCE")
    if since == SINCE_UPGRADE:
        rollout = whole_seconds(env, "ROLLOUT_SECONDS")
        sleep(settle)
        at = clock()
        if upgrade_started > at:
            raise NotChecked(f"UPGRADE_STARTED_AT {upgrade_started} is after the check's time {at:.0f}")
        # A rollout slower than its rolloutSeconds is judged over its last seconds, as long as a rollout may take.
        window = max(1, min(rollout + settle, math.ceil(at - upgrade_started)))
        return at, window, f"in the last {window} s"
    if since == SINCE_READY:
        catch_up = whole_seconds(env, "CATCH_UP_SECONDS")
        ready = clock()
        sleep(settle)
        at = clock()
        # Transfers that waited out the restart record their latency or time out once it is back.
        window = max(1, math.ceil(at - ready - catch_up))
        return at, window, f"in the last {window} s, from {catch_up} s after it was ready"
    raise NotChecked(f"JUDGED_SINCE is neither {SINCE_UPGRADE} nor {SINCE_READY}: {since}")


def database_start_note(fetch, prometheus_url, at, upgrade_started):
    started = query_value(fetch, prometheus_url, DATABASE_START_QUERY, at, empty_is_none=True)
    if started is None:
        return f"; {NOTE_DATABASE_START_UNKNOWN}"
    if started < upgrade_started:
        return ""
    return f"; postgres started at {time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(started))}"


def check(env, fetch=http_fetch, sleep=time.sleep, clock=time.time):
    """Returns (line, exit code)."""
    service = env.get("SERVICE") or "service"
    note = ""
    try:
        prometheus_url = env.get("PROMETHEUS_URL")
        if not prometheus_url:
            raise NotChecked("PROMETHEUS_URL is not set")
        settle = whole_seconds(env, "SETTLE_SECONDS", DEFAULT_SETTLE_SECONDS)
        aftermath = whole_seconds(env, "CHAOS_AFTERMATH_SECONDS")
        upgrade_started = whole_seconds(env, "UPGRADE_STARTED_AT")
        at, window, words = judged_window(env, upgrade_started, settle, sleep, clock)
        # A press shortly before the window still slows transfers inside it.
        chaos_window = window + aftermath
        if query_value(fetch, prometheus_url, chaos_query(chaos_window), at) > 0:
            return f"{service}: {LABEL_CHAOS}: chaos was started from the page in the last {chaos_window} s", EXIT_KEPT
        if query_value(fetch, prometheus_url, load_query(window), at) > 0:
            return (f"{service}: {LABEL_LOAD}: a load above the promised one was raised from the page in the last"
                    f" {window} s"), EXIT_KEPT
        query_value(fetch, prometheus_url, load_known_query(window), at)
        broken = []
        for name, template, allowed in GUARANTEES:
            count = round(query_value(fetch, prometheus_url, template.format(r=window), at))
            if count > allowed:
                broken.append(f"{name} {count}")
        measured = measured_words(fetch, prometheus_url, window, at)
        if env.get("JUDGED_SINCE") == SINCE_READY:
            note = database_start_note(fetch, prometheus_url, at, upgrade_started)
    except NotChecked as e:
        return f"{service}: {LABEL_NOT_CHECKED}: {e}", EXIT_FAILED
    if broken:
        return f"{service}: guarantee broken {words}: {', '.join(broken)}{measured}{note}", EXIT_FAILED
    return f"{service}: guarantee kept {words}{measured}{note}", EXIT_KEPT


def main():
    line, code = check(os.environ)
    print(line, flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main())
