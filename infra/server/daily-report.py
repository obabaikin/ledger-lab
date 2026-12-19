#!/usr/bin/env python3
"""Writes the last 24 hours of refusals and disk stalls to a text file, read from Prometheus on the node.

Run by ledger-lab-daily-report.timer at night; reads only. Usage: daily-report.py [--hours N] [--out DIR]
"""
import argparse
import json
import statistics
import subprocess
import sys
import urllib.parse
import urllib.request
from collections import defaultdict
from datetime import datetime, timedelta
from pathlib import Path

NAMESPACE = "ledger-lab"
PROMETHEUS_SERVICE = "prometheus"
PROMETHEUS_PORT = 9090
# A range query answers at most 11 000 points per series.
MAX_POINTS = 11000
REPORTS_KEPT_DAYS = 30
DISK = 'device="sda"'
ERROR_KINDS = ["busy", "no-response", "server-error", "not-connected", "send-error", "invalid"]
PROMETHEUS_CGROUP_GLOB = "kubepods.slice/**/cri-containerd-{id}*.scope/io.max"


def prometheus_url():
    ip = subprocess.run(
        ["k3s", "kubectl", "-n", NAMESPACE, "get", "svc", PROMETHEUS_SERVICE, "-o", "jsonpath={.spec.clusterIP}"],
        capture_output=True, text=True, check=True).stdout.strip()
    return f"http://{ip}:{PROMETHEUS_PORT}/api/v1"


def query_range(base, expr, start, end, step):
    """Series as {labels-tuple: {ts: value}}, split into chunks under the point limit."""
    out = defaultdict(dict)
    chunk = step * (MAX_POINTS - 1)
    t = start
    while t < end:
        u = min(t + chunk, end)
        params = urllib.parse.urlencode({"query": expr, "start": t, "end": u, "step": step})
        with urllib.request.urlopen(f"{base}/query_range?{params}", timeout=60) as r:
            for s in json.load(r)["data"]["result"]:
                key = tuple(sorted(s["metric"].items()))
                for ts, v in s["values"]:
                    out[key][int(ts)] = float(v)
        t = u + step
    return out


def single(series):
    """The queries sum their series: a replaced exporter pod would otherwise leave the first, ended one."""
    return next(iter(series.values()), {})


def local(ts):
    return datetime.fromtimestamp(ts).astimezone()


# A value over [w] at ts covers the w before it: label it by where its window starts.
def window_start(ts, window):
    return local(ts - window)


def errors_section(base, start, end, w):
    res = query_range(base, 'sum by (kind)(increase(generator_responses_total{kind!="accepted"}[1m]))', start, end, 60)
    by_hour = defaultdict(lambda: defaultdict(float))
    by_minute = defaultdict(lambda: defaultdict(float))
    hours_hit = defaultdict(set)
    total = 0.0
    for key, values in res.items():
        kind = dict(key).get("kind", "?")
        for ts, v in values.items():
            if v < 0.5 or not start < ts <= end:
                continue
            d = window_start(ts, 60)
            by_hour[d.strftime("%d.%m %H")][kind] += v
            by_minute[d.minute][kind] += v
            hours_hit[d.minute].add(d.strftime("%d %H"))
            total += v
    kinds = [k for k in ERROR_KINDS if any(k in x for x in by_minute.values())]
    w(f"Total refusals and failures seen by the generator: {round(total)}")
    w("")
    w("By minute of the hour:")
    w("  min  " + "".join(f"{k:>15}" for k in kinds) + "    total  share  hours")
    for m in sorted(by_minute):
        s = sum(by_minute[m].values())
        if s < 1:
            continue
        w(f"  :{m:02d}  " + "".join(f"{round(by_minute[m].get(k, 0)):>15}" for k in kinds)
          + f"  {round(s):>7}  {100 * s / total if total else 0:4.1f}%  {len(hours_hit[m])}")
    w("\nBy hour:")
    w("  hour      " + "".join(f"{k:>15}" for k in kinds) + "    total")
    for h in sorted(by_hour):
        s = sum(by_hour[h].values())
        if s < 1:
            continue
        w(f"  {h}  " + "".join(f"{round(by_hour[h].get(k, 0)):>15}" for k in kinds) + f"  {round(s):>7}")


