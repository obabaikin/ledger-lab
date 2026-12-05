package com.ledgerlab.generator.load;

import com.ledgerlab.generator.gateway.SubmissionOutcome;
import com.ledgerlab.generator.gateway.SubmissionResult;
import java.util.List;

final class OutcomeRule {

    private OutcomeRule() {
    }

    /** Any 2xx: the gateway has it; else a send that may have arrived: unknown; only then failed (ADR 0006). */
    static SubmissionResult combine(List<SubmissionResult> results) {
        var acknowledged = results.stream().filter(it -> it.outcome() == SubmissionOutcome.ACKNOWLEDGED).toList();
        if (!acknowledged.isEmpty()) {
            return acknowledged.reversed().stream()
                .filter(it -> it.status() != null && it.status().isFinal())
                .findFirst()
                .orElse(acknowledged.getLast());
        }
        return results.stream().filter(it -> it.outcome() == SubmissionOutcome.UNKNOWN).findFirst().orElse(results.getLast());
    }
}
