package com.ledgerlab.ledger.domain;

import com.ledgerlab.common.RejectReason;

public sealed interface TransferResult {

    record Posted() implements TransferResult {
    }

    record Rejected(RejectReason reason) implements TransferResult {
    }

    record AlreadyProcessed() implements TransferResult {
    }

    /** Its period is no longer held: booking it again could book it twice (ADR 0022). Nothing is recorded. */
    record Expired() implements TransferResult {
    }
}
