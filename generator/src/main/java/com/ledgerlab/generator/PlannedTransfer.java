package com.ledgerlab.generator;

import java.util.UUID;

public record PlannedTransfer(
    UUID transferId,
    int fromAccount,
    int toAccount,
    long amountCents
) {
}
