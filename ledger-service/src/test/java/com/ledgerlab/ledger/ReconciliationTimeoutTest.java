package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerlab.ledger.api.PeriodController;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

@AutoConfigureTestRestTemplate
@TestPropertySource(
    properties = {
        "ledger.reconciliation.count-statement-timeout=500ms",
        // One pooled connection: the reconciliation and the check after it share it.
        "spring.datasource.hikari.maximum-pool-size=1",
        // The outbox poll reads transfers: on the test's lock it would wait holding that one connection.
        "ledger.results.publish-interval=1h",
        // Partition maintenance locks the table too.
        "ledger.periods.maintenance-interval=1h",
    })
class ReconciliationTimeoutTest extends IntegrationTest {

    private static final String SERVER_DEFAULT = "0";

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired JdbcConnectionDetails database;

    @Test
    void a_reconciliation_stuck_on_a_lock_answers_503_and_leaves_no_query_behind() throws SQLException {

        try (var lockHolder = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword())) {
            lockHolder.setAutoCommit(false);
            try (var statement = lockHolder.createStatement()) {
                // Ends the lock even if the reconciliation never times out, so a regression fails instead of hanging.
                statement.execute("SET idle_in_transaction_session_timeout = '10s'");
                statement.execute("LOCK TABLE ledger.transfers IN ACCESS EXCLUSIVE MODE");
            }
            try {
                var response = http.getForEntity("/internal/periods/" + period.start() + "/reconciliation", Map.class);

                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(response.getBody().get("error")).isEqualTo(PeriodController.STATEMENT_TIMEOUT);
                assertThat(activeReconciliationQueries(lockHolder)).isZero();
            } finally {
                lockHolder.rollback();
            }
        }
    }

    @Test
    @DisplayName("the statement timeout ends with the reconciliation's transaction")
    void the_statement_timeout_ends_with_the_reconciliations_transaction() {

        var response = http.getForEntity("/internal/periods/" + period.start() + "/reconciliation", Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.sql("SHOW statement_timeout").query(String.class).single()).isEqualTo(SERVER_DEFAULT);
    }

    private static Connection lockHolder(JdbcConnectionDetails database) throws SQLException {
        var connection = DriverManager.getConnection(database.getJdbcUrl(), database.getUsername(), database.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    @AutoConfigureTestRestTemplate
    @TestPropertySource(
        properties = {
            "ledger.reconciliation.books-statement-timeout=500ms",
            "ledger.reconciliation.count-statement-timeout=10s",
        })
    static class EachWithItsOwnLimit extends IntegrationTest {

        private static final Duration BOOKS_LIMIT = Duration.ofMillis(500);
        private static final Duration COUNT_LIMIT = Duration.ofSeconds(10);
        private static final String LOCK_RELEASED_AFTER = "1500ms";

        @Autowired TestRestTemplate http;
        @Autowired JdbcConnectionDetails database;

        @Test
        void a_count_that_takes_longer_than_the_books_limit_is_answered() throws SQLException {

            try (var lockHolder = lockHolder(database);
                var statement = lockHolder.createStatement()) {
                // The server ends the lock holder's session after this long idle, and its lock with it.
                statement.execute("SET idle_in_transaction_session_timeout = '" + LOCK_RELEASED_AFTER + "'");
                statement.execute("LOCK TABLE ledger.transfers IN ACCESS EXCLUSIVE MODE");
                var started = System.nanoTime();

                var response = http.getForEntity("/internal/periods/" + period.start() + "/reconciliation", Map.class);

                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(BOOKS_LIMIT);
            }
        }

        @Test
        void books_stuck_on_a_lock_answer_503_within_their_own_limit() throws SQLException {

            try (var lockHolder = lockHolder(database)) {
                try (var statement = lockHolder.createStatement()) {
                    // Ends the lock even if the books never time out, so a regression fails instead of hanging.
                    statement.execute("SET idle_in_transaction_session_timeout = '20s'");
                    statement.execute("LOCK TABLE ledger.accounts IN ACCESS EXCLUSIVE MODE");
                }
                try {
                    var started = System.nanoTime();

                    var response = http.getForEntity("/internal/books", Map.class);

                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(response.getBody().get("error")).isEqualTo(PeriodController.STATEMENT_TIMEOUT);
                    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(COUNT_LIMIT);
                } finally {
                    lockHolder.rollback();
                }
            }
        }
    }

    private static int activeReconciliationQueries(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(
            "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE '%FROM transfers%' AND pid <> pg_backend_pid()");
            var rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
