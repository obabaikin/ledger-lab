package com.ledgerlab.control.availability;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;

@Schema(description = "How a calendar month kept each objective.")
public record MonthLevels(
    @Schema(description = "The UTC calendar month.", example = "2026-11")
    String month,
    @Schema(description = "The month is over: its numbers are final.")
    boolean ended,
    Level availability,
    @Schema(description = "One per threshold, the shortest first.")
    List<Level> posting
) {
    public MonthLevels {
        posting = List.copyOf(posting);
    }

    @Schema(name = "MonthLevel")
    public record Level(
        @Schema(description = "The share the objective is about; null without a judged request or transfer.", nullable = true)
        @Nullable Double share,
        @Schema(description = "Share of the month's budget used; above 1 the objective is missed. Null without a budget.", nullable = true)
        @Nullable Double budgetUsed
    ) {
    }
}
