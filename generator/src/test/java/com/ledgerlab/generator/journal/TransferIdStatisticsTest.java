package com.ledgerlab.generator.journal;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerlab.generator.IntegrationTest;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The journal on the server was full when the migration came: the test fills one in a schema of its own first. */
class TransferIdStatisticsTest extends IntegrationTest {

    private static final String SCHEMA = "statistics_check";
    private static final String BEFORE_STATISTICS = "5";
    private static final int ROWS = 2_000;
    private static final int DISTINCT_IDS = 100;
    private static final int PLANNER_DEFAULT_GROUPS = 200;

    @Autowired DataSource dataSource;

    private Flyway migrations(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(SCHEMA).defaultSchema(SCHEMA).target(target).load();
    }

    @AfterEach
    void dropSchema() {
        jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @Test
    void migrated_over_a_filled_journal_each_parent_counts_every_transfer_id_as_distinct_and_plans_a_group_per_row_not_the_default() {
        migrations(BEFORE_STATISTICS).migrate();
        var ids = new ArrayList<UUID>();
        for (var i = 0; i < DISTINCT_IDS; i++) {
            ids.add(UUID.randomUUID());
        }
        var start = lastEndedPeriod().start();
        var rows = new ArrayList<Object[]>();
        for (var i = 0; i < ROWS; i++) {
            rows.add(new Object[] {Timestamp.from(start.plusMillis(i)), ids.get(i % DISTINCT_IDS)});
        }
        jdbcTemplate.batchUpdate("INSERT INTO " + SCHEMA + ".intents (sent_at, transfer_id, from_account, to_account, amount_cents) VALUES (?, ?, 1, 2, 100)", rows);
        jdbcTemplate.batchUpdate("INSERT INTO " + SCHEMA + ".outcomes (sent_at, transfer_id, outcome) VALUES (?, ?, '" + JournalOutcome.FAILED + "')", rows);

        migrations("latest").migrate();

        for (var table : PartitionedTable.values()) {
            var parent = SCHEMA + "." + table.tableName();
            assertThat(jdbcTemplate.queryForObject(
                "SELECT n_distinct FROM pg_stats WHERE schemaname = ? AND tablename = ? AND attname = 'transfer_id' AND inherited",
                Double.class, SCHEMA, table.tableName())).as(parent).isEqualTo(-1.0);
            var plan = jdbcTemplate.queryForObject("EXPLAIN (FORMAT JSON) SELECT transfer_id, count(*) FROM " + parent + " GROUP BY transfer_id", String.class);
            var estimatedGroups = Long.parseLong(plan.replaceAll("(?s)^.*?\"Plan Rows\": (\\d+).*$", "$1"));
            assertThat(estimatedGroups).as(parent).isGreaterThan(PLANNER_DEFAULT_GROUPS).isGreaterThanOrEqualTo(ROWS / 2);
        }
    }
}
