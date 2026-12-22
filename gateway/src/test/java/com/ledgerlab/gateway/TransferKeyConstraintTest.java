package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/** The migration runs again in a schema of its own, over keys the version before it left. */
class TransferKeyConstraintTest extends IntegrationTest {

    private static final String SCHEMA = "gateway_key_constraint_test";
    private static final String BEFORE_THE_HASH_INDEX = "2";
    private static final int KEYS = 1000;
    private static final String EXCLUSION_VIOLATION = "23P01";
    private static final String MIGRATIONS = "db/migration/";
    private static final List<String> MIGRATIONS_BEFORE_THE_HASH_INDEX = List.of("V1__gateway_schema.sql", "V2__transfer_id_distinct.sql");

    @Autowired DataSource dataSource;
    @Autowired Flyway gatewayFlyway;

    @AfterEach
    void dropSchema() {
        jdbcTemplate.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private Flyway flyway(String target) {
        return Flyway.configure()
            .dataSource(dataSource)
            .schemas(SCHEMA)
            .locations("classpath:" + MIGRATIONS)
            .target(target)
            .load();
    }

    /** The image before the hash index: its migrations end at V2, its Flyway settings are the gateway's, as now. */
    private Flyway previousImage(Path migrations) throws IOException {
        for (var name : MIGRATIONS_BEFORE_THE_HASH_INDEX) {
            try (var in = getClass().getClassLoader().getResourceAsStream(MIGRATIONS + name)) {
                Files.copy(in, migrations.resolve(name));
            }
        }
        return Flyway.configure()
            .configuration(gatewayFlyway.getConfiguration())
            .defaultSchema(SCHEMA)
            .schemas(SCHEMA)
            .locations("filesystem:" + migrations)
            .load();
    }

    @Test
    void a_gateway_rolled_back_to_the_image_before_the_hash_index_starts_on_the_migrated_schema(@TempDir Path migrations) throws IOException {
        flyway("latest").migrate();
        var previous = previousImage(migrations);

        previous.validate();
        var result = previous.migrate();

        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isZero();
    }

    @Test
    void after_the_migration_keys_are_unique_through_a_hash_index_without_a_primary_key_and_the_existing_keys_stay() {
        flyway(BEFORE_THE_HASH_INDEX).migrate();
        jdbcTemplate.update(
            "INSERT INTO %s.transfer_keys (transfer_id, accepted_at) SELECT gen_random_uuid(), now() FROM generate_series(1, ?)".formatted(SCHEMA),
            KEYS);

        flyway("latest").migrate();

        assertThat(jdbcTemplate.queryForList(
            "SELECT contype FROM pg_constraint WHERE conrelid = CAST(? AS regclass)", String.class, SCHEMA + ".transfer_keys"))
            .containsExactly("x");
        assertThat(jdbcTemplate.queryForObject(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND indexname = 'transfer_keys_transfer_id_excl'", String.class, SCHEMA))
            .contains("USING hash (transfer_id)");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM %s.transfer_keys".formatted(SCHEMA), Long.class)).isEqualTo(KEYS);
    }

    @Test
    void a_second_row_for_a_key_is_refused_as_an_integrity_violation_which_the_batcher_writes_again_one_by_one() {
        flyway("latest").migrate();
        var insertKey = "INSERT INTO %s.transfer_keys (transfer_id, accepted_at) VALUES (?, now())".formatted(SCHEMA);
        var transferId = UUID.randomUUID();
        jdbcTemplate.update(insertKey, transferId);

        assertThatThrownBy(() -> jdbcTemplate.update(insertKey, transferId))
            .isInstanceOf(DataIntegrityViolationException.class)
            .satisfies(e -> assertThat(((SQLException) ((DataIntegrityViolationException) e).getMostSpecificCause()).getSQLState())
                .isEqualTo(EXCLUSION_VIOLATION));
    }
}
