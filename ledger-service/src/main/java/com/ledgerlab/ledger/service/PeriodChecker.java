package com.ledgerlab.ledger.service;

import com.ledgerlab.ledger.domain.Period;
import com.ledgerlab.ledger.domain.PeriodCheck;
import com.ledgerlab.ledger.persistence.PeriodRepository;
import com.ledgerlab.ledger.persistence.PeriodRepository.AccountMismatches;
import com.ledgerlab.ledger.persistence.ReconciliationProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class PeriodChecker {

    public static final String DURATION_METRIC = "ledger.period.check.duration";

    private final PeriodRepository periods;
    private final ReconciliationProperties reconciliation;
    private final Clock clock;
    private final Timer duration;

    public PeriodChecker(
        PeriodRepository periods,
        ReconciliationProperties reconciliation,
        Clock clock,
        MeterRegistry registry
    ) {
        this.periods = periods;
        this.reconciliation = reconciliation;
        this.clock = clock;
        this.duration = Timer.builder(DURATION_METRIC).description("Time the check of a period took, from its start until it was kept").register(registry);
    }

    /** REPEATABLE_READ: every query reads one snapshot of a bank that keeps booking. Empty when another made the check or is making it. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Optional<Duration> check(Period period) {
        if (!periods.tryLockCheck(period.start()) || periods.findCheck(period.start()).isPresent()) {
            return Optional.empty();
        }
        var startedAt = clock.instant();
        periods.limitStatements(reconciliation.checkTimeout());
        periods.withoutParallelWorkers();
        var comparable = periods.hasSnapshot(period.previous().start());
        periods.snapshotBalancesAtEndOf(period);
        var accounts = comparable
            ? periods.accountsOutOfBalance(period, reconciliation.exampleLimit())
            : new AccountMismatches(0, List.of());
        var journal = periods.journalTotals(period);
        var invalid = periods.transfersWithInvalidJournal(period, reconciliation.exampleLimit());
        var madeAt = clock.instant();
        periods.saveCheck(period.start(), new PeriodCheck(
            journal.entries(),
            journal.debitsCents(),
            journal.creditsCents(),
            invalid.total(),
            invalid.examples(),
            comparable,
            accounts.total(),
            accounts.examples(),
            startedAt,
            madeAt));
        var took = Duration.between(startedAt, madeAt);
        duration.record(took);
        return Optional.of(took);
    }
}
