package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ledgerlab.ledger.domain.Period;
import com.ledgerlab.ledger.persistence.PartitionRepository;
import com.ledgerlab.ledger.persistence.PartitionedTable;
import com.ledgerlab.ledger.service.LedgerService;
import com.ledgerlab.ledger.service.Partitions;
import com.ledgerlab.ledger.service.PeriodsProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// The schedule would create and drop partitions between the steps of a test.
@TestPropertySource(properties = "ledger.periods.maintenance-interval=1h")
class PartitionsTest extends IntegrationTest {

    @Autowired Partitions partitions;
    @Autowired PartitionRepository partitionRepository;
    @Autowired LedgerService ledger;
    @Autowired MeterRegistry registry;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    private static final String ANALYZE_AFTER_DOUBLING = "1.0";
    private static final String NOT_SET = "";
    private static final DateTimeFormatter PARTITION_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    private final Instant now = Instant.now();

    @BeforeEach
    void partitionsAsOfTheTestsNow() {
        partitions.maintain(now);
    }

    /** The other tests of this context find the partitions a ledger started now would have. */
    @AfterEach
    void partitionsAsOfNow() {
        var newest = periodOf(Instant.now().minus(offset()).plus(periodsProperties.partitionsAhead())).start();
        for (var table : PartitionedTable.values()) {
            jdbc.sql("DELETE FROM " + PartitionRepository.defaultPartition(table)).update();
            for (var start : partitionRepository.periodStarts(table)) {
                if (start.isAfter(newest)) {
                    tx.executeWithoutResult(status -> partitionRepository.drop(table, start, periodsProperties.lockTimeout()));
                }
            }
        }
        partitions.maintain(Instant.now());
    }

    private Duration offset() {
        return periodsProperties.maintenanceOffset();
    }

    /** The time partition maintenance works from at the test's now. */
    private Instant shifted() {
        return now.minus(offset());
    }

    private Period periodOf(Instant instant) {
        return Period.containing(instant, periodsProperties.length());
    }

    private double gauge(String metric, PartitionedTable table) {
        return registry.get(metric).tag(Partitions.TABLE_TAG, table.tableName()).gauge().value();
    }

    @ParameterizedTest
    @EnumSource(PartitionedTable.class)
    void a_started_ledger_has_a_partition_for_every_period_from_the_oldest_it_holds_to_the_time_ahead(PartitionedTable table) {
        var starts = partitionRepository.periodStarts(table);

        var oldest = periodOf(shifted().minus(periodsProperties.retention())).start();
        var newest = periodOf(shifted().plus(periodsProperties.partitionsAhead())).start();
        assertThat(starts).first().isEqualTo(oldest);
        assertThat(starts).last().isEqualTo(newest);
        assertThat(starts).hasSize((int) (Duration.between(oldest, newest).dividedBy(periodsProperties.length()) + 1));
        var periodsAhead = (int) periodsProperties.partitionsAhead().dividedBy(periodsProperties.length());
        assertThat((int) gauge(Partitions.AHEAD_METRIC, table)).isBetween(periodsAhead - 1, periodsAhead);
    }

    @Test
    void a_ledger_started_with_a_shorter_period_length_than_its_partitions_refuses_to_start_and_drops_none_of_them() {
        var before = partitionRepository.periodStarts(PartitionedTable.TRANSFERS);
        var restarted = startedWith(Duration.ofMinutes(1), offset());

        assertThatThrownBy(restarted::afterPropertiesSet)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(PartitionedTable.TRANSFERS.tableName() + "_p");
        assertThat(partitionRepository.periodStarts(PartitionedTable.TRANSFERS)).isEqualTo(before);
    }

