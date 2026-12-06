import http.server
import json
import os
import re
import socket
import sys
import threading
import time
import unittest
import urllib.parse

# The script lives in the chart: Flux builds the chart from its own directory only.
CHART_FILES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "helm", "ledger-lab", "files")
sys.path.insert(0, CHART_FILES)
# A __pycache__ beside the script would be packed into the chart.
sys.dont_write_bytecode = True

import release_check  # noqa: E402

ROLLOUT = 47
SETTLE = 120
CATCH_UP = 30
JUDGED = SETTLE - CATCH_UP
PLATFORM_WORDS = f"in the last {JUDGED} s, from {CATCH_UP} s after it was ready"
AFTERMATH = 60
CHAOS_FRAGMENT = "control_chaos_events_total"
LOAD_FRAGMENT = "control_load_above_promise"
LOAD_KNOWN_FRAGMENT = "sum_over_time(control_load_above_promise"
TRANSFERS_FRAGMENT = "gateway_transfers_total"
RESPONSES_FRAGMENT = "generator_responses_total"
DATABASE_START_FRAGMENT = "pg_postmaster_start_time_seconds"
LATENCY_FRAGMENT = "gateway_transfer_latency_seconds_bucket"
A_DAY = 86_400
ACCEPTED = 500
NOW = 1_800_000_000.0
SCRIPT = os.path.join(CHART_FILES, "release_check.py")
MEASURED = f"; >3s 0 of {ACCEPTED} (0.00%)"
EMPTY = {"status": "success", "data": {"resultType": "vector", "result": []}}
WINDOW = ROLLOUT + SETTLE
PODS_FRAGMENT = "kube_pod_labels"
TERMINATING_FRAGMENT = "kube_pod_deletion_timestamp"
# The old pod was last seen 90 s before the check, 30 s after the check started, as the new one was ready.
REPLACED_AGO = 90
AFTER = REPLACED_AGO - CATCH_UP
AFTER_WORDS = f"in the last {AFTER} s after the replacement"
OLD_POD = ("old", NOW - REPLACED_AGO, False)
NEW_POD = ("new", None, False)


def service_line(verdict, over_5=0, refused=0, pool_timeouts=0, measured=MEASURED, after_words=AFTER_WORDS,
                 window=WINDOW):
    return (f"gateway: guarantee {verdict}: >5s {over_5} {after_words}; 503 {refused}, pool timeouts {pool_timeouts}"
            f" in the last {window} s{measured}")


def vector(value):
    return {"status": "success", "data": {"resultType": "vector", "result": [{"metric": {}, "value": [NOW, str(value)]}]}}


