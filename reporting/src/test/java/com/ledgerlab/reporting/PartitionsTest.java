package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ledgerlab.common.RejectReason;
import com.ledgerlab.reporting.domain.Period;
import com.ledgerlab.reporting.persistence.PartitionRepository;
import com.ledgerlab.reporting.persistence.SecondStatsRepository;
import com.ledgerlab.reporting.service.Partitions;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// The schedule would create and drop partitions between the steps of a test.
@TestPropertySource(properties = "reporting.periods.maintenance-interval=1h")
class PartitionsTest extends IntegrationTest {

    @Autowired Partitions partitions;
    @Autowired PartitionRepository partitionRepository;
    @Autowired SecondStatsRepository secondStats;
    @Autowired MeterRegistry registry;

    private final Instant now = Instant.now();

    @BeforeEach
    void partitionsAsOfTheTestsNow() {
        partitions.maintain(now);
    }

    /** The other tests of this context find the partitions a service started now would have. */
    @AfterEach
    void partitionsAsOfNow() {
        var newest = periodOf(Instant.now().minus(offset()).plus(props.periods().partitionsAhead())).start();
        jdbcTemplate.update("DELETE FROM " + PartitionRepository.DEFAULT_PARTITION);
        for (var start : partitionRepository.periodStarts()) {
            if (start.isAfter(newest)) {
                tx.executeWithoutResult(status -> partitionRepository.drop(start, props.periods().lockTimeout()));
            }
        }
        partitions.maintain(Instant.now());
    }

    private Duration offset() {
        return props.periods().maintenanceOffset();
    }

    /** The time partition maintenance works from at the test's now. */
    private Instant shifted() {
        return now.minus(offset());
    }

    private Period periodOf(Instant instant) {
        return Period.containing(instant, props.periods().length());
    }

    private double gauge(String metric) {
        return registry.get(metric).gauge().value();
    }

    private double failures() {
        return registry.get(Partitions.FAILURES_METRIC).counter().count();
    }

    @Test
    void a_service_started_with_a_shorter_period_length_than_its_partitions_refuses_to_start_and_drops_none_of_them() {
        var before = partitionRepository.periodStarts();
        var restarted = startedWith(Duration.ofMinutes(1), offset());

        assertThatThrownBy(restarted::afterPropertiesSet)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(PartitionRepository.TABLE + "_p");
        assertThat(partitionRepository.periodStarts()).isEqualTo(before);
    }