def hourly_section(base, start, end, w):
    tps = single(query_range(base, 'sum(rate(http_server_requests_seconds_count{job="gateway"}[1m]))', start, end, 60))
    commit = single(query_range(base, "max(max_over_time(gateway_accept_commit_seconds_max[1m]))", start, end, 60))
    lat = single(query_range(base, f"1000*sum(rate(node_disk_write_time_seconds_total{{{DISK}}}[1m]))"
                                   f"/sum(rate(node_disk_writes_completed_total{{{DISK}}}[1m]))", start, end, 60))
    rows = defaultdict(lambda: defaultdict(list))
    for ts in tps:
        if not start < ts <= end:
            continue
        d = window_start(ts, 60)
        h = d.strftime("%d.%m %H")
        rows[h]["tps"].append(tps[ts])
        top = d.minute in (0, 1, 2)
        rows[h]["commit_top" if top else "commit_rest"].append(commit.get(ts, 0))
        if ts in lat:
            if top:
                rows[h]["lat_top"].append(lat[ts])
            elif d.minute not in (3, 4, 17, 18, 19):
                rows[h]["lat_bg"].append(lat[ts])

    def med(a):
        return statistics.median(a) if a else 0

    w("Per hour: load, the gateway's batch commit and disk write latency (minute :00-:02 against the rest)")
    w("  hour        TPS   commit :00 max   commit rest median   disk write ms bg median   disk write ms :00 max")
    for h in sorted(rows):
        r = rows[h]
        w(f"  {h}  {statistics.mean(r['tps']):6.0f}   {max(r['commit_top'], default=0):12.2f}   "
          f"{med(r['commit_rest']):18.2f}   {med(r['lat_bg']):23.2f}   {max(r['lat_top'], default=0):21.2f}")


def flush_section(base, start, end, w):
    ft = single(query_range(base, f"sum(irate(node_disk_flush_requests_time_seconds_total{{{DISK}}}[30s]))", start, end, 15))
    fn = single(query_range(base, f"sum(irate(node_disk_flush_requests_total{{{DISK}}}[30s]))", start, end, 15))
    bins = defaultdict(list)
    for ts, t in ft.items():
        n = fn.get(ts, 0)
        if n > 1 and start < ts <= end:
            d = window_start(ts, 15)
            bins[(d.minute * 60 + d.second) // 15 * 15].append(1000 * t / n)
    if not bins:
        w("Disk flush: no data")
        return
    med = {k: statistics.median(v) for k, v in bins.items()}
    base_ms = statistics.median(med.values())
    w(f"Disk flush (fsync) time: median {base_ms:.2f} ms. Slowest 15-second bins of the hour:")
    w("  mm:ss   median ms   x median   hours above 3x")
    for k, v in sorted(med.items(), key=lambda x: -x[1])[:12]:
        share = sum(1 for x in bins[k] if x > 3 * base_ms) / len(bins[k])
        w(f"  :{k // 60:02d}:{k % 60:02d}   {v:9.2f}   {v / base_ms:8.1f}   {100 * share:13.0f}%")


def state_section(w):
    ids = subprocess.run(["k3s", "crictl", "ps", "--name", "^prometheus$", "-q"],
                         capture_output=True, text=True).stdout.split()
    limit = "no prometheus container"
    if ids:
        found = list(Path("/sys/fs/cgroup").glob(PROMETHEUS_CGROUP_GLOB.format(id=ids[0])))
        limit = found[0].read_text().strip() or "none" if found else "cgroup not found"
    w(f"Prometheus io.max: {limit}")
    hourly = [p.name for p in Path("/etc/cron.hourly").iterdir() if not p.name.startswith(".")]
    w(f"/etc/cron.hourly: {', '.join(hourly) if hourly else 'empty'}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--hours", type=int, default=24)
    ap.add_argument("--out", default="/var/lib/ledger-lab/reports")
    a = ap.parse_args()
    end_dt = datetime.now().astimezone().replace(minute=0, second=0, microsecond=0)
    end = int(end_dt.timestamp())
    start = end - a.hours * 3600
    out_dir = Path(a.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"report-{end_dt:%Y-%m-%d_%H%M}.txt"
    lines = []
    w = lines.append
    w(f"ledger-lab daily report: {local(start):%d.%m %H:%M} - {end_dt:%d.%m %H:%M} ({end_dt:%Z}, the node's local time)")
    w(f"written {datetime.now():%Y-%m-%d %H:%M:%S}; a row's time is where its minute or 15 s starts\n")
    base = prometheus_url()
    for section in (lambda: state_section(w), lambda: errors_section(base, start, end, w),
                    lambda: hourly_section(base, start, end, w), lambda: flush_section(base, start, end, w)):
        try:
            section()
        except Exception as e:  # one failed section must not lose the rest
            w(f"! section failed: {e!r}")
        w("")
    path.write_text("\n".join(lines))
    for old in out_dir.glob("report-*.txt"):
        if old.stat().st_mtime < (datetime.now() - timedelta(days=REPORTS_KEPT_DAYS)).timestamp():
            old.unlink()
    print(f"wrote {path}")


if __name__ == "__main__":
    sys.exit(main())
