package com.ledgerlab.generator.gateway;

import java.util.Locale;

public enum SubmissionOutcome {
    ACKNOWLEDGED,
    FAILED,
    UNKNOWN;

    public String tag() {
        return name().toLowerCase(Locale.ROOT);
    }
}