    @Test
    void a_ledger_started_with_a_maintenance_offset_below_zero_or_not_below_the_partitions_ahead_less_a_period_refuses_to_start_and_changes_no_partition() {
        var before = partitionRepository.periodStarts(PartitionedTable.TRANSFERS);
        var p = periodsProperties;

        for (var offset : new Duration[] {Duration.ofMinutes(-1), p.partitionsAhead().minus(p.length())}) {
            assertThatThrownBy(startedWith(p.length(), offset)::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("maintenance-offset " + offset)
                .hasMessageContaining("partitions-ahead " + p.partitionsAhead());
        }
        assertThat(partitionRepository.periodStarts(PartitionedTable.TRANSFERS)).isEqualTo(before);
    }

    private Partitions startedWith(Duration length, Duration offset) {
        var p = periodsProperties;
        var other = new PeriodsProperties(length, p.retention(), p.partitionsAhead(), p.maintenanceInterval(), offset, p.lockTimeout(), p.snapshotRetention(),
            p.unpartitionedDeleteBatch());
        return new Partitions(partitionRepository, other, Clock.fixed(now, ZoneOffset.UTC), tx, new SimpleMeterRegistry());
    }

    @Test
    void maintenance_at_the_same_time_changes_nothing() {
        var before = partitionRepository.periodStarts(PartitionedTable.TRANSFERS);
        var failuresBefore = registry.get(Partitions.FAILURES_METRIC).counter().count();

        partitions.maintain(now);

        assertThat(partitionRepository.periodStarts(PartitionedTable.TRANSFERS)).isEqualTo(before);
        assertThat(registry.get(Partitions.FAILURES_METRIC).counter().count()).isEqualTo(failuresBefore);
    }

    @ParameterizedTest
    @EnumSource(PartitionedTable.class)
    void a_partition_ahead_is_created_once_the_time_less_the_maintenance_offset_reaches_its_start_less_the_time_ahead_not_before(PartitionedTable table) {
        var next = periodOf(shifted().plus(periodsProperties.partitionsAhead())).next();
        var due = next.start().minus(periodsProperties.partitionsAhead()).plus(offset());

        partitions.maintain(due.minusMillis(1));
        assertThat(partitionRepository.periodStarts(table)).doesNotContain(next.start());

        partitions.maintain(due);
        assertThat(partitionRepository.periodStarts(table)).contains(next.start());
    }

    @ParameterizedTest
    @EnumSource(PartitionedTable.class)
    void a_partition_is_dropped_once_its_whole_period_is_older_than_the_retention_plus_the_maintenance_offset_and_the_next_one_stays(PartitionedTable table) {
        var oldest = periodOf(shifted().minus(periodsProperties.retention()));
        assertThat(partitionRepository.periodStarts(table)).contains(oldest.start(), oldest.end());

        partitions.maintain(oldest.end().plus(periodsProperties.retention()).plus(offset()).minusMillis(1));
        assertThat(partitionRepository.periodStarts(table)).contains(oldest.start());

        partitions.maintain(oldest.end().plus(periodsProperties.retention()).plus(offset()));
        assertThat(partitionRepository.periodStarts(table)).doesNotContain(oldest.start()).contains(oldest.end());
    }

    @Test
    void with_no_partition_ahead_a_transfer_is_kept_in_the_default_partition_and_the_metrics_show_it() {
        openBank(2, 1_000);
        var beyondEveryPartition = now.plus(periodsProperties.partitionsAhead()).plus(Duration.ofDays(30));

        assertThat(applyOne(ledger, transferAt(beyondEveryPartition, 1, 2, 100))).isEqualTo(POSTED);
        partitions.measure(beyondEveryPartition);

        assertThat(jdbc.sql("SELECT count(*) FROM transfers_default").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM journal_entries_default").query(Long.class).single()).isEqualTo(2);
        assertThat(gauge(Partitions.AHEAD_METRIC, PartitionedTable.TRANSFERS)).isZero();
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.TRANSFERS)).isEqualTo(1);
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.JOURNAL_ENTRIES)).isEqualTo(2);
        awaitCreditsApplied();
        assertThat(accountRepository.books().balanced()).isTrue();
    }

    @Test
    void a_partition_that_cannot_be_created_is_counted_and_the_ones_after_it_are_created() {
        openBank(2, 1_000);
        var beyond = periodOf(now.plus(periodsProperties.partitionsAhead()).plus(Duration.ofDays(30)));
        // A row in the default partition stands in the way of the partition for its period.
        applyOne(ledger, transferAt(beyond.start().plusSeconds(1), 1, 2, 100));
        var failuresBefore = registry.get(Partitions.FAILURES_METRIC).counter().count();

        partitions.maintain(beyond.start().minus(periodsProperties.partitionsAhead()).plus(periodsProperties.length()).plus(offset()));

        assertThat(partitionRepository.periodStarts(PartitionedTable.TRANSFERS)).doesNotContain(beyond.start()).contains(beyond.end());
        assertThat(registry.get(Partitions.FAILURES_METRIC).counter().count() - failuresBefore).isEqualTo(2);
    }

    @Test
    void rows_of_a_period_whose_partitions_were_dropped_by_hand_stay_outside_the_partitions_only_as_long_as_the_period_is_held() {
        openBank(2, 1_000);
        var current = periodOf(now);
        for (var table : PartitionedTable.values()) {
            tx.executeWithoutResult(status -> partitionRepository.drop(table, current.start(), periodsProperties.lockTimeout()));
        }
        assertThat(applyOne(ledger, transferAt(now, 1, 2, 100))).isEqualTo(POSTED);

        partitions.maintain(now);
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.TRANSFERS)).isEqualTo(1);
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.JOURNAL_ENTRIES)).isEqualTo(2);

        partitions.maintain(current.end().plus(periodsProperties.retention()).plus(offset()).minusMillis(1));
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.TRANSFERS)).isEqualTo(1);
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.JOURNAL_ENTRIES)).isEqualTo(2);

        partitions.maintain(current.end().plus(periodsProperties.retention()).plus(offset()));
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.TRANSFERS)).isZero();
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC, PartitionedTable.JOURNAL_ENTRIES)).isZero();
    }

    @ParameterizedTest
    @EnumSource(PartitionedTable.class)
    void a_new_partition_and_one_created_ahead_without_it_are_analyzed_only_after_their_rows_doubled(PartitionedTable table) {
        var ahead = periodOf(shifted().plus(periodsProperties.partitionsAhead()));
        var next = ahead.next();
        tx.executeWithoutResult(status -> partitionRepository.drop(table, ahead.start(), periodsProperties.lockTimeout()));
        jdbc.sql("CREATE TABLE %s PARTITION OF %s FOR VALUES FROM ('%s') TO ('%s')"
            .formatted(partitionName(table, ahead.start()), table.tableName(), ahead.start(), ahead.end())).update();
        assertThat(analyzeScale(table, ahead.start())).isEqualTo(NOT_SET);

        partitions.maintain(next.start().minus(periodsProperties.partitionsAhead()).plus(offset()));

        assertThat(analyzeScale(table, ahead.start())).isEqualTo(ANALYZE_AFTER_DOUBLING);
        assertThat(analyzeScale(table, next.start())).isEqualTo(ANALYZE_AFTER_DOUBLING);
    }

    @Test
    void without_a_database_connection_a_partition_and_the_rows_outside_partitions_of_every_table_are_counted_as_failures_and_the_rest_of_the_maintenance_runs() {
        var withoutCurrent = mock(PartitionRepository.class);
        for (var table : PartitionedTable.values()) {
            var starts = new ArrayList<>(partitionRepository.periodStarts(table));
            starts.remove(periodOf(now).start());
            when(withoutCurrent.periodStarts(table)).thenReturn(starts);
            when(withoutCurrent.deleteUnpartitionedBefore(eq(table), any(), anyInt())).thenThrow(new CannotCreateTransactionException("database down"));
        }
        var down = mock(PlatformTransactionManager.class);
        when(down.getTransaction(any())).thenThrow(new CannotCreateTransactionException("database down"));
        var registry = new SimpleMeterRegistry();
        var withoutDatabase = new Partitions(withoutCurrent, periodsProperties, Clock.fixed(now, ZoneOffset.UTC), new TransactionTemplate(down), registry);

        withoutDatabase.maintain(now);

        assertThat(registry.get(Partitions.FAILURES_METRIC).counter().count()).isEqualTo(2 * PartitionedTable.values().length);
        for (var table : PartitionedTable.values()) {
            verify(withoutCurrent).rowsOutsidePartitions(table);
        }
    }

    private static String partitionName(PartitionedTable table, Instant periodStart) {
        return table.tableName() + "_p" + PARTITION_TIME.format(periodStart);
    }

    private String analyzeScale(PartitionedTable table, Instant periodStart) {
        return jdbc.sql(
            """
            SELECT coalesce(o.option_value, :notSet)
            FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN LATERAL pg_options_to_table(c.reloptions) o ON o.option_name = 'autovacuum_analyze_scale_factor'
            WHERE c.relname = :name AND n.nspname = current_schema()
            """)
            .param("name", partitionName(table, periodStart))
            .param("notSet", NOT_SET)
            .query(String.class)
            .single();
    }
}