class Prometheus:
    """Canned answers keyed by a fragment of the query. The gateway's transfers and the generator's answers are counted
    by the outcomes and the kinds the query selects, term by term of its sum, and a sum with an absent series in it is
    empty, as Prometheus would. The gateway's own count of the transfers it refused while stopping never grows: its
    pod is no longer scraped by then. Records every query sent."""

    COUNTED = object()
    LATENCIES = object()
    PODS = object()

    def __init__(self, inf=ACCEPTED, over_3=0, over_5=0, refused=0, stopping=0, pool_timeouts=0, chaos=0, load=0,
                 load_unknown=False, database_started=NOW - A_DAY, refused_at=(), slow_at=(), pods=(OLD_POD, NEW_POD),
                 absent=(), answers=None):
        self.answers = answers or {
            PODS_FRAGMENT: self.PODS,
            LATENCY_FRAGMENT: self.LATENCIES, TRANSFERS_FRAGMENT: self.COUNTED, RESPONSES_FRAGMENT: self.COUNTED,
            "hikaricp_connections_timeout_total": vector(pool_timeouts), CHAOS_FRAGMENT: vector(chaos),
            LOAD_KNOWN_FRAGMENT: vector("NaN" if load_unknown else load), LOAD_FRAGMENT: vector(load),
            DATABASE_START_FRAGMENT: vector(database_started),
        }
        self.counts = {
            TRANSFERS_FRAGMENT: ("outcome", {"accepted": ACCEPTED, "refused": refused, "stopping": 0}),
            RESPONSES_FRAGMENT: ("kind", {"accepted": ACCEPTED, "busy": refused, "stopping": stopping}),
        }
        self.refused_at = refused_at
        self.slow_at = slow_at
        self.pods = pods
        self.absent = absent
        self.buckets = {"+Inf": inf, "3.0": inf - over_3, "5.0": inf - over_5}
        self.sent = []

    def latencies(self, query):
        """The histogram's buckets, term by term of a difference of them; empty when one of them is not scraped (None).
        A transfer of slow_at, over 5 s, falls in +Inf alone, inside the query's window."""
        def bucket(term):
            le = re.search(r'le="([^"]*)"', term).group(1)
            if self.buckets[le] is None or le != "+Inf":
                return self.buckets[le]
            seconds = int(re.search(r"\[(\d+)s\]", term).group(1))
            return self.buckets[le] + sum(1 for at in self.slow_at if NOW - seconds < at <= NOW)

        first, *subtracted = (bucket(term) for term in query.split(" - "))
        if first is None or None in subtracted:
            return EMPTY
        return vector(first - sum(subtracted))

    def pod_series(self, query):
        """kube-state-metrics' pods (uid, last seen or None while there, terminating): those there at the check for
        an instant query, those with a deletion timestamp for one joined with it, every sample of the range for a
        range one."""
        if TERMINATING_FRAGMENT in query:
            chosen = [(uid, [NOW]) for uid, gone, terminating in self.pods if gone is None and terminating]
        elif "[" in query:
            seconds = int(re.search(r"\[(\d+)s\]", query).group(1))
            chosen = [(uid, [at for at in (NOW - seconds + 1, gone if gone is not None else NOW) if at > NOW - seconds])
                      for uid, gone, _ in self.pods]
            matrix = [{"metric": {"uid": uid}, "values": [[at, "1"] for at in times]} for uid, times in chosen if times]
            return {"status": "success", "data": {"resultType": "matrix", "result": matrix}}
        else:
            chosen = [(uid, [NOW]) for uid, gone, _ in self.pods if gone is None]
        result = [{"metric": {"uid": uid}, "value": [NOW, "1"]} for uid, _ in chosen]
        return {"status": "success", "data": {"resultType": "vector", "result": result}}

    def counted(self, query):
        total = 0
        for term in query.split(" + "):
            series = next(fragment for fragment in self.counts if fragment in term)
            if series in self.absent:
                return EMPTY
            label, counts = self.counts[series]
            operator, pattern = re.search(label + r'(=~|=)"([^"]*)"', term).groups()
            pattern = pattern if operator == "=~" else re.escape(pattern)
            total += sum(count for value, count in counts.items() if re.fullmatch(pattern, value))
            if series == TRANSFERS_FRAGMENT and re.fullmatch(pattern, "refused"):
                seconds = int(re.search(r"\[(\d+)s\]", term).group(1))
                total += sum(1 for at in self.refused_at if NOW - seconds < at <= NOW)
        return vector(total)

    def __call__(self, url):
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)["query"][0]
        self.sent.append(query)
        for fragment, answer in self.answers.items():
            if fragment in query:
                if answer is self.COUNTED:
                    answer = self.counted(query)
                elif answer is self.PODS:
                    answer = self.pod_series(query)
                elif answer is self.LATENCIES:
                    answer = self.latencies(query)
                return json.dumps(answer).encode()
        raise AssertionError(f"unexpected query {query}")

    def guarantee_queries(self):
        return [query for query in self.sent if not any(
            fragment in query for fragment in (CHAOS_FRAGMENT, LOAD_FRAGMENT, DATABASE_START_FRAGMENT, PODS_FRAGMENT))]


def env(**overrides):
    values = {"PROMETHEUS_URL": "http://prometheus:9090", "SERVICE": "gateway", "JUDGED_SINCE": "upgrade",
              "UPGRADE_STARTED_AT": str(int(NOW) - ROLLOUT - SETTLE), "ROLLOUT_SECONDS": str(ROLLOUT),
              "SETTLE_SECONDS": str(SETTLE), "CATCH_UP_SECONDS": str(CATCH_UP),
              "CHAOS_AFTERMATH_SECONDS": str(AFTERMATH)}
    values.update(overrides)
    return {name: value for name, value in values.items() if value is not None}


def run(prometheus, **overrides):
    """A service's check: started the moment its release was ready, it asks after the settle time, at NOW."""
    times = iter((NOW - SETTLE, NOW))
    slept = []
    line, code = release_check.check(env(**overrides), fetch=prometheus, sleep=slept.append,
                                     clock=lambda: next(times))
    return line, code, slept


PLATFORM_UPGRADE_STARTED = int(NOW) - SETTLE - 90


def run_platform(prometheus, **overrides):
    """The platform's check: started the moment the platform was ready, it asks after the settle time, at NOW."""
    times = iter((NOW - SETTLE, NOW))
    slept = []
    values = env(SERVICE="platform", JUDGED_SINCE="ready", ROLLOUT_SECONDS=None,
                 UPGRADE_STARTED_AT=str(PLATFORM_UPGRADE_STARTED), **overrides)
    line, code = release_check.check(values, fetch=prometheus, sleep=slept.append, clock=lambda: next(times))
    return line, code, slept


