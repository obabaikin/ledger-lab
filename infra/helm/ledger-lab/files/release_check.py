#!/usr/bin/env python3
"""The release check after an upgrade: did a service's new version keep the guarantee under load once its old pods
were gone, with no refusal while they were replaced; or, after the platform's (Postgres, Kafka), from shortly after the
platform was ready until it settled, so the bank came back. Asks Prometheus only; prints one line and exits 0 (kept, or
not checked because of chaos or of a load above the promised one) or 1 (broken, or not checked)."""

import json
import math
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import namedtuple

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
# Stopping an old pod costs time a new version is not to blame for; a refusal costs a client its transfer either way.
JUDGED_AFTER_REPLACEMENT = (over_name(GATE_BUCKET),)

# kube-state-metrics keeps a pod's series from its creation until the object is gone, terminating included; a pod
# replaced under the same name (a StatefulSet's) has a new uid.
SERVICE_PODS = 'kube_pod_labels{{job="kube-state-metrics", label_app_kubernetes_io_name="{service}"}}'
TERMINATING = ' and on (uid) kube_pod_deletion_timestamp{job="kube-state-metrics"}'
REPLACED = "replaced"
NO_OLD_POD = "no old pod"
NOT_OVER = "not over"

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


def query_result(fetch, prometheus_url, promql, at):
    """The answer's series, or NotChecked naming why there are none."""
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
    return result


def query_value(fetch, prometheus_url, promql, at, empty_is_none=False):
    """The single number a sum() query returns, or NotChecked naming why there is none; None for an empty answer when
    empty_is_none."""
    result = query_result(fetch, prometheus_url, promql, at)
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


Judged = namedtuple("Judged", "at window words ready catch_up limit")


def judged_window(env, upgrade_started, settle, sleep, clock):
    """Waits the settle time; returns the time of the queries, the window's seconds before it, its words on the line,
    when the check started, the catch-up and, for a service, the latest start of its window after the replacement."""
    since = env.get("JUDGED_SINCE")
    if since not in (SINCE_UPGRADE, SINCE_READY):
        raise NotChecked(f"JUDGED_SINCE is neither {SINCE_UPGRADE} nor {SINCE_READY}: {since}")
    rollout = whole_seconds(env, "ROLLOUT_SECONDS") if since == SINCE_UPGRADE else None
    catch_up = whole_seconds(env, "CATCH_UP_SECONDS")
    ready = clock()
    sleep(settle)
    at = clock()
    if since == SINCE_UPGRADE:
        if upgrade_started > at:
            raise NotChecked(f"UPGRADE_STARTED_AT {upgrade_started} is after the check's time {at:.0f}")
        # A rollout slower than its rolloutSeconds is judged over its last seconds, as long as a rollout may take.
        window = max(1, min(rollout + settle, math.ceil(at - upgrade_started)))
        return Judged(at, window, f"in the last {window} s", ready, catch_up, upgrade_started + rollout + settle)
    # Transfers that waited out the restart record their latency or time out once it is back.
    window = max(1, math.ceil(at - ready - catch_up))
    return Judged(at, window, f"in the last {window} s, from {catch_up} s after it was ready", ready, catch_up, None)


def pod_uids(result, promql):
    try:
        return {series["metric"]["uid"] for series in result}
    except (KeyError, TypeError) as e:
        raise NotChecked(f"malformed answer for {promql}") from e


def replacement(fetch, prometheus_url, service, judged):
    """(REPLACED and when the last old pod was last seen) or (NO_OLD_POD or NOT_OVER, None): an old pod is one seen in
    the window that is gone by the check or still terminating at it."""
    pods = SERVICE_PODS.format(service=service)
    live = pod_uids(query_result(fetch, prometheus_url, pods, judged.at), pods)
    if not live:
        raise NotChecked(f"no pod of {service} in {pods}")
    if pod_uids(query_result(fetch, prometheus_url, pods + TERMINATING, judged.at), pods + TERMINATING):
        return NOT_OVER, None
    seen = f"{pods}[{judged.window}s]"
    try:
        last_seen = {series["metric"]["uid"]: max(float(sample[0]) for sample in series["values"])
                     for series in query_result(fetch, prometheus_url, seen, judged.at)}
    except (KeyError, IndexError, TypeError, ValueError) as e:
        raise NotChecked(f"malformed answer for {seen}") from e
    gone = [last for uid, last in last_seen.items() if uid not in live]
    return (REPLACED, max(gone)) if gone else (NO_OLD_POD, None)


def after_replacement_window(fetch, prometheus_url, service, judged):
    """The seconds after the replacement and the catch-up, never starting later than the limit, and their words."""
    state, gone_at = replacement(fetch, prometheus_url, service, judged)
    if state == REPLACED:
        start = gone_at + judged.catch_up
    elif state == NO_OLD_POD:
        start = judged.ready + judged.catch_up
    else:
        start = judged.limit
    limited = start >= judged.limit
    window = max(1, min(judged.window, math.ceil(judged.at - min(start, judged.limit))))
    if state == NOT_OVER:
        return window, f"in the last {window} s, from the rollout and settle limit: an old pod is still terminating"
    if limited:
        return window, f"in the last {window} s, from the rollout and settle limit"
    if state == NO_OLD_POD:
        return window, f"in the last {window} s, from {judged.catch_up} s after it was ready: no old pod"
    return window, f"in the last {window} s after the replacement"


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
        judged = judged_window(env, upgrade_started, settle, sleep, clock)
        at, window, words = judged.at, judged.window, judged.words
        # A press shortly before the window still slows transfers inside it.
        chaos_window = window + aftermath
        if query_value(fetch, prometheus_url, chaos_query(chaos_window), at) > 0:
            return f"{service}: {LABEL_CHAOS}: chaos was started from the page in the last {chaos_window} s", EXIT_KEPT
        if query_value(fetch, prometheus_url, load_query(window), at) > 0:
            return (f"{service}: {LABEL_LOAD}: a load above the promised one was raised from the page in the last"
                    f" {window} s"), EXIT_KEPT
        query_value(fetch, prometheus_url, load_known_query(window), at)
        platform = env.get("JUDGED_SINCE") == SINCE_READY
        after, after_words = (None, None) if platform else after_replacement_window(fetch, prometheus_url, service,
                                                                                     judged)
        counts = []
        for name, template, allowed in GUARANTEES:
            seconds = after if name in JUDGED_AFTER_REPLACEMENT and not platform else window
            count = round(query_value(fetch, prometheus_url, template.format(r=seconds), at))
            counts.append((name, count, count > allowed))
        measured = measured_words(fetch, prometheus_url, window, at)
        if platform:
            note = database_start_note(fetch, prometheus_url, at, upgrade_started)
    except NotChecked as e:
        return f"{service}: {LABEL_NOT_CHECKED}: {e}", EXIT_FAILED
    broken = [f"{name} {count}" for name, count, over in counts if over]
    verdict, code = ("broken", EXIT_FAILED) if broken else ("kept", EXIT_KEPT)
    if platform:
        named = f": {', '.join(broken)}" if broken else ""
        return f"{service}: guarantee {verdict} {words}{named}{measured}{note}", code
    after_counts = ", ".join(f"{name} {count}" for name, count, _ in counts if name in JUDGED_AFTER_REPLACEMENT)
    other_counts = ", ".join(f"{name} {count}" for name, count, _ in counts if name not in JUDGED_AFTER_REPLACEMENT)
    return f"{service}: guarantee {verdict}: {after_counts} {after_words}; {other_counts} {words}{measured}", code


def main():
    line, code = check(os.environ)
    print(line, flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main())
