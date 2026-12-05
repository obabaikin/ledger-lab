package com.ledgerlab.reporting.persistence;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A redelivered event changed no row and has no change. */
public record StatsChange(
    Instant acceptedAt,
    boolean accepted,
    boolean commandSeen,
    boolean posted,
    boolean rejected,
    long postedAmountCents,
    @Nullable String rejectReason
) {
}
