package com.ledgerlab.control.generator;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record LoadStatus(
    @Nullable Instant startedAt,
    int baseTps,
    @Nullable Instant nextChangeAt,
    int targetTps,
    @Nullable Pulse pulse,
    long requested,
    long acknowledged,
    long failed,
    long unknown,
    long retries,
    long inFlight,
    @Nullable ClientTotals total,
    boolean restarted
) {
}
