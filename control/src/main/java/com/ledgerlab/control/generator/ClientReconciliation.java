package com.ledgerlab.control.generator;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

public record ClientReconciliation(
    Instant periodStart,
    ClientReconciliationState state,
    @Nullable String failure,
    @Nullable ClientReconciliationReport report
) {

    public ClientReconciliation {
        Objects.requireNonNull(periodStart, "periodStart");
        Objects.requireNonNull(state, "state");
    }
}
