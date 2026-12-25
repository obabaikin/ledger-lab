package com.ledgerlab.control.availability;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Both objectives over one calendar month.")
public record ServiceLevels(Slo slo, Posting posting) {
}
