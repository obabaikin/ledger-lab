package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Migrates a schema of its own over rows already there, as the migration meets the bank's tables. */
class TransferIdEstimatesTest extends IntegrationTest {

    private static final String SCHEMA = "transfer_id_estimates";
    private static final String BEFORE_ESTIMATES = "2";
    private static final int TRANSFERS = 2_000;
    private static final int PLANNERS_DEFAULT_GROUPS = 200;
    private static final Pattern TOP_ROWS = Pattern.compile("rows=(\\d+)");

    @Autowired DataSource dataSource;
    @Autowired JdbcClient jdbc;

    @AfterEach
    void dropTheSchema() {
        jdbc.sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE").update();
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).schemas(SCHEMA).target(target).load();
    }

    @Test
    void after_the_migration_the_planner_expects_a_group_per_transfer_not_two_hundred() {
        flyway(BEFORE_ESTIMATES).migrate();
        jdbc.sql("INSERT INTO " + SCHEMA + ".accounts VALUES (1, 0, 0, 'ACTIVE')").update();
        jdbc.sql("INSERT INTO " + SCHEMA + ".transfers (accepted_at, transfer_id, kind, from_account, to_account, amount_cents, outcome) "
                + "SELECT now(), gen_random_uuid(), 'CLIENT', 1, 1, 1, 'POSTED' FROM generate_series(1, :n)")
            .param("n", TRANSFERS).update();
        jdbc.sql("INSERT INTO " + SCHEMA + ".journal_entries SELECT accepted_at, transfer_id, 1, d.amount FROM " + SCHEMA + ".transfers "
                + "CROSS JOIN (VALUES (-1), (1)) AS d(amount)").update();

        flyway("latest").migrate();

        assertThat(distinctTransferIds("journal_entries")).isEqualTo(-0.5);
        assertThat(distinctTransferIds("transfers")).isEqualTo(-1);
        assertThat(groupsExpected("journal_entries")).isGreaterThan(PLANNERS_DEFAULT_GROUPS * 4);
        assertThat(groupsExpected("transfers")).isGreaterThan(PLANNERS_DEFAULT_GROUPS * 4);
    }

    private double distinctTransferIds(String table) {
        return jdbc.sql("SELECT n_distinct FROM pg_stats WHERE schemaname = :schema AND tablename = :table AND attname = 'transfer_id' AND inherited")
            .param("schema", SCHEMA)
            .param("table", table)
            .query(Double.class)
            .optional()
            .orElse(0.0);
    }

    private long groupsExpected(String table) {
        var plan = jdbc.sql("EXPLAIN SELECT transfer_id, count(*) FROM " + SCHEMA + "." + table + " GROUP BY transfer_id").query(String.class).list();
        var rows = TOP_ROWS.matcher(plan.getFirst());
        assertThat(rows.find()).as("plan %s", plan).isTrue();
        return Long.parseLong(rows.group(1));
    }
}