class GuaranteeTest(unittest.TestCase):
    def test_zeros_keep_the_guarantee(self):
        line, code, _ = run(Prometheus())
        self.assertEqual(code, release_check.EXIT_KEPT)
        self.assertIn("guarantee kept", line)

    def test_a_rollout_with_transfers_over_3s_but_none_over_5s_keeps_it_and_names_the_count_and_share_over_3s(self):
        line, code, _ = run(Prometheus(inf=118_187, over_3=285, over_5=0))
        self.assertEqual((line, code), (service_line("kept", measured="; >3s 285 of 118187 (0.24%)"),
                                        release_check.EXIT_KEPT))

    def test_a_rollout_with_a_transfer_over_5s_breaks_the_guarantee(self):
        line, code, _ = run(Prometheus(over_3=1, over_5=1))
        self.assertEqual((line, code), (service_line("broken", over_5=1, measured=f"; >3s 1 of {ACCEPTED} (0.20%)"),
                                        release_check.EXIT_FAILED))

    def test_an_empty_window_names_no_share(self):
        line, code, _ = run(Prometheus(inf=0))
        self.assertEqual((line, code), (service_line("kept", measured="; >3s 0 of 0"), release_check.EXIT_KEPT))

    def test_the_count_over_3s_is_named_beside_every_broken_guarantee(self):
        line, _, _ = run(Prometheus(over_3=7, refused=1))
        self.assertEqual(line, service_line("broken", refused=1, measured=f"; >3s 7 of {ACCEPTED} (1.40%)"))

    def test_one_refused_transfer_breaks_it_and_is_named(self):
        line, code, _ = run(Prometheus(refused=1))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("503 1", line)

    def test_one_transfer_a_stopping_gateway_refused_breaks_it_as_a_refused_one(self):
        line, code, _ = run(Prometheus(stopping=1))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("503 1", line)

    def test_a_stopping_gateways_refusals_are_counted_by_its_client_which_outlives_its_pod(self):
        prometheus = Prometheus(stopping=1)
        run(prometheus)
        refusals = [query for query in prometheus.sent if TRANSFERS_FRAGMENT in query]
        self.assertEqual(refusals, [
            f'sum(increase(gateway_transfers_total{{outcome="refused"}}[{ROLLOUT + SETTLE}s]))'
            f' + sum(increase(generator_responses_total{{job="generator", kind="stopping"}}[{ROLLOUT + SETTLE}s]))'])

    def test_no_answer_of_the_client_about_a_stopping_gateway_is_not_read_as_no_refusal(self):
        line, code, _ = run(Prometheus(absent=(RESPONSES_FRAGMENT,)))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("gateway: not checked: 0 series", line)

    def test_refusals_of_both_kinds_are_one_count(self):
        line, code, _ = run(Prometheus(refused=2, stopping=3))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("503 5", line)

    def test_accepted_transfers_are_not_refusals(self):
        line, code, _ = run(Prometheus())
        self.assertEqual((line, code), (service_line("kept"), 0))

    def test_one_pool_timeout_breaks_it_and_is_named(self):
        line, code, _ = run(Prometheus(pool_timeouts=1))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("pool timeouts 1", line)

    def test_every_broken_guarantee_is_on_the_one_line(self):
        line, code, _ = run(Prometheus(over_3=3, over_5=3, refused=2, pool_timeouts=4))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertEqual(line.count("\n"), 0)
        self.assertEqual(line, service_line("broken", over_5=3, refused=2, pool_timeouts=4,
                                            measured=f"; >3s 3 of {ACCEPTED} (0.60%)"))


class ChaosTest(unittest.TestCase):
    def test_chaos_in_the_window_is_not_checked_and_does_not_fail(self):
        line, code, _ = run(Prometheus(refused=5, chaos=1))
        self.assertEqual(code, release_check.EXIT_KEPT)
        self.assertIn("not checked (chaos)", line)

    def test_no_chaos_answer_is_not_read_as_no_chaos(self):
        empty = {"status": "success", "data": {"resultType": "vector", "result": []}}
        prometheus = Prometheus()
        prometheus.answers["control_chaos_events_total"] = empty
        line, code, _ = run(prometheus)
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("not checked", line)


