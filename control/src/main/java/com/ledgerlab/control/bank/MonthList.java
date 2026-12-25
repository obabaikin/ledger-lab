package com.ledgerlab.control.bank;

import com.ledgerlab.control.availability.MonthLevels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public record MonthList(
    @Schema(description = "The last 12 months at most, oldest first, the current one last; a month without a count is left out.")
    List<MonthLevels> months
) {
}
