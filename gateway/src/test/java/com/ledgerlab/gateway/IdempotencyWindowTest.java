package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ledgerlab.gateway.persistence.TransferRepository;
import com.ledgerlab.gateway.service.ExpiredKeys;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

class IdempotencyWindowTest extends IntegrationTest {

    private static final Duration MARGIN = Duration.ofMinutes(1);
    private static final int BATCH_AS_IN_PRODUCTION = 10_000;
    private static final int KEYS_FOR_THE_PLAN = 100_000;
    private static final Duration LOCK_WAIT = Duration.ofSeconds(10);

    @Autowired ExpiredKeys expiredKeys;
    @Autowired MeterRegistry registry;
    @Autowired TransferRepository transferRepository;
    @Autowired JdbcClient jdbc;
    @Autowired DataSource dataSource;

    private Instant justInsideTheWindow() {
        return Instant.now().minus(props.periods().retention()).plus(MARGIN);
    }

    private Instant justPastTheWindow() {
        return Instant.now().minus(props.periods().retention()).minus(MARGIN);
    }

    private Instant keysSince() {
        return Instant.now().minus(props.periods().retention());
    }

    private void insertKeysInOrderFrom(Instant first, int count) {
        jdbcTemplate.update(
            "INSERT INTO transfer_keys (transfer_id, accepted_at) SELECT gen_random_uuid(), CAST(? AS timestamptz) + i * interval '1 millisecond' FROM generate_series(1, ?) i",
            Timestamp.from(first), count);
    }

    private long cleanupsWaitingOnALock() {
        return jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'DELETE FROM transfer_keys%'", Long.class);
    }

    private long keys(UUID transferId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM transfer_keys WHERE transfer_id = ?", Long.class, transferId);
    }