class LoadAbovePromiseTest(unittest.TestCase):
    def test_a_load_above_the_promised_one_in_the_window_is_not_checked_and_does_not_fail(self):
        line, code, _ = run(Prometheus(refused=5, over_3=100, over_5=100, load=1))
        self.assertEqual(code, release_check.EXIT_KEPT)
        self.assertEqual(line, f"gateway: not checked (load): a load above the promised one was raised from the page"
                               f" in the last {ROLLOUT + SETTLE} s")

    def test_a_load_up_to_the_promised_one_is_checked(self):
        line, code, _ = run(Prometheus(refused=5, load=0))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("guarantee broken", line)
        self.assertIn("503 5", line)

    def test_no_answer_about_the_load_is_not_read_as_a_load_within_the_promise(self):
        prometheus = Prometheus()
        prometheus.answers[LOAD_FRAGMENT] = {"status": "success", "data": {"resultType": "vector", "result": []}}
        line, code, _ = run(prometheus)
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("gateway: not checked: 0 series", line)

    def test_seconds_in_which_control_could_not_read_its_pulses_are_not_read_as_a_load_within_the_promise(self):
        line, code, _ = run(Prometheus(load=0, load_unknown=True))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("gateway: not checked: no number", line)

    def test_a_load_above_the_promised_one_is_not_checked_whatever_the_seconds_control_could_not_read_held(self):
        line, code, _ = run(Prometheus(refused=5, load=1, load_unknown=True))
        self.assertEqual(code, release_check.EXIT_KEPT)
        self.assertIn("not checked (load)", line)

    def test_the_load_is_asked_of_controls_gauge_over_the_window_with_no_speed_or_aftermath_of_the_checks_own(self):
        prometheus = Prometheus()
        run(prometheus)
        asked = [query for query in prometheus.sent if LOAD_FRAGMENT in query]
        gauge = f'control_load_above_promise{{job="control"}}[{ROLLOUT + SETTLE}s]'
        self.assertEqual(asked, [f"max(max_over_time({gauge}))", f"sum(sum_over_time({gauge}))"])
        with open(SCRIPT) as source:
            text = source.read()
        for copied in ("1300", "LOAD_AFTERMATH", "GUARANTEED"):
            self.assertNotIn(copied, text)


class UpgradeWindowTest(unittest.TestCase):
    def test_a_service_is_judged_from_the_start_of_its_own_upgrade(self):
        prometheus = Prometheus()
        line, code, _ = run(prometheus, UPGRADE_STARTED_AT=str(int(NOW) - 100))
        self.assertEqual((line, code), (service_line("kept", window=100), 0))
        refusals = [query for query in prometheus.guarantee_queries() if f"{release_check.GATE_BUCKET}\"" not in query]
        self.assertEqual(len(refusals), 4)
        self.assertTrue(all("[100s]" in query for query in refusals), prometheus.sent)

    def test_a_breach_before_the_upgrade_started_is_not_counted(self):
        line, code, _ = run(Prometheus(refused_at=(NOW - 150, NOW - 101)), UPGRADE_STARTED_AT=str(int(NOW) - 100))
        self.assertEqual((line, code), (service_line("kept", window=100), 0))

    def test_a_breach_inside_the_upgrade_is_counted(self):
        line, code, _ = run(Prometheus(refused_at=(NOW - 150, NOW - 99)), UPGRADE_STARTED_AT=str(int(NOW) - 100))
        self.assertEqual((line, code), (service_line("broken", refused=1, window=100), 1))

    def test_a_new_version_that_brings_the_database_down_in_its_own_window_fails(self):
        line, code, _ = run(Prometheus(over_3=26, over_5=26, pool_timeouts=11, database_started=NOW - 60),
                            UPGRADE_STARTED_AT=str(int(NOW) - 100))
        self.assertEqual((line, code), (service_line("broken", over_5=26, pool_timeouts=11, window=100,
                                                     measured="; >3s 26 of 500 (5.20%)"), 1))

    def test_a_service_does_not_ask_for_the_database_start(self):
        prometheus = Prometheus(database_started=NOW - 60)
        run(prometheus)
        self.assertFalse([query for query in prometheus.sent if DATABASE_START_FRAGMENT in query])

    def test_an_upgrade_that_started_longer_ago_than_a_rollout_and_the_settle_time_is_judged_over_those(self):
        prometheus = Prometheus(refused_at=(NOW - ROLLOUT - SETTLE - 1,))
        line, code, _ = run(prometheus, UPGRADE_STARTED_AT=str(int(NOW) - A_DAY))
        self.assertEqual((line, code), (service_line("kept"), 0))

    def test_a_fraction_of_a_second_since_the_start_is_judged_as_a_whole_one(self):
        prometheus = Prometheus()
        times = iter((NOW - SETTLE + 0.4, NOW + 0.4))
        line, _ = release_check.check(env(UPGRADE_STARTED_AT=str(int(NOW) - 100)), fetch=prometheus,
                                      sleep=lambda _: None, clock=lambda: next(times))
        self.assertEqual(line, service_line("kept", window=101, after_words=f"in the last {AFTER + 1} s after the"
                                                                            f" replacement"))

    def test_an_upgrade_start_after_the_checks_time_is_not_checked(self):
        line, code, _ = run(Prometheus(), UPGRADE_STARTED_AT=str(int(NOW) + 5))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn(f"gateway: not checked: UPGRADE_STARTED_AT {int(NOW) + 5} is after the check's time", line)

    def test_an_upgrade_start_that_is_missing_or_no_whole_number_is_not_checked(self):
        for started, reason in ((None, "UPGRADE_STARTED_AT is not set"), ("", "UPGRADE_STARTED_AT is not set"),
                                ("soon", "UPGRADE_STARTED_AT is not a whole number: soon")):
            with self.subTest(started=started):
                prometheus = Prometheus()
                line, code, _ = run(prometheus, UPGRADE_STARTED_AT=started)
                self.assertEqual((line, code), (f"gateway: not checked: {reason}", 1))
                self.assertEqual(prometheus.sent, [])

    def test_a_check_that_does_not_say_where_its_window_starts_is_not_checked(self):
        for since in (None, "rollout"):
            with self.subTest(since=since):
                line, code, _ = run(Prometheus(), JUDGED_SINCE=since)
                self.assertEqual((line, code), (f"gateway: not checked: JUDGED_SINCE is neither upgrade nor ready:"
                                                f" {since}", 1))