    @Test
    void a_service_started_with_a_maintenance_offset_below_zero_or_not_below_the_partitions_ahead_less_a_period_refuses_to_start_and_changes_no_partition() {
        var before = partitionRepository.periodStarts();
        var q = props.periods();

        for (var offset : new Duration[] {Duration.ofMinutes(-1), q.partitionsAhead().minus(q.length())}) {
            assertThatThrownBy(startedWith(q.length(), offset)::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("maintenance-offset " + offset)
                .hasMessageContaining("partitions-ahead " + q.partitionsAhead());
        }
        assertThat(partitionRepository.periodStarts()).isEqualTo(before);
    }

    private Partitions startedWith(Duration length, Duration offset) {
        var q = props.periods();
        var other = new ReportingProperties(props.transfersTopic(), props.resultsTopic(), props.consumer(),
            new ReportingProperties.Periods(length, q.retention(), q.partitionsAhead(), q.maintenanceInterval(), offset, q.lockTimeout()));
        return new Partitions(partitionRepository, secondStats, other, Clock.fixed(now, ZoneOffset.UTC), tx, new SimpleMeterRegistry());
    }

    @Test
    void a_started_service_has_a_partition_for_every_period_from_the_oldest_it_holds_to_the_time_ahead() {
        var starts = partitionRepository.periodStarts();

        var oldest = periodOf(shifted().minus(props.periods().retention())).start();
        var newest = periodOf(shifted().plus(props.periods().partitionsAhead())).start();
        assertThat(starts).first().isEqualTo(oldest);
        assertThat(starts).last().isEqualTo(newest);
        assertThat(starts).hasSize((int) (Duration.between(oldest, newest).dividedBy(props.periods().length()) + 1));
        var periodsAhead = (int) props.periods().partitionsAhead().dividedBy(props.periods().length());
        assertThat((int) gauge(Partitions.AHEAD_METRIC)).isBetween(periodsAhead - 1, periodsAhead);
    }

    @Test
    void maintenance_at_the_same_time_changes_nothing() {
        var before = partitionRepository.periodStarts();
        var failuresBefore = failures();

        partitions.maintain(now);

        assertThat(partitionRepository.periodStarts()).isEqualTo(before);
        assertThat(failures()).isEqualTo(failuresBefore);
    }

    @Test
    void a_partition_ahead_is_created_once_the_time_less_the_maintenance_offset_reaches_its_start_less_the_time_ahead_not_before() {
        var next = periodOf(shifted().plus(props.periods().partitionsAhead())).next();
        var due = next.start().minus(props.periods().partitionsAhead()).plus(offset());

        partitions.maintain(due.minusMillis(1));
        assertThat(partitionRepository.periodStarts()).doesNotContain(next.start());

        partitions.maintain(due);
        assertThat(partitionRepository.periodStarts()).contains(next.start());
    }

    @Test
    void a_partition_is_dropped_once_its_whole_period_is_older_than_the_retention_plus_the_maintenance_offset_and_the_next_one_stays() {
        var oldest = periodOf(shifted().minus(props.periods().retention()));
        assertThat(partitionRepository.periodStarts()).contains(oldest.start(), oldest.end());

        partitions.maintain(oldest.end().plus(props.periods().retention()).plus(offset()).minusMillis(1));
        assertThat(partitionRepository.periodStarts()).contains(oldest.start());

        partitions.maintain(oldest.end().plus(props.periods().retention()).plus(offset()));
        assertThat(partitionRepository.periodStarts()).doesNotContain(oldest.start()).contains(oldest.end());
    }

    @Test
    void the_numbers_of_a_period_go_with_its_partition_and_the_next_period_keeps_its_own() {
        var oldest = periodOf(shifted().minus(props.periods().retention()));
        var inOldest = command(100, oldest.end().minusSeconds(1));
        var inNext = command(100, oldest.end());
        store(inOldest, inNext);
        store(rejected(inOldest, RejectReason.BLOCKED_ACCOUNT, oldest.end()), rejected(inNext, RejectReason.BLOCKED_ACCOUNT, oldest.end()));
        assertThat(seconds.sum(oldest).accepted()).isEqualTo(1);

        // Partway through a period, as maintenance always runs: the oldest period still held keeps all its seconds.
        partitions.maintain(oldest.end().plus(props.periods().retention()).plus(offset()).plus(props.periods().length().dividedBy(2)));

        assertThat(seconds.sum(oldest).accepted()).isZero();
        assertThat(seconds.sum(oldest).rejectionsByReason()).isEmpty();
        assertThat(seconds.sum(oldest.next()).accepted()).isEqualTo(1);
        assertThat(seconds.sum(oldest.next()).rejectionsByReason()).containsExactly(entry(RejectReason.BLOCKED_ACCOUNT.name(), 1L));
    }

    @Test
    @DisplayName("an event read after its partition was dropped is kept outside the partitions only until the next maintenance")
    void an_event_read_after_its_partition_was_dropped_is_kept_outside_the_partitions_only_until_the_next_maintenance() {
        var oldest = periodOf(shifted().minus(props.periods().retention()));
        var tooLate = command(100, oldest.start().minusSeconds(1));
        var held = command(100, oldest.start());
        var beyondEveryPartition = command(100, now.plus(props.periods().partitionsAhead()).plus(Duration.ofDays(30)));
        store(tooLate, held, beyondEveryPartition);
        assertThat(defaultPartitionRows()).isEqualTo(2);

        partitions.maintain(now);

        assertThat(defaultPartitionRows()).isEqualTo(1);
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC)).isEqualTo(1);
        assertThat(seconds.sum(oldest.previous()).accepted()).isZero();
        assertThat(seconds.sum(oldest).accepted()).isEqualTo(1);
    }

    private long defaultPartitionRows() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + PartitionRepository.DEFAULT_PARTITION, Long.class);
    }

    @Test
    void with_no_partition_ahead_a_transfer_is_kept_in_the_default_partition_and_the_metrics_show_it() {
        var beyondEveryPartition = now.plus(props.periods().partitionsAhead()).plus(Duration.ofDays(30));

        var transfer = command(100, beyondEveryPartition);
        store(transfer);
        partitions.measure(beyondEveryPartition);

        assertThat(jdbcTemplate.queryForObject(
            "SELECT count(*) FROM " + PartitionRepository.DEFAULT_PARTITION + " WHERE transfer_id = ?", Long.class, transfer.transferId()))
            .isEqualTo(1);
        assertThat(seconds.sum(periodOf(beyondEveryPartition)).accepted()).isEqualTo(1);
        assertThat(gauge(Partitions.AHEAD_METRIC)).isZero();
        assertThat(gauge(Partitions.UNPARTITIONED_ROWS_METRIC)).isEqualTo(1);
    }

    @Test
    void a_partition_that_cannot_be_created_is_counted_and_the_ones_after_it_are_created() {
        var beyond = periodOf(now.plus(props.periods().partitionsAhead()).plus(Duration.ofDays(30)));
        // A row in the default partition stands in the way of the partition for its period.
        store(command(100, beyond.start().plusSeconds(1)));
        var failuresBefore = failures();

        partitions.maintain(beyond.start().minus(props.periods().partitionsAhead()).plus(props.periods().length()).plus(offset()));

        assertThat(partitionRepository.periodStarts()).doesNotContain(beyond.start()).contains(beyond.end());
        assertThat(failures() - failuresBefore).isEqualTo(1);
    }

    @Test
    void a_new_partition_and_one_created_ahead_before_the_setting_both_wait_for_their_rows_to_double_before_autoanalyze() {
        var createdAhead = periodOf(shifted().plus(props.periods().partitionsAhead()));
        jdbcTemplate.execute("ALTER TABLE %s RESET (autovacuum_analyze_scale_factor)".formatted(PartitionRepository.name(createdAhead.start())));
        var next = createdAhead.next();

        partitions.maintain(next.start().minus(props.periods().partitionsAhead()).plus(offset()));

        assertThat(partitionRepository.periodStarts()).contains(next.start());
        assertThat(reloptions(createdAhead.start())).contains(PartitionRepository.ANALYZE_SCALE_FACTOR_OPTION);
        assertThat(reloptions(next.start())).contains(PartitionRepository.ANALYZE_SCALE_FACTOR_OPTION);
    }

    @Test
    void the_current_partition_created_before_the_setting_is_left_without_it() {
        var current = periodOf(now);
        jdbcTemplate.execute("ALTER TABLE %s RESET (autovacuum_analyze_scale_factor)".formatted(PartitionRepository.name(current.start())));

        partitions.maintain(now);

        assertThat(reloptions(current.start())).doesNotContain(PartitionRepository.ANALYZE_SCALE_FACTOR_OPTION);
    }

    @Test
    void without_a_database_connection_a_partition_and_the_expired_numbers_are_counted_as_failures_and_the_rest_of_the_maintenance_runs() {
        var starts = new ArrayList<>(partitionRepository.periodStarts());
        starts.remove(periodOf(now).start());
        var withoutCurrent = mock(PartitionRepository.class);
        when(withoutCurrent.periodStarts()).thenReturn(starts);
        var down = mock(PlatformTransactionManager.class);
        when(down.getTransaction(any())).thenThrow(new CannotCreateTransactionException("database down"));
        var registry = new SimpleMeterRegistry();
        var withoutDatabase = new Partitions(withoutCurrent, secondStats, props, Clock.fixed(now, ZoneOffset.UTC), new TransactionTemplate(down), registry);

        withoutDatabase.maintain(now);

        assertThat(registry.get(Partitions.FAILURES_METRIC).counter().count()).isEqualTo(2);
        verify(withoutCurrent).rowsOutsidePartitions();
    }

    private List<String> reloptions(Instant periodStart) {
        return jdbcTemplate.queryForList(
            "SELECT unnest(reloptions) FROM pg_class WHERE relname = ? AND relnamespace = to_regnamespace(current_schema())",
            String.class, PartitionRepository.name(periodStart));
    }
}
