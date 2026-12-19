package com.ledgerlab.generator.reconciliation;

import com.ledgerlab.generator.GeneratorProperties;
import com.ledgerlab.generator.gateway.BadGatewayAnswerException;
import com.ledgerlab.generator.gateway.GatewayUnavailableException;
import com.ledgerlab.generator.gateway.PeriodNotClosedException;
import com.ledgerlab.generator.journal.Period;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/** In the background, one at a time: reading a period's statement takes longer than a caller waits. */
@Component
public class PeriodReconciliations implements DisposableBean {

    public static final String DURATION_METRIC = "generator.reconciliation.duration";
    public static final String STATE_TAG = "state";

    private static final Logger log = LoggerFactory.getLogger(PeriodReconciliations.class);

    private final ClientReconciliation reconciliation;
    private final GeneratorProperties.Periods periods;
    private final Clock clock;
    private final MeterRegistry registry;
    private final ConcurrentHashMap<Instant, PeriodReconciliation> byPeriod = new ConcurrentHashMap<>();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("client-reconciliation").factory());

    public PeriodReconciliations(ClientReconciliation reconciliation, GeneratorProperties props, Clock clock, MeterRegistry registry) {
        this.reconciliation = reconciliation;
        this.periods = props.periods();
        this.clock = clock;
        this.registry = registry;
    }

    public PeriodReconciliation start(Instant periodStart) {
        var period = ended(periodStart);
        return byPeriod.compute(periodStart, (start, known) -> {
            if (known != null && known.state() == ReconciliationState.RUNNING) {
                return known;
            }
            runner.execute(() -> byPeriod.put(start, timed(period)));
            return PeriodReconciliation.of(start, ReconciliationState.RUNNING);
        });
    }

    public PeriodReconciliation get(Instant periodStart) {
        ended(periodStart);
        byPeriod.keySet().removeIf(start -> isExpired(start, clock.instant()));
        return byPeriod.getOrDefault(periodStart, PeriodReconciliation.of(periodStart, ReconciliationState.NOT_STARTED));
    }

    private PeriodReconciliation timed(Period period) {
        var started = clock.instant();
        var result = run(period, started);
        Timer.builder(DURATION_METRIC)
            .description("Time a client reconciliation of a period took, by how it ended")
            .tag(STATE_TAG, result.state().name())
            .register(registry)
            .record(Duration.between(started, clock.instant()));
        return result;
    }

    private PeriodReconciliation run(Period period, Instant started) {
        try {
            var report = reconciliation.reconcile(period);
            log.info("Client reconciliation of the period from {}: balanced={} lines={} took={} ms", period.start(), report.balanced(),
                report.statement().rows(), Duration.between(started, clock.instant()).toMillis());
            return new PeriodReconciliation(period.start(), ReconciliationState.DONE, null, report);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed(period, ReconciliationFailure.INTERNAL_ERROR, e);
        } catch (PeriodNotClosedException e) {
            return failed(period, ReconciliationFailure.PERIOD_NOT_CLOSED, e);
        } catch (GatewayUnavailableException e) {
            return failed(period, ReconciliationFailure.GATEWAY_UNAVAILABLE, e);
        } catch (BadGatewayAnswerException e) {
            return failed(period, ReconciliationFailure.BAD_GATEWAY_ANSWER, e);
        } catch (DataAccessException | TransactionException e) {
            return failed(period, ReconciliationFailure.JOURNAL_UNAVAILABLE, e);
        } catch (RuntimeException e) {
            return failed(period, ReconciliationFailure.INTERNAL_ERROR, e);
        }
    }

    private static PeriodReconciliation failed(Period period, ReconciliationFailure failure, Exception cause) {
        log.warn("Client reconciliation of the period from {} failed: {}", period.start(), failure, cause);
        return new PeriodReconciliation(period.start(), ReconciliationState.FAILED, failure, null);
    }

    private Period ended(Instant periodStart) {
        var now = clock.instant();
        if (!Period.startsOnGrid(periodStart, periods.length())) {
            throw new UnknownPeriodException("No period starts at " + periodStart);
        }
        var period = Period.containing(periodStart, periods.length());
        if (period.end().isAfter(now)) {
            throw new UnknownPeriodException("The period from " + periodStart + " has not ended");
        }
        if (isExpired(periodStart, now)) {
            throw new UnknownPeriodException("The period from " + periodStart + " is older than the journal holds");
        }
        return period;
    }

    /** A statement may list a transfer of the period before, whose partitions are dropped a period earlier. */
    private boolean isExpired(Instant periodStart, Instant now) {
        return !periodStart.isAfter(now.minus(periods.retention()));
    }

    @Override
    public void destroy() {
        runner.shutdownNow();
    }
}
