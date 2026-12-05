package com.ledgerlab.ledger.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

public record PeriodCheckState(
    @Schema(description = "Absent until the check asked for by POST has finished") @Nullable PeriodCheck check
) {
}
