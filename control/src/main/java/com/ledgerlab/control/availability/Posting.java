package com.ledgerlab.control.availability;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

@Schema(description = "How soon the bank posts transfers, from acceptance to result, over a calendar month: the share of transfers within each threshold.")
public record Posting(
    @Schema(description = "The UTC calendar month counted.", example = "2026-12")
    String month,
    @Schema(description = "The month is over: its counts are final and its budget is of the actual volume, not a forecast.")
    boolean ended,
    @Schema(description = "The first hour counted, when later than the month's start; null when the counts cover the month from its start or none are in yet.", nullable = true)
    @Nullable Instant since,
    @Schema(description = "Transfers judged: all counted, but those of minutes left out.")
    long judged,
    @Schema(description = "Transfers left out: their minute lay in a maintenance window declared in time.")
    long planned,
    @Schema(description = "Transfers left out: their minute met a crash or a load above the promised one, with its aftermath.")
    long outside,
    @Schema(description = "One per threshold, the shortest first.")
    List<Target> targets
) {
    public Posting {
        targets = List.copyOf(targets);
    }

    public record Target(
        long thresholdMs,
        @Schema(description = "Share of the judged transfers that should be within the threshold.")
        BigDecimal target,
        @Schema(description = "Judged transfers within the threshold.")
        long within,
        @Schema(description = "within / judged; null before the first judged transfer.", nullable = true)
        @Nullable Double share,
        @Schema(description = "Transfers over the threshold the target allows, rounded down: among the judged ones of a month that is over, else among those forecast for the whole month. The forecast is of the days before today, so it changes once a day, at 00:00 UTC; until a midnight with 24 h counted and something judged, of the month before. Null if that has less than 24 h counted or nothing judged.", nullable = true)
        @Nullable Long budget,
        @Schema(description = "Judged transfers over the threshold, as a share of those the target allows; above 1 the target is missed. Null before the first judged transfer and without a budget.", nullable = true)
        @Nullable Double budgetUsed,
        @Schema(description = "Judged transfers over the threshold by UTC day, oldest first; a day without a counted transfer is left out.")
        List<DayCount> days
    ) {
        public Target {
            days = List.copyOf(days);
        }
    }
}
