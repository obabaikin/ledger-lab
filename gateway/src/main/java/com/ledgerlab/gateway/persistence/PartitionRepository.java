package com.ledgerlab.gateway.persistence;

import com.ledgerlab.gateway.domain.Period;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Statements are built as text: DDL takes no parameters, and every part comes from this class and the clock. */
@Repository
public class PartitionRepository {

    public static final String TABLE = "transfers";
    public static final String DEFAULT_PARTITION = TABLE + "_default";

    // Autoanalyze of the partition being written ran every few minutes and added to the disk's busiest minutes; at 1.0
    // it waits for the rows to double.
    public static final String ANALYZE_SCALE_FACTOR_OPTION = "autovacuum_analyze_scale_factor=1.0";

    private static final String MAINTENANCE_LOCK = "gateway.partition-maintenance";
    private static final String NAME_PREFIX = TABLE + "_p";
    private static final DateTimeFormatter NAME_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    private final JdbcClient jdbc;

    public PartitionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void lockMaintenance() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:name, 0))").param("name", MAINTENANCE_LOCK).query(rs -> { });
    }

    public List<Instant> periodStarts() {
        return jdbc.sql(
            """
            SELECT child.relname
            FROM pg_inherits i
            JOIN pg_class child ON child.oid = i.inhrelid
            JOIN pg_class parent ON parent.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = parent.relnamespace
            WHERE parent.relname = :table AND n.nspname = current_schema()
            """)
            .param("table", TABLE)
            .query(String.class)
            .list()
            .stream()
            .flatMap(name -> periodStart(name).stream())
            .sorted()
            .toList();
    }

    public List<String> partitionsNotOf(Duration length) {
        return jdbc.sql(
            """
            SELECT child.relname
            FROM pg_inherits i
            JOIN pg_class child ON child.oid = i.inhrelid
            JOIN pg_class parent ON parent.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = parent.relnamespace
            CROSS JOIN LATERAL regexp_match(pg_get_expr(child.relpartbound, child.oid),
                                            'FROM \\(''([^'']+)''\\) TO \\(''([^'']+)''\\)') AS bound(b)
            WHERE parent.relname = :table AND n.nspname = current_schema()
              AND bound.b IS NOT NULL
              AND CAST(bound.b[2] AS timestamptz) - CAST(bound.b[1] AS timestamptz) <> make_interval(secs => :seconds)
            ORDER BY child.relname
            """)
            .param("table", TABLE)
            .param("seconds", length.toSeconds())
            .query(String.class)
            .list();
    }

    /** Both take the table's strongest lock and queue everyone behind them, so they give up after the timeout. */
    public void create(Period period, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("CREATE TABLE IF NOT EXISTS %s PARTITION OF %s FOR VALUES FROM ('%s') TO ('%s') WITH (%s)"
            .formatted(name(period.start()), TABLE, period.start(), period.end(), ANALYZE_SCALE_FACTOR_OPTION))
            .update();
    }

    public void drop(Instant periodStart, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("DROP TABLE IF EXISTS " + name(periodStart)).update();
    }

    /** Partitions created before the setting existed; each changed one costs a catalog update, so the others are left. */
    public List<Instant> periodStartsWithoutAnalyzeScaleFactor() {
        return jdbc.sql(
            """
            SELECT child.relname
            FROM pg_inherits i
            JOIN pg_class child ON child.oid = i.inhrelid
            JOIN pg_class parent ON parent.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = parent.relnamespace
            WHERE parent.relname = :table AND n.nspname = current_schema()
              AND NOT coalesce(:option = ANY(child.reloptions), false)
            """)
            .param("table", TABLE)
            .param("option", ANALYZE_SCALE_FACTOR_OPTION)
            .query(String.class)
            .list()
            .stream()
            .flatMap(name -> periodStart(name).stream())
            .sorted()
            .toList();
    }

    public void setAnalyzeScaleFactor(Instant periodStart, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("ALTER TABLE %s SET (%s)".formatted(name(periodStart), ANALYZE_SCALE_FACTOR_OPTION)).update();
    }

    private void limitLockWait(Duration lockTimeout) {
        jdbc.sql("SET LOCAL lock_timeout = '" + lockTimeout.toMillis() + "ms'").update();
    }

    /** A period whose partition was missing (dropped by hand, or not created in time) kept its rows here past it. */
    public int deleteUnpartitionedBefore(Instant periodStart, int limit) {
        return jdbc.sql("DELETE FROM %1$s WHERE ctid IN (SELECT ctid FROM %1$s WHERE accepted_at < :start LIMIT :limit)".formatted(DEFAULT_PARTITION))
            .param("start", Sql.timestamptz(periodStart))
            .param("limit", limit)
            .update();
    }

    public long rowsOutsidePartitions() {
        return jdbc.sql("SELECT count(*) FROM " + DEFAULT_PARTITION).query(Long.class).single();
    }

    public static String name(Instant periodStart) {
        return NAME_PREFIX + NAME_TIME.format(periodStart);
    }

    private static Optional<Instant> periodStart(String partitionName) {
        if (!partitionName.startsWith(NAME_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of(NAME_TIME.parse(partitionName.substring(NAME_PREFIX.length()), Instant::from));
    }
}
