package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

/** The migrations run again in a schema of their own, over rows the version before them left. */
class TransferIdStatisticsTest extends IntegrationTest {

    private static final String SCHEMA = "reporting_statistics_test";
    private static final String BEFORE_THE_STATISTICS = "3";
    private static final int TRANSFER_IDS = 1000;
    private static final int PLANNER_DEFAULT_GROUPS = 200;

    @Autowired DataSource dataSource;
    @Autowired ObjectMapper objectMapper;

    @AfterEach
    void dropSchema() {
        jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private Flyway flyway(String target) {
        return Flyway.configure()
            .dataSource(dataSource)
            .schemas(SCHEMA)
            .locations("classpath:db/migration")
            .target(target)
            .load();
    }

    @Test
    void after_the_migrations_the_planner_counts_every_transfer_id_of_the_parent_as_distinct_and_groups_by_it_into_far_more_than_200() {
        flyway(BEFORE_THE_STATISTICS).migrate();
        // Each id twice, an hour apart: counted from the rows alone the parent would hold half as many ids as rows.
        jdbcTemplate.update(
            """
            INSERT INTO %s.transfer_stats (accepted_at, transfer_id, amount_cents)
            SELECT now() - make_interval(hours => copy), md5(id::text)::uuid, 100
            FROM generate_series(1, ?) AS id, generate_series(0, 1) AS copy
            """.formatted(SCHEMA),
            TRANSFER_IDS);

        flyway("latest").migrate();

        assertThat(jdbcTemplate.queryForObject(
            "SELECT n_distinct FROM pg_stats WHERE schemaname = ? AND tablename = 'transfer_stats' AND attname = 'transfer_id' AND inherited",
            Double.class, SCHEMA))
            .isEqualTo(-1.0);
        var plan = jdbcTemplate.queryForObject(
            "EXPLAIN (FORMAT JSON) SELECT transfer_id, count(*) FROM %s.transfer_stats GROUP BY transfer_id".formatted(SCHEMA), String.class);
        assertThat(objectMapper.readTree(plan).get(0).get("Plan").get("Plan Rows").asLong()).isGreaterThan(5L * PLANNER_DEFAULT_GROUPS);
    }
}