    @Test
    void a_key_still_inside_the_window_gets_the_first_answer() {
        var acceptedAt = justInsideTheWindow();
        var transferId = acceptedAt(acceptedAt);

        var repeated = submit(body(transferId));

        assertThat(repeated.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(Instant.parse((String) repeated.getBody().get("acceptedAt"))).isEqualTo(storedAcceptedAt(transferId));
        assertThat(Duration.between(acceptedAt, storedAcceptedAt(transferId)).abs()).isLessThan(Duration.ofMillis(1));
        assertThat(transferRows(transferId)).isEqualTo(1);
        assertThat(status(transferId).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    @DisplayName("the same key after the window is taken as a new transfer, whether or not the old key was deleted yet")
    void the_same_key_after_the_window_is_taken_as_a_new_transfer_whether_or_not_the_old_key_was_deleted_yet() {
        var before = Instant.now();
        var transferId = acceptedAt(justPastTheWindow());
        assertThat(status(transferId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var again = submit(body(transferId, 5, 6, 777));

        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(Instant.parse((String) again.getBody().get("acceptedAt"))).isAfterOrEqualTo(before.minusSeconds(1));
        assertThat(keys(transferId)).isEqualTo(1);
        assertThat(transferRows(transferId)).isEqualTo(2);
        assertThat(status(transferId).getBody().get("acceptedAt")).isEqualTo(again.getBody().get("acceptedAt"));
        assertThat(submit(body(transferId, 5, 6, 777)).getBody().get("acceptedAt")).isEqualTo(again.getBody().get("acceptedAt"));
    }

    @Test
    void keys_older_than_the_window_are_deleted_and_younger_ones_stay() {
        var old = acceptedAt(justPastTheWindow());
        var alsoOld = acceptedAt(justPastTheWindow().minus(MARGIN));
        var young = acceptedAt(justInsideTheWindow());

        var deleted = expiredKeys.delete(Instant.now());

        assertThat(deleted).isEqualTo(2);
        assertThat(keys(old) + keys(alsoOld)).isZero();
        assertThat(keys(young)).isEqualTo(1);
    }

    @Test
    void more_expired_keys_than_one_statement_takes_are_all_deleted() {
        var count = props.periods().keyCleanupBatch() * 2 + 1;
        for (var i = 0; i < count; i++) {
            acceptedAt(justPastTheWindow());
        }

        assertThat(expiredKeys.delete(Instant.now())).isEqualTo(count);
    }

    @Test
    void a_cleanup_records_its_time_and_counts_the_keys_it_deleted() {
        acceptedAt(justPastTheWindow());
        acceptedAt(justPastTheWindow());
        acceptedAt(justInsideTheWindow());
        var cleanups = registry.get(ExpiredKeys.CLEANUP_METRIC).timer().count();
        var deletedBefore = registry.get(ExpiredKeys.DELETED_METRIC).counter().count();

        var deleted = expiredKeys.delete(Instant.now());

        assertThat(registry.get(ExpiredKeys.CLEANUP_METRIC).timer().count()).isEqualTo(cleanups + 1);
        assertThat(registry.get(ExpiredKeys.DELETED_METRIC).counter().count() - deletedBefore).isEqualTo((double) deleted).isEqualTo(2);
    }

    @Test
    void cleanup_deletes_at_most_a_batch_of_keys_older_than_the_window_and_keeps_newer_ones() {
        var oldest = acceptedAt(justPastTheWindow().minus(MARGIN));
        var old = acceptedAt(justPastTheWindow());
        var alsoOld = acceptedAt(justPastTheWindow());
        var young = acceptedAt(justInsideTheWindow());

        var deleted = transferRepository.deleteKeysBefore(keysSince(), 2);

        assertThat(deleted).isEqualTo(2);
        assertThat(keys(oldest) + keys(old) + keys(alsoOld)).isEqualTo(1);
        assertThat(keys(young)).isEqualTo(1);
    }

    @Test
    void a_key_taken_anew_after_it_was_selected_stays() throws Exception {
        var transferId = acceptedAt(justPastTheWindow());
        var keysSince = keysSince();
        try (var submission = dataSource.getConnection()) {
            submission.setAutoCommit(false);
            try (var takeAnew = submission.prepareStatement("UPDATE transfer_keys SET accepted_at = clock_timestamp() WHERE transfer_id = ?")) {
                takeAnew.setObject(1, transferId);
                takeAnew.executeUpdate();
            }
            var cleanup = CompletableFuture.supplyAsync(() -> transferRepository.deleteKeysBefore(keysSince, BATCH_AS_IN_PRODUCTION));
            await().atMost(LOCK_WAIT).until(() -> cleanupsWaitingOnALock() == 1);

            submission.commit();

            assertThat(cleanup.get(LOCK_WAIT.toSeconds(), TimeUnit.SECONDS)).isZero();
        }
        assertThat(keys(transferId)).isEqualTo(1);
    }

    @Test
    void cleanup_finds_old_keys_through_the_accepted_at_index_even_when_statistics_count_most_keys_as_old() {
        jdbcTemplate.execute("ALTER TABLE transfer_keys SET (autovacuum_enabled = false)");
        try {
            insertKeysInOrderFrom(justPastTheWindow().minus(Duration.ofHours(1)), KEYS_FOR_THE_PLAN);
            jdbcTemplate.execute("ANALYZE transfer_keys");
            jdbcTemplate.update("DELETE FROM transfer_keys");
            acceptedAt(justPastTheWindow());
            insertKeysInOrderFrom(justInsideTheWindow(), KEYS_FOR_THE_PLAN);

            var plan = String.join("\n", jdbc.sql("EXPLAIN " + TransferRepository.DELETE_KEYS_BEFORE)
                .param("keysSince", Timestamp.from(keysSince()))
                .param("limit", BATCH_AS_IN_PRODUCTION)
                .query(String.class)
                .list());

            assertThat(plan).contains("Index Scan using transfer_keys_accepted_idx", "Index Cond: (accepted_at <").doesNotContain("Seq Scan");
        } finally {
            jdbcTemplate.execute("ALTER TABLE transfer_keys RESET (autovacuum_enabled)");
            jdbcTemplate.update("DELETE FROM transfer_keys");
            jdbcTemplate.execute("ANALYZE transfer_keys");
        }
    }
}