class AfterReplacementTest(unittest.TestCase):
    """Over 5 s is judged from the catch-up after the last old pod of the service was gone; refusals, pool timeouts and
    the count over 3 s over the whole upgrade."""

    def test_a_slow_transfer_during_the_replacement_does_not_break_the_guarantee_when_none_is_slow_after_it(self):
        line, code, _ = run(Prometheus(slow_at=(NOW - REPLACED_AGO - 5, NOW - AFTER - 1)))
        self.assertEqual((line, code), (service_line("kept", measured=f"; >3s 2 of {ACCEPTED + 2} (0.40%)"), 0))

    def test_a_transfer_over_5s_after_the_replacement_and_the_catch_up_breaks_the_guarantee(self):
        line, code, _ = run(Prometheus(slow_at=(NOW - AFTER + 1,)))
        self.assertEqual((line, code), (service_line("broken", over_5=1, measured=f"; >3s 1 of {ACCEPTED + 1} (0.20%)"),
                                        1))

    def test_a_503_during_the_replacement_breaks_the_guarantee(self):
        line, code, _ = run(Prometheus(refused_at=(NOW - REPLACED_AGO - 5,)))
        self.assertEqual((line, code), (service_line("broken", refused=1), 1))

    def test_the_window_starts_when_no_pod_of_the_old_replicaset_is_left_terminating_ones_included(self):
        for pods, after_words in (
                ((OLD_POD, NEW_POD), AFTER_WORDS),
                ((("old-1", NOW - 110, False), ("old-2", NOW - 70, False), NEW_POD, ("new-2", None, False)),
                 f"in the last {70 - CATCH_UP} s after the replacement")):
            with self.subTest(pods=pods):
                prometheus = Prometheus(pods=pods)
                line, code, _ = run(prometheus)
                self.assertEqual((line, code), (service_line("kept", after_words=after_words), 0))

    def test_an_old_pod_gone_before_the_new_one_was_ready_starts_the_window_from_the_catch_up_after_ready(self):
        prometheus = Prometheus(pods=(("old", NOW - SETTLE - 20, False), NEW_POD), slow_at=(NOW - SETTLE + CATCH_UP - 5,))
        line, code, _ = run(prometheus)
        self.assertEqual((line, code), (service_line(
            "kept", after_words=f"in the last {SETTLE - CATCH_UP} s after the replacement",
            measured=f"; >3s 1 of {ACCEPTED + 1} (0.20%)"), 0))

    def test_a_replacement_not_over_by_the_check_is_not_checked_and_fails(self):
        for started in (int(NOW) - WINDOW, int(NOW) - WINDOW - 40):
            with self.subTest(started=started):
                prometheus = Prometheus(pods=(("old", None, True), NEW_POD), slow_at=(NOW - 1,))
                line, code, _ = run(prometheus, UPGRADE_STARTED_AT=str(started))
                self.assertEqual((line, code), ("gateway: not checked: the replacement is not over: an old pod is"
                                                " still terminating", 1))
                self.assertEqual(prometheus.guarantee_queries(), [])

    def test_an_old_pod_gone_within_the_catch_up_before_the_check_is_judged_over_one_second(self):
        line, _, _ = run(Prometheus(pods=(("old", NOW - 10, False), NEW_POD)),
                         UPGRADE_STARTED_AT=str(int(NOW) - WINDOW - 40))
        self.assertEqual(line, service_line("kept", after_words="in the last 1 s after the replacement"))

    def test_the_window_after_the_replacement_does_not_reach_before_the_upgrade_started(self):
        prometheus = Prometheus(pods=(NEW_POD,), slow_at=(NOW - 60,))
        line, code, _ = run(prometheus, UPGRADE_STARTED_AT=str(int(NOW) - 50), CATCH_UP_SECONDS="0")
        self.assertEqual((line, code), (service_line(
            "kept", window=50, after_words="in the last 50 s, from 0 s after it was ready: no old pod"), 0))

    def test_a_release_that_replaced_no_pod_is_judged_from_the_catch_up_after_it_was_ready(self):
        line, code, _ = run(Prometheus(pods=(NEW_POD,)))
        self.assertEqual((line, code), (service_line(
            "kept", after_words=f"in the last {SETTLE - CATCH_UP} s, from {CATCH_UP} s after it was ready: no old pod"),
            0))

    def test_a_pod_replaced_under_its_own_name_is_told_apart_by_its_uid(self):
        prometheus = Prometheus()
        run(prometheus)
        self.assertTrue(all("on (uid)" in query for query in prometheus.sent if TERMINATING_FRAGMENT in query))

    def test_the_pods_are_asked_of_kube_state_metrics_by_the_services_label(self):
        prometheus = Prometheus()
        run(prometheus)
        pods = 'kube_pod_labels{job="kube-state-metrics", label_app_kubernetes_io_name="gateway"}'
        self.assertEqual([query for query in prometheus.sent if PODS_FRAGMENT in query], [
            pods, f'{pods} and on (uid) kube_pod_deletion_timestamp{{job="kube-state-metrics"}}', f"{pods}[{WINDOW}s]"])

    def test_no_pod_of_the_service_scraped_is_not_checked(self):
        line, code, _ = run(Prometheus(pods=(OLD_POD,)))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("gateway: not checked: no pod of gateway in kube_pod_labels", line)

    def test_a_malformed_answer_about_the_pods_is_not_checked(self):
        for answer in ({"status": "success", "data": {"result": [{"metric": {}}]}},
                       {"status": "success", "data": {"result": "pods"}}):
            with self.subTest(answer=answer):
                prometheus = Prometheus()
                prometheus.answers[PODS_FRAGMENT] = answer
                line, code, _ = run(prometheus)
                self.assertEqual(code, release_check.EXIT_FAILED)
                self.assertIn("gateway: not checked: malformed answer for kube_pod_labels", line)

    def test_the_platform_asks_for_no_pods(self):
        prometheus = Prometheus()
        run_platform(prometheus)
        self.assertFalse([query for query in prometheus.sent if PODS_FRAGMENT in query])

    def test_a_service_without_the_catch_up_is_not_checked(self):
        line, code, _ = run(Prometheus(), CATCH_UP_SECONDS=None)
        self.assertEqual((line, code), ("gateway: not checked: CATCH_UP_SECONDS is not set", 1))


