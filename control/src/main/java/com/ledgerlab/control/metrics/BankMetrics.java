package com.ledgerlab.control.metrics;

import java.time.Duration;
import java.util.List;

/** Each point is the speed between the last two scrapes in the window, not an average: a longer outage leaves a gap. */
public final class BankMetrics {

    public static final String ASSIGNED_PARTITIONS = "ledger_kafka_assigned_partitions";
    /** Set by the chart's Prometheus config on the project's own services, not on the exporters beside them. */
    public static final String UP = "up{lab_service=\"true\"}";
    public static final String ACCEPTED_RATE = "sum(irate(gateway_transfers_total{outcome=\"accepted\"}[%s]))";
    public static final String BUSY_RATE = "sum(irate(gateway_transfers_total{outcome=\"refused\"}[%s]))";
    public static final String POSTED_RATE = "sum(irate(ledger_transfers_total{outcome=\"posted\"}[%s]))";
    public static final String REJECTED_RATE = "sum(irate(ledger_transfers_total{outcome=\"rejected\"}[%s]))";
    public static final String LATENCY_P50_MS = latencyQuantileMs("0.5");
    public static final String LATENCY_P99_MS = latencyQuantileMs("0.99");

    public static final String WITHIN_IN_MINUTE = "sum(increase(gateway_transfer_latency_seconds_bucket{le=\"%s\"}[1m]))";
    private static final String LATENCY_COUNT_IN_MINUTE = "increase(gateway_transfer_latency_seconds_count[1m])";
    /** The value is the start itself, so a restart shows as a new value whenever it is read. */
    public static final String PROCESS_STARTS = "max by (instance) (max_over_time(process_start_time_seconds{lab_service=\"true\"}[%s]))";

    private BankMetrics() {
    }

    private static String latencyQuantileMs(String quantile) {
        return "1000 * histogram_quantile(" + quantile + ", sum by (le) (irate(gateway_transfer_latency_seconds_bucket[%s])))";
    }

    /** Only instances with a bucket at each bound count: one without them, as before an update, counts all as slower. */
    public static String transfersInMinute(List<Duration> bounds) {
        var query = new StringBuilder(LATENCY_COUNT_IN_MINUTE);
        bounds.forEach(bound -> query.append(" and on(instance) increase(gateway_transfer_latency_seconds_bucket{le=\"%s\"}[1m])".formatted(bucketBound(bound))));
        return "sum(" + query + ")";
    }

    /** As Prometheus stores a histogram's bucket bound: seconds with at least one decimal, 2 s as {@code 2.0}. */
    public static String bucketBound(Duration bound) {
        return Double.toString(bound.toNanos() / 1e9);
    }

    public static String window(Duration window) {
        var seconds = window.toSeconds();
        return seconds % 60 == 0 ? seconds / 60 + "m" : seconds + "s";
    }
}
