package com.ledgerlab.gateway.service;

import com.ledgerlab.gateway.GatewayProperties;
import com.ledgerlab.gateway.domain.Period;
import com.ledgerlab.gateway.persistence.PartitionRepository;
import com.ledgerlab.gateway.persistence.PeriodRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs before the web server starts, so the first transfer finds its partition. */
@Component
@DependsOnDatabaseInitialization
public class Partitions implements InitializingBean {

    public static final String AHEAD_METRIC = "gateway.partitions.ahead";
    public static final String UNPARTITIONED_ROWS_METRIC = "gateway.partitions.default.rows";
    public static final String FAILURES_METRIC = "gateway.partitions.failures";

    private static final Logger log = LoggerFactory.getLogger(Partitions.class);

    private final PartitionRepository partitions;
    private final PeriodRepository periods;
    private final GatewayProperties.Periods props;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Counter failures;
    private final AtomicLong ahead = new AtomicLong();
    private final AtomicLong unpartitionedRows = new AtomicLong();

    public Partitions(
        PartitionRepository partitions,
        PeriodRepository periods,
        GatewayProperties props,
        Clock clock,
        TransactionTemplate tx,
        MeterRegistry registry
    ) {
        this.partitions = partitions;
        this.periods = periods;
        this.props = props.periods();
        this.clock = clock;
        this.tx = tx;
        this.failures = Counter.builder(FAILURES_METRIC)
            .description("Partitions that could not be created or dropped and expired rows that could not be deleted; tried again at the next maintenance")
            .register(registry);
        Gauge.builder(AHEAD_METRIC, ahead, AtomicLong::get)
            .description("Partitions for periods that have not begun; at 0 new transfers go to the default partition")
            .register(registry);
        Gauge.builder(UNPARTITIONED_ROWS_METRIC, unpartitionedRows, AtomicLong::get)
            .description("Transfers in the default partition: no partition covered their time")
            .register(registry);
    }

    @Override
    public void afterPropertiesSet() {
        requireOffsetWithinPartitionsAhead();
        requireOneLength();
        maintain(clock.instant());
    }

    /** A larger offset would leave less than a period of partitions ahead of now. */
    private void requireOffsetWithinPartitionsAhead() {
        var offset = props.maintenanceOffset();
        if (offset.isNegative() || offset.compareTo(props.partitionsAhead().minus(props.length())) >= 0) {
            throw new IllegalStateException("gateway.periods.maintenance-offset %s must be at least 0 and below partitions-ahead %s minus length %s"
                .formatted(offset, props.partitionsAhead(), props.length()));
        }
    }

    /** A partition cut for a longer period would be dropped by this length's arithmetic before its rows are old enough. */
    private void requireOneLength() {
        var others = partitions.partitionsNotOf(props.length());
        if (!others.isEmpty()) {
            throw new IllegalStateException("Partitions %s were cut for another period length than %s; a changed length needs an empty database"
                .formatted(others, props.length()));
        }
    }

    @Scheduled(fixedDelayString = "${gateway.periods.maintenance-interval}", initialDelayString = "${gateway.periods.maintenance-interval}")
    public void maintainNow() {
        maintain(clock.instant());
    }

    public void maintain(Instant now) {
        var shifted = now.minus(props.maintenanceOffset());
        createMissing(shifted);
        setAnalyzeScaleFactorAhead(now);
        dropExpired(shifted);
        measure(now);
    }

    public void measure(Instant now) {
        ahead.set(partitions.periodStarts().stream().filter(start -> start.isAfter(now)).count());
        unpartitionedRows.set(partitions.rowsOutsidePartitions());
    }

    private void createMissing(Instant shifted) {
        var existing = partitions.periodStarts();
        var last = shifted.plus(props.partitionsAhead());
        for (var period = Period.containing(shifted.minus(props.retention()), props.length()); !period.start().isAfter(last); period = period.next()) {
            if (!existing.contains(period.start())) {
                var missing = period;
                // Each in its own transaction: one that cannot be created leaves the others in place.
                attempt("create", missing.start(), () -> partitions.create(missing, props.lockTimeout()));
            }
        }
    }

    /** Partitions created ahead before the scale factor was set at creation get it before their period begins. */
    private void setAnalyzeScaleFactorAhead(Instant now) {
        for (var start : partitions.periodStartsWithoutAnalyzeScaleFactor()) {
            if (start.isAfter(now)) {
                attempt("set the analyze scale factor of", start, () -> partitions.setAnalyzeScaleFactor(start, props.lockTimeout()));
            }
        }
    }

    private void dropExpired(Instant shifted) {
        var horizon = shifted.minus(props.retention());
        for (var start : partitions.periodStarts()) {
            if (!start.plus(props.length()).isAfter(horizon)) {
                attempt("drop", start, () -> partitions.drop(start, props.lockTimeout()));
            }
        }
        var oldestHeld = Period.containing(horizon, props.length()).start();
        deleteExpired("closing rows of the periods", () -> periods.deleteBefore(oldestHeld), oldestHeld);
        deleteExpired("transfers outside partitions", () -> {
            int deleted;
            do {
                deleted = partitions.deleteUnpartitionedBefore(oldestHeld, props.unpartitionedDeleteBatch());
            } while (deleted == props.unpartitionedDeleteBatch());
        }, oldestHeld);
    }

    /** Each on its own: one that fails leaves the other to run, and the next maintenance tries it again. */
    private void deleteExpired(String what, Runnable delete, Instant oldestHeld) {
        try {
            delete.run();
        } catch (DataAccessException | TransactionException e) {
            failures.increment();
            log.warn("Could not delete the {} from before {}", what, oldestHeld, e);
        }
    }

    private void attempt(String action, Instant periodStart, Runnable change) {
        try {
            tx.executeWithoutResult(status -> {
                partitions.lockMaintenance();
                change.run();
            });
        } catch (DataAccessException | TransactionException e) {
            failures.increment();
            log.warn("Could not {} the partition of {} for the period from {}", action, PartitionRepository.TABLE, periodStart, e);
        }
    }
}