class PlatformTest(unittest.TestCase):
    def test_a_bank_that_recovered_after_a_restart_of_the_database_keeps_it_and_the_start_is_named(self):
        started = PLATFORM_UPGRADE_STARTED + 30
        line, code, _ = run_platform(Prometheus(refused_at=(NOW - SETTLE - 2, NOW - SETTLE - 40),
                                                database_started=started))
        self.assertEqual(code, release_check.EXIT_KEPT)
        self.assertEqual(line, f"platform: guarantee kept in the last {JUDGED} s, from {CATCH_UP} s after it was ready"
                               f"{MEASURED}; postgres started at"
                               f" {time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(started))}")

    def test_a_bank_that_did_not_recover_fails_the_platform(self):
        line, code, _ = run_platform(Prometheus(refused_at=(NOW - JUDGED + 1, NOW - 10), pool_timeouts=7,
                                                database_started=PLATFORM_UPGRADE_STARTED + 30))
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertTrue(line.startswith(f"platform: guarantee broken in the last {JUDGED} s, from {CATCH_UP} s after it"
                                        f" was ready: 503 2, pool timeouts 7{MEASURED}; postgres started at "), line)

    def test_a_breach_in_the_catch_up_after_ready_is_not_counted_and_one_after_it_is(self):
        for at, expected in ((NOW - SETTLE + 1, release_check.EXIT_KEPT),
                             (NOW - JUDGED + 1, release_check.EXIT_FAILED)):
            with self.subTest(after_ready=at - NOW + SETTLE):
                _, code, _ = run_platform(Prometheus(refused_at=(at,)))
                self.assertEqual(code, expected)

    def test_the_platform_needs_no_rollout_length_and_waits_the_settle_time(self):
        line, code, slept = run_platform(Prometheus())
        self.assertEqual((line, code, slept), (f"platform: guarantee kept {PLATFORM_WORDS}{MEASURED}", 0, [SETTLE]))

    def test_a_database_start_before_the_platforms_upgrade_is_not_named(self):
        line, _, _ = run_platform(Prometheus(database_started=PLATFORM_UPGRADE_STARTED - 1))
        self.assertNotIn("postgres started", line)

    def test_no_answer_about_the_database_start_judges_the_platform_and_says_so(self):
        for refused, expected in ((0, f"platform: guarantee kept {PLATFORM_WORDS}{MEASURED}"),
                                  (5, f"platform: guarantee broken {PLATFORM_WORDS}: 503 5{MEASURED}")):
            with self.subTest(refused=refused):
                prometheus = Prometheus(refused=refused)
                prometheus.answers[DATABASE_START_FRAGMENT] = EMPTY
                line, code, _ = run_platform(prometheus)
                self.assertEqual(line, expected + "; the database's start time is not scraped")
                self.assertEqual(code, release_check.EXIT_FAILED if refused else release_check.EXIT_KEPT)

    def test_the_start_is_asked_of_the_postgres_exporter(self):
        prometheus = Prometheus()
        run_platform(prometheus)
        asked = [query for query in prometheus.sent if DATABASE_START_FRAGMENT in query]
        self.assertEqual(asked, ['max(pg_postmaster_start_time_seconds{job="postgres-exporter"})'])

    def test_a_malformed_answer_about_the_database_start_is_not_checked(self):
        prometheus = Prometheus()
        prometheus.answers[DATABASE_START_FRAGMENT] = {"status": "success", "data": {"result": [{"value": []}]}}
        line, code, _ = run_platform(prometheus)
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("platform: not checked: malformed answer", line)

    def test_chaos_before_the_platform_was_ready_is_asked_with_its_aftermath(self):
        prometheus = Prometheus()
        run_platform(prometheus)
        chaos = [query for query in prometheus.sent if CHAOS_FRAGMENT in query]
        self.assertEqual(re.findall(r"\[(\d+)s\]", chaos[0]), [str(JUDGED + AFTERMATH)])


