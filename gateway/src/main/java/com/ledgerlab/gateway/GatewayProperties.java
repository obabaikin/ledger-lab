package com.ledgerlab.gateway;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Name;

@ConfigurationProperties("gateway")
public record GatewayProperties(
    String transfersTopic,
    String resultsTopic,
    Outbox outbox,
    Consumer consumer,
    Duration maxWait,
    WaitRead waitRead,
    Duration retryAfter,
    // How long closing a period waits for inserts in flight; meanwhile new submissions wait too.
    Duration closeLockTimeout,
    Inflight inflight,
    Admission admission,
    Accept accept,
    WarmUp warmUp,
    Periods periods,
    Latency latency
) {
    public record Latency(List<Duration> sloThresholds) {
        public Latency {
            sloThresholds = List.copyOf(sloThresholds);
        }
    }

    /** Takes traffic after {@link #duration}; the rounds go on behind it up to {@link #maxDuration} before it reports warm. */
    public record WarmUp(int rounds, Duration duration, Duration maxDuration) {
    }

    /** At most {@link #maxConcurrent} submissions are open at once, waiting for the result included; one more is refused. */
    public record Inflight(int maxConcurrent) {
    }

    public record Admission(int maxConcurrent, @Name("wait") Duration waitLimit) {
    }

    public record Accept(int batchSize, int writers, Duration answerTimeout) {
    }

    /** A woken request reads its row after {@link #firstPause}, then after twice the last pause, at most {@link #maxReads} times. */
    public record WaitRead(Duration firstPause, int maxReads) {
    }

    public record Outbox(int batchSize, Duration sendTimeout) {
    }

    public record Consumer(Duration retryBackoff) {
    }

    /** A repeated key gets the first answer for as long as transfers are held (ADR 0022). */
    public record Periods(
        Duration length,
        Duration retention,
        Duration partitionsAhead,
        Duration maintenanceInterval,
        Duration maintenanceOffset,
        Duration lockTimeout,
        Duration keyCleanupInterval,
        int keyCleanupBatch,
        int unpartitionedDeleteBatch
    ) {
        /** Partitions are named to the minute of their period's start. */
        public Periods {
            if (length.compareTo(Duration.ofMinutes(1)) < 0 || !length.equals(Duration.ofMinutes(length.toMinutes()))) {
                throw new IllegalArgumentException("gateway.periods.length must be whole minutes, at least one");
            }
        }
    }
}
