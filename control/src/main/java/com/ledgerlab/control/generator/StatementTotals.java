package com.ledgerlab.control.generator;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import java.util.Objects;

public record StatementTotals(
    long rows,
    long amountCents,
    Map<String, Long> byStatus,
    long unknownToClient,
    @Schema(description = "Lines whose outcome the clients learned by asking the bank; counted in acceptedByJournal. 0 from a generator older than this count.")
    @JsonSetter(nulls = Nulls.AS_EMPTY)
    long learnedByAsking
) {

    public StatementTotals {
        byStatus = Map.copyOf(Objects.requireNonNull(byStatus, "byStatus"));
    }
}
