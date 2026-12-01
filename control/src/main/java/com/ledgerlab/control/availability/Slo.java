package com.ledgerlab.control.availability;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

@Schema(description = "The bank's availability to its clients over the last days: the share of their requests that got an answer (2xx or 4xx); busy (503) is a failure.")
public record Slo(
    @Schema(description = "Share of the judged requests that should get an answer.")
    BigDecimal target,
    int windowDays,
    @Schema(description = "The first hour counted, when later than the window's start; null when the counts cover the whole window or none are in yet.", nullable = true)
    @Nullable Instant since,
    @Schema(description = "Requests judged: all the clients sent, but those of minutes left out; retries included.")
    long judged,
    @Schema(description = "Judged requests without an answer: busy (503), another 5xx, no connection, or no answer in time.")
    long failed,
    @Schema(description = "Failed requests the target allows among the judged ones, rounded down.")
    long budget,
    @Schema(description = "(judged - failed) / judged; null before the first judged request.", nullable = true)
    @Nullable Double share,
    @Schema(description = "Failed requests as a share of those the target allows; above 1 the target is missed. Null before the first judged request.", nullable = true)
    @Nullable Double budgetUsed,
    @Schema(description = "Requests left out: their minute lay in a maintenance window declared in time.")
    long planned,
    @Schema(description = "Requests left out: their minute met a crash or a load above the promised one, with its aftermath.")
    long outside,
    @Schema(description = "Share of the requests counted that were refused as busy; null before the first request.", nullable = true)
    @Nullable Double busyShare,
    @Schema(description = "Judged failed requests by UTC day, the last 30 days at most, oldest first; a day without a counted request is left out.")
    List<DayCount> days
) {
    public Slo {
        days = List.copyOf(days);
    }
}
