package com.ledgerlab.generator.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerlab.generator.IntegrationTest;
import com.ledgerlab.generator.bank.StatementLine;
import com.ledgerlab.generator.bank.TransferStatus;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class StatementComparisonTest extends IntegrationTest {

    private static final String PARALLEL_WORKERS = "SELECT current_setting('max_parallel_workers_per_gather')";

    @Autowired DataSource dataSource;

    private static JdbcTemplate on(Connection connection) {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    private StatementComparison comparison(Connection connection) {
        return new StatementComparison(connection, props.reconciliation().statementTimeout(), props.reconciliation().workMem());
    }

    private static StatementLine line(UUID transferId) {
        return new StatementLine(transferId, 1, 2, 100, TransferStatus.POSTED, null);
    }

    @Test
    void a_comparison_runs_without_parallel_workers_and_gives_the_connection_back_to_the_pool_with_the_default() throws Exception {
        try (var connection = dataSource.getConnection()) {
            var before = on(connection).queryForObject(PARALLEL_WORKERS, String.class);

            var comparison = comparison(connection);
            try {
                assertThat(on(connection).queryForObject(PARALLEL_WORKERS, String.class)).isEqualTo("0");
            } finally {
                comparison.close();
            }

            assertThat(on(connection).queryForObject(PARALLEL_WORKERS, String.class)).isEqualTo(before).isNotEqualTo("0");
        }
    }

    @Test
    void a_statement_line_listed_twice_is_taken_in_and_refused_by_the_index_built_after_the_load() throws Exception {
        var twice = UUID.randomUUID();
        try (var connection = dataSource.getConnection(); var comparison = comparison(connection)) {
            comparison.add(List.of(line(twice), line(UUID.randomUUID())));
            comparison.add(List.of(line(twice)));

            assertThatThrownBy(comparison::index).isInstanceOf(DuplicateKeyException.class);
        }
    }

    @Test
    void a_statement_without_repeats_is_indexed() throws Exception {
        try (var connection = dataSource.getConnection(); var comparison = comparison(connection)) {
            comparison.add(List.of(line(UUID.randomUUID()), line(UUID.randomUUID())));

            comparison.index();

            assertThat(on(connection).queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename = 'statement_lines'", Long.class)).isEqualTo(1);
        }
    }
}
