package com.ledgerlab.generator.reconciliation;

public enum ReconciliationFailure {
    PERIOD_NOT_CLOSED,
    GATEWAY_UNAVAILABLE,
    BAD_GATEWAY_ANSWER,
    JOURNAL_UNAVAILABLE,
    INTERNAL_ERROR,
}
