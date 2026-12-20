package com.ledgerlab.ledger.service;

import com.ledgerlab.ledger.domain.Period;
import com.ledgerlab.ledger.persistence.PeriodRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Deletes the balances and checks of old periods at night, a few hours of them at a time, so the deletes leave the disk to the bank. */
@Component
public class SnapshotCleanup {

    private static final Logger log = LoggerFactory.getLogger(SnapshotCleanup.class);

    private final PeriodRepository periods;
    private final PeriodsProperties periodsProps;
    private final SnapshotCleanupProperties props;
    private final Clock clock;
    private final TransactionTemplate runTx;
    private final TransactionTemplate chunkTx;
    private final Counter failures;

    public SnapshotCleanup(
        PeriodRepository periods,
        PeriodsProperties periodsProps,
        SnapshotCleanupProperties props,
        Clock clock,
        PlatformTransactionManager transactions,
        MeterRegistry registry
    ) {
        this.periods = periods;
        this.periodsProps = periodsProps;
        this.props = props;
        this.clock = clock;
        this.runTx = new TransactionTemplate(transactions);
        this.chunkTx = new TransactionTemplate(transactions);
        this.chunkTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.failures = Counter.builder(Partitions.FAILURES_METRIC).description(Partitions.FAILURES_DESCRIPTION).register(registry);
    }

    @Scheduled(cron = "${ledger.snapshot-cleanup.cron}", zone = "${ledger.snapshot-cleanup.zone}")
    public void cleanUpNow() {
        cleanUp(clock.instant());
    }

    /** The chunks run; none when another instance runs the clean-up. */
    public int cleanUp(Instant now) {
        var oldestHeld = Period.containing(now.minus(periodsProps.snapshotRetention()), periodsProps.length()).start();
        try {
            // The lock lives in this transaction for the whole run, while each chunk commits in its own.
            var run = Objects.requireNonNull(runTx.execute(status -> periods.tryLockSnapshotCleanup() ? deleteChunks(oldestHeld) : Run.SKIPPED));
            if (run.deletedAny()) {
                log.info("Deleted the balances and checks from before {} in {} chunks", oldestHeld, run.chunks());
            }
            return run.chunks();
        } catch (DataAccessException | TransactionException e) {
            failures.increment();
            log.warn("Could not delete the balances and checks of the periods from before {}; the next run goes on", oldestHeld, e);
            return 0;
        }
    }

    private Run deleteChunks(Instant oldestHeld) {
        var chunks = 0;
        var deletedAny = false;
        var reachedOldestHeld = false;
        while (!reachedOldestHeld && chunks < props.chunksPerRun()) {
            if (chunks > 0 && !pause()) {
                break;
            }
            var chunk = Objects.requireNonNull(chunkTx.execute(status -> deleteChunk(oldestHeld)));
            deletedAny |= chunk.hadBalances();
            reachedOldestHeld = chunk.reachedOldestHeld();
            chunks++;
        }
        return new Run(chunks, deletedAny);
    }

    private Chunk deleteChunk(Instant oldestHeld) {
        var oldest = periods.oldestSnapshotBefore(oldestHeld);
        var end = oldest
            .map(start -> start.plus(props.chunk()))
            .filter(chunkEnd -> chunkEnd.isBefore(oldestHeld))
            .orElse(oldestHeld);
        periods.deleteChecksBefore(end);
        return new Chunk(oldest.isPresent(), end.equals(oldestHeld));
    }

    private record Chunk(boolean hadBalances, boolean reachedOldestHeld) {}

    private record Run(int chunks, boolean deletedAny) {
        static final Run SKIPPED = new Run(0, false);
    }

    private boolean pause() {
        try {
            Thread.sleep(props.pause());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
