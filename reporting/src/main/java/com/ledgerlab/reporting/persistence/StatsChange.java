package com.ledgerlab.reporting.persistence;

import java.time.Instant;
import org.apache.kafka.common.TopicPartition;
import org.jspecify.annotations.Nullable;

/** A redelivered event changed no row and has no change. */
public record StatsChange(
    Instant acceptedAt,
    TopicPartition source,
    boolean accepted,
    boolean commandSeen,
    boolean posted,
    boolean rejected,
    long postedAmountCents,
    @Nullable String rejectReason
) {
}