class NotCheckedTest(unittest.TestCase):
    def assert_not_checked(self, prometheus, **overrides):
        line, code, _ = run(prometheus, **overrides)
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("gateway: not checked: ", line)
        return line

    def test_an_unreachable_prometheus_is_not_checked(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        line, code = release_check.check(env(PROMETHEUS_URL=f"http://127.0.0.1:{port}"), sleep=lambda _: None,
                                         clock=lambda: NOW)
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("not checked: Prometheus unreachable", line)

    def test_an_http_error_is_not_checked(self):
        class Failing(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_error(503)

            def log_message(self, *args):
                pass

        server = http.server.HTTPServer(("127.0.0.1", 0), Failing)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            line, code = release_check.check(env(PROMETHEUS_URL=f"http://127.0.0.1:{server.server_port}"),
                                             sleep=lambda _: None, clock=lambda: NOW)
        finally:
            server.shutdown()
            server.server_close()
        self.assertEqual(code, release_check.EXIT_FAILED)
        self.assertIn("not checked: Prometheus answered HTTP 503", line)

    def test_an_error_status_is_not_checked(self):
        error = {"status": "error", "errorType": "bad_data", "error": "parse error"}
        line = self.assert_not_checked(Prometheus(answers={"": error}))
        self.assertIn("parse error", line)

    def test_an_absent_series_is_not_read_as_zero(self):
        empty = {"status": "success", "data": {"resultType": "vector", "result": []}}
        for fragment in (LATENCY_FRAGMENT, TRANSFERS_FRAGMENT, "hikaricp_connections_timeout_total"):
            with self.subTest(fragment=fragment):
                prometheus = Prometheus()
                prometheus.answers[fragment] = empty
                self.assert_not_checked(prometheus)

    def test_an_empty_answer_for_the_measured_bucket_alone_is_not_checked(self):
        prometheus = Prometheus()
        prometheus.buckets[release_check.MEASURED_BUCKET] = None
        self.assert_not_checked(prometheus)

    def test_a_malformed_answer_is_not_checked(self):
        for answer in ({"status": "success"}, {"status": "success", "data": {"result": [{"value": []}]}},
                       {"status": "success", "data": {"result": [{"value": [NOW, "NaN"]}]}}):
            with self.subTest(answer=answer):
                self.assert_not_checked(Prometheus(answers={"": answer}))

    def test_an_answer_that_is_not_json_is_not_checked(self):
        self.assert_not_checked(lambda url: b"<html>")

    def test_a_missing_rollout_length_is_not_checked(self):
        line = self.assert_not_checked(Prometheus(), ROLLOUT_SECONDS="")
        self.assertIn("ROLLOUT_SECONDS", line)


class WindowTest(unittest.TestCase):
    def test_every_query_but_the_one_over_5s_covers_the_rollout_and_the_settle_time(self):
        prometheus = Prometheus()
        run(prometheus)
        guarantees = prometheus.guarantee_queries()
        self.assertEqual(len(guarantees), 5)
        for query in guarantees:
            after = f'le="{release_check.GATE_BUCKET}"' in query
            self.assertEqual(set(re.findall(r"\[(\d+)s\]", query)), {str(AFTER if after else WINDOW)}, query)

    def test_the_chaos_query_also_covers_the_aftermath_of_a_press_before_the_window(self):
        prometheus = Prometheus()
        run(prometheus)
        chaos = [query for query in prometheus.sent if CHAOS_FRAGMENT in query]
        self.assertEqual(len(chaos), 1)
        self.assertEqual(re.findall(r"\[(\d+)s\]", chaos[0]), [str(ROLLOUT + SETTLE + AFTERMATH)])

    def test_without_the_chaos_aftermath_the_release_is_not_checked_as_the_chart_alone_names_it(self):
        prometheus = Prometheus()
        values = env()
        del values["CHAOS_AFTERMATH_SECONDS"]
        line, code = release_check.check(values, fetch=prometheus, sleep=lambda _: None, clock=lambda: NOW)
        self.assertEqual((line, code), ("gateway: not checked: CHAOS_AFTERMATH_SECONDS is not set", 1))
        self.assertEqual(prometheus.sent, [])

    def test_the_window_follows_the_rollout_length_not_a_fixed_one(self):
        prometheus = Prometheus()
        run(prometheus, ROLLOUT_SECONDS="300", SETTLE_SECONDS="60", UPGRADE_STARTED_AT=str(int(NOW) - A_DAY))
        whole = [query for query in prometheus.guarantee_queries()
                 if f'le="{release_check.GATE_BUCKET}"' not in query]
        self.assertEqual(len(whole), 4)
        self.assertTrue(all("[360s]" in query for query in whole), prometheus.sent)

    def test_it_waits_the_settle_time_before_asking(self):
        _, _, slept = run(Prometheus())
        self.assertEqual(slept, [SETTLE])

    def test_settle_defaults_to_two_minutes(self):
        prometheus = Prometheus()
        slept = []
        values = env()
        del values["SETTLE_SECONDS"]
        release_check.check(values, fetch=prometheus, sleep=slept.append, clock=lambda: NOW)
        self.assertEqual(slept, [120])
        self.assertTrue(all(f"[{ROLLOUT + 120}s]" in query for query in prometheus.guarantee_queries()
                            if f'le="{release_check.GATE_BUCKET}"' not in query))

    def test_the_queries_are_the_gateways_guarantee_series(self):
        prometheus = Prometheus()
        run(prometheus)
        sent = "\n".join(prometheus.sent)
        self.assertIn('gateway_transfer_latency_seconds_bucket{le="5.0"}', sent)
        self.assertIn('gateway_transfer_latency_seconds_bucket{le="3.0"}', sent)
        self.assertIn('gateway_transfer_latency_seconds_bucket{le="+Inf"}', sent)
        self.assertIn('gateway_transfers_total{outcome="refused"}', sent)
        self.assertIn('generator_responses_total{job="generator", kind="stopping"}', sent)
        self.assertIn('hikaricp_connections_timeout_total{job="gateway"}', sent)


class BoundaryTest(unittest.TestCase):
    def test_the_script_runs_no_commands(self):
        with open(SCRIPT) as source:
            text = source.read()
        for forbidden in ("subprocess", "os.system", "os.popen", "os.exec", "kubectl", "helm"):
            self.assertNotIn(forbidden, text)


if __name__ == "__main__":
    unittest.main()
