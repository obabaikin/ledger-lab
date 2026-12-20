package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ledgerlab.ledger.domain.Period;
import com.ledgerlab.ledger.service.Partitions;
import com.ledgerlab.ledger.service.SnapshotCleanup;
import com.ledgerlab.ledger.service.SnapshotCleanupProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(OutputCaptureExtension.class)
class SnapshotCleanupTest extends IntegrationTest {

    private static final int EXPIRED_PERIODS = 30;
    private static final Duration HOLDS_THE_RUN_WHILE_THE_OTHER_TRIES = Duration.ofMillis(500);

    @Autowired SnapshotCleanup cleanup;
    @Autowired SnapshotCleanupProperties props;
    @Autowired PlatformTransactionManager transactions;
    @Autowired Clock clock;
    @Autowired JdbcClient jdbc;

    private final Instant now = Instant.now();
    private Instant oldestHeld;
    private List<Instant> expired;

    @BeforeEach
    void thirtyExpiredPeriodsTheOldestHeldAndTheOneAfterIt() {
        oldestHeld = Period.containing(now.minus(periodsProperties.snapshotRetention()), periodsProperties.length()).start();
        expired = new ArrayList<>();
        for (var i = EXPIRED_PERIODS; i > 0; i--) {
            expired.add(oldestHeld.minus(periodsProperties.length().multipliedBy(i)));
        }
        for (var start : Stream.concat(expired.stream(), Stream.of(oldestHeld, next())).toList()) {
            jdbc.sql("INSERT INTO account_snapshots (period_start, account_no, balance_cents) VALUES (:start, 1, 0)")
                .param("start", Timestamp.from(start)).update();
            jdbc.sql("INSERT INTO period_checks (period_start, started_at, made_at, report) VALUES (:start, now(), now(), '{}')")
                .param("start", Timestamp.from(start)).update();
        }
    }

    private Instant next() {
        return oldestHeld.plus(periodsProperties.length());
    }

    /** The periods a run of chunks leaves of the expired ones, oldest first. */
    private List<Instant> expiredAfter(int chunks) {
        var periodsPerChunk = (int) props.chunk().dividedBy(periodsProperties.length());
        return expired.subList(Math.min(chunks * periodsPerChunk, expired.size()), expired.size());
    }

    private List<Instant> snapshotStarts() {
        return starts("SELECT period_start FROM account_snapshots ORDER BY period_start");
    }

    private List<Instant> checkStarts() {
        return starts("SELECT period_start FROM period_checks ORDER BY period_start");
    }

    private List<Instant> starts(String query) {
        return jdbc.sql(query).query(Timestamp.class).list().stream().map(Timestamp::toInstant).toList();
    }

    private List<Instant> with(List<Instant> expiredLeft) {
        return Stream.concat(expiredLeft.stream(), Stream.of(oldestHeld, next())).toList();
    }

    @Test
    void a_run_deletes_the_oldest_balances_and_checks_in_chunks_up_to_its_limit_the_next_the_rest_and_keeps_those_of_the_retention() {
        assertThat(cleanup.cleanUp(now)).isEqualTo(props.chunksPerRun());
        assertThat(snapshotStarts()).isEqualTo(with(expiredAfter(props.chunksPerRun())));
        assertThat(checkStarts()).isEqualTo(with(expiredAfter(props.chunksPerRun())));

        cleanup.cleanUp(now);
        assertThat(snapshotStarts()).containsExactly(oldestHeld, next());
        assertThat(checkStarts()).containsExactly(oldestHeld, next());
    }

    @Test
    void a_run_with_nothing_to_delete_keeps_everything_held() {
        cleanup.cleanUp(now);
        cleanup.cleanUp(now);

        assertThat(cleanup.cleanUp(now)).isOne();
        assertThat(snapshotStarts()).containsExactly(oldestHeld, next());
    }

    @Test
    void a_run_that_deletes_logs_one_line_and_a_run_with_nothing_to_delete_logs_none(CapturedOutput output) {
        cleanup.cleanUp(now);
        assertThat(deletedLines(output)).isOne();

        cleanup.cleanUp(now);
        var afterEverythingExpiredIsDeleted = deletedLines(output);

        assertThat(cleanup.cleanUp(now)).isOne();
        assertThat(deletedLines(output)).isEqualTo(afterEverythingExpiredIsDeleted);
    }

    @Test
    void a_run_that_deletes_only_expired_checks_without_balances_logs_one_line(CapturedOutput output) {
        cleanup.cleanUp(now);
        cleanup.cleanUp(now);
        var beforeTheChecks = deletedLines(output);
        jdbc.sql("INSERT INTO period_checks (period_start, started_at, made_at, report) VALUES (:start, now(), now(), '{}')")
            .param("start", Timestamp.from(expired.getFirst())).update();

        cleanup.cleanUp(now);

        assertThat(checkStarts()).containsExactly(oldestHeld, next());
        assertThat(deletedLines(output)).isEqualTo(beforeTheChecks + 1);
    }

    private static long deletedLines(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("Deleted the balances and checks")).count();
    }

    @Test
    void of_two_instances_running_at_once_one_deletes_and_the_other_skips_its_run() throws Exception {
        var slow = new SnapshotCleanup(periodRepository, periodsProperties,
            new SnapshotCleanupProperties(props.chunk(), props.chunksPerRun(), HOLDS_THE_RUN_WHILE_THE_OTHER_TRIES), clock, transactions, new SimpleMeterRegistry());
        var first = CompletableFuture.supplyAsync(() -> slow.cleanUp(now));
        await().atMost(Duration.ofSeconds(10)).until(() -> snapshotStarts().size() < EXPIRED_PERIODS + 2);

        assertThat(cleanup.cleanUp(now)).isZero();

        assertThat(first.get()).isEqualTo(props.chunksPerRun());
        assertThat(snapshotStarts()).isEqualTo(with(expiredAfter(props.chunksPerRun())));
    }

    @Test
    void a_run_without_a_database_connection_logs_a_warning_counts_a_failure_and_deletes_nothing(CapturedOutput output) {
        var down = mock(PlatformTransactionManager.class);
        when(down.getTransaction(any())).thenThrow(new CannotCreateTransactionException("database down"));
        var registry = new SimpleMeterRegistry();
        var withoutDatabase = new SnapshotCleanup(periodRepository, periodsProperties, props, clock, down, registry);

        assertThat(withoutDatabase.cleanUp(now)).isZero();

        assertThat(registry.get(Partitions.FAILURES_METRIC).counter().count()).isOne();
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains("Could not delete the balances and checks"))).hasSize(1);
        assertThat(snapshotStarts()).isEqualTo(with(expired));
    }
}
