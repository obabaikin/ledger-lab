package com.ledgerlab.generator.journal;

import com.ledgerlab.generator.GeneratorProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs before the clients start, so the first intent finds its partition. */
@Component
@DependsOnDatabaseInitialization
public class Partitions implements InitializingBean {

    public static final String AHEAD_METRIC = "generator.partitions.ahead";
    public static final String UNPARTITIONED_ROWS_METRIC = "generator.partitions.default.rows";
    public static final String FAILURES_METRIC = "generator.partitions.failures";
    public static final String TABLE_TAG = "table";

    private static final Logger log = LoggerFactory.getLogger(Partitions.class);

    private final PartitionRepository partitions;
    private final GeneratorProperties.Periods props;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Counter failures;
    private final Map<PartitionedTable, AtomicLong> ahead = new EnumMap<>(PartitionedTable.class);
    private final Map<PartitionedTable, AtomicLong> unpartitionedRows = new EnumMap<>(PartitionedTable.class);

    public Partitions(PartitionRepository partitions, GeneratorProperties props, Clock clock, TransactionTemplate tx, MeterRegistry registry) {
        this.partitions = partitions;
        this.props = props.periods();
        this.clock = clock;
        this.tx = tx;
        this.failures = Counter.builder(FAILURES_METRIC)
            .description("Partitions that could not be created or dropped and expired rows that could not be deleted; tried again at the next maintenance")
            .register(registry);
        for (var table : PartitionedTable.values()) {
            var partitionsAhead = new AtomicLong();
            var rowsInDefault = new AtomicLong();
            ahead.put(table, partitionsAhead);
            unpartitionedRows.put(table, rowsInDefault);
            Gauge.builder(AHEAD_METRIC, partitionsAhead, AtomicLong::get)
                .description("Partitions for periods that have not begun; at 0 new rows go to the default partition")
                .tag(TABLE_TAG, table.tableName())
                .register(registry);
            Gauge.builder(UNPARTITIONED_ROWS_METRIC, rowsInDefault, AtomicLong::get)
                .description("Rows in the default partition: no partition covered their time")
                .tag(TABLE_TAG, table.tableName())
                .register(registry);
        }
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
            throw new IllegalStateException("generator.periods.maintenance-offset %s must be at least 0 and below partitions-ahead %s minus length %s"
                .formatted(offset, props.partitionsAhead(), props.length()));
        }
    }

    /** A partition cut for a longer period would be dropped by this length's arithmetic before its rows are old enough. */
    private void requireOneLength() {
        for (var table : PartitionedTable.values()) {
            var others = partitions.partitionsNotOf(table, props.length());
            if (!others.isEmpty()) {
                throw new IllegalStateException("Partitions %s were cut for another period length than %s; a changed length needs an empty database"
                    .formatted(others, props.length()));
            }
        }
    }

    @Scheduled(fixedDelayString = "${generator.periods.maintenance-interval}", initialDelayString = "${generator.periods.maintenance-interval}")
    public void maintainNow() {
        maintain(clock.instant());
    }

    public void maintain(Instant now) {
        var shifted = now.minus(props.maintenanceOffset());
        for (var table : PartitionedTable.values()) {
            createMissing(table, shifted);
            applySettingsAhead(table, now);
            dropExpired(table, shifted);
        }
        measure(now);
    }

    public void measure(Instant now) {
        for (var table : PartitionedTable.values()) {
            gauge(ahead, table).set(partitions.periodStarts(table).stream().filter(start -> start.isAfter(now)).count());
            gauge(unpartitionedRows, table).set(partitions.rowsOutsidePartitions(table));
        }
    }

    private static AtomicLong gauge(Map<PartitionedTable, AtomicLong> gauges, PartitionedTable table) {
        return Objects.requireNonNull(gauges.get(table), "a gauge per table");
    }

    private void createMissing(PartitionedTable table, Instant shifted) {
        var existing = partitions.periodStarts(table);
        var last = shifted.plus(props.partitionsAhead());
        for (var period = Period.containing(shifted.minus(props.retention()), props.length()); !period.start().isAfter(last); period = period.next()) {
            if (!existing.contains(period.start())) {
                var missing = period;
                // Each in its own transaction: one that cannot be created leaves the others in place.
                attempt("create", table, missing.start(), () -> partitions.create(table, missing, props.lockTimeout()));
            }
        }
    }

    /** Only partitions not yet written to: a change to one in use would wait on its autovacuum. */
    private void applySettingsAhead(PartitionedTable table, Instant now) {
        for (var start : partitions.periodStartsWithoutSettings(table)) {
            if (start.isAfter(now)) {
                attempt("tune", table, start, () -> partitions.applySettings(table, start, props.lockTimeout()));
            }
        }
    }

    private void dropExpired(PartitionedTable table, Instant shifted) {
        var horizon = shifted.minus(props.retention());
        for (var start : partitions.periodStarts(table)) {
            if (!start.plus(props.length()).isAfter(horizon)) {
                attempt("drop", table, start, () -> partitions.drop(table, start, props.lockTimeout()));
            }
        }
        deleteUnpartitionedBefore(table, Period.containing(horizon, props.length()).start());
    }

    private void deleteUnpartitionedBefore(PartitionedTable table, Instant oldestHeld) {
        try {
            int deleted;
            do {
                deleted = partitions.deleteUnpartitionedBefore(table, oldestHeld, props.unpartitionedDeleteBatch());
            } while (deleted == props.unpartitionedDeleteBatch());
        } catch (DataAccessException e) {
            failures.increment();
            log.warn("Could not delete the rows of {} outside partitions from before {}", table.tableName(), oldestHeld, e);
        }
    }

    private void attempt(String action, PartitionedTable table, Instant periodStart, Runnable change) {
        try {
            tx.executeWithoutResult(status -> {
                partitions.lockMaintenance();
                change.run();
            });
        } catch (DataAccessException e) {
            failures.increment();
            log.warn("Could not {} the partition of {} for the period from {}", action, table.tableName(), periodStart, e);
        }
    }
}
