package com.ledgerlab.gateway.service;

import com.ledgerlab.common.TransferOutcome;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** The reason stays text: a ledger one version ahead may send one this gateway does not know yet (ADR 0011). */
public record LedgerResult(UUID transferId, TransferOutcome outcome, @Nullable String rejectReason, Instant acceptedAt) {
}
