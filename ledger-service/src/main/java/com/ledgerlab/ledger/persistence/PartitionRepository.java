package com.ledgerlab.ledger.persistence;

import com.ledgerlab.ledger.domain.Period;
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

    private static final String MAINTENANCE_LOCK = "ledger.partition-maintenance";
    private static final String NAME_INFIX = "_p";
    // Analyzed at every tenth of its rows, a filling partition was read again and again; the planner needs no fresher numbers.
    private static final double ANALYZE_SCALE_FACTOR = 1.0;
    private static final DateTimeFormatter NAME_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    private final JdbcClient jdbc;

    public PartitionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void lockMaintenance() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:name, 0))").param("name", MAINTENANCE_LOCK).query(rs -> { });
    }

    public List<Instant> periodStarts(PartitionedTable table) {
        return jdbc.sql(
            """
            SELECT child.relname
            FROM pg_inherits i
            JOIN pg_class child ON child.oid = i.inhrelid
            JOIN pg_class parent ON parent.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = parent.relnamespace
            WHERE parent.relname = :table AND n.nspname = current_schema()
            """)
            .param("table", table.tableName())
            .query(String.class)
            .list()
            .stream()
            .flatMap(name -> periodStart(table, name).stream())
            .sorted()
            .toList();
    }

    public List<String> partitionsNotOf(PartitionedTable table, Duration length) {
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
            .param("table", table.tableName())
            .param("seconds", length.toSeconds())
            .query(String.class)
            .list();
    }

    /** Both take the table's strongest lock and queue everyone behind them, so they give up after the timeout. */
    public void create(PartitionedTable table, Period period, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("CREATE TABLE IF NOT EXISTS %s PARTITION OF %s FOR VALUES FROM ('%s') TO ('%s') WITH (autovacuum_analyze_scale_factor = %s)"
            .formatted(name(table, period.start()), table.tableName(), period.start(), period.end(), ANALYZE_SCALE_FACTOR))
            .update();
    }

    public List<Instant> periodStartsWithOtherAnalyzeScale(PartitionedTable table) {
        return jdbc.sql(
            """
            SELECT child.relname
            FROM pg_inherits i
            JOIN pg_class child ON child.oid = i.inhrelid
            JOIN pg_class parent ON parent.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = parent.relnamespace
            WHERE parent.relname = :table AND n.nspname = current_schema()
              AND NOT EXISTS (
                  SELECT 1 FROM pg_options_to_table(child.reloptions) o
                  WHERE o.option_name = 'autovacuum_analyze_scale_factor' AND CAST(o.option_value AS float8) = :factor)
            """)
            .param("table", table.tableName())
            .param("factor", ANALYZE_SCALE_FACTOR)
            .query(String.class)
            .list()
            .stream()
            .flatMap(name -> periodStart(table, name).stream())
            .sorted()
            .toList();
    }

    public void setAnalyzeScale(PartitionedTable table, Instant periodStart, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("ALTER TABLE %s SET (autovacuum_analyze_scale_factor = %s)".formatted(name(table, periodStart), ANALYZE_SCALE_FACTOR)).update();
    }

    public void drop(PartitionedTable table, Instant periodStart, Duration lockTimeout) {
        limitLockWait(lockTimeout);
        jdbc.sql("DROP TABLE IF EXISTS " + name(table, periodStart)).update();
    }

    private void limitLockWait(Duration lockTimeout) {
        jdbc.sql("SET LOCAL lock_timeout = '" + lockTimeout.toMillis() + "ms'").update();
    }

    /** A period whose partition was missing (dropped by hand, or not created in time) kept its rows here past it. */
    public int deleteUnpartitionedBefore(PartitionedTable table, Instant periodStart, int limit) {
        return jdbc.sql("DELETE FROM %1$s WHERE ctid IN (SELECT ctid FROM %1$s WHERE accepted_at < :start LIMIT :limit)".formatted(defaultPartition(table)))
            .param("start", Sql.timestamptz(periodStart))
            .param("limit", limit)
            .update();
    }

    public long rowsOutsidePartitions(PartitionedTable table) {
        return jdbc.sql("SELECT count(*) FROM " + defaultPartition(table)).query(Long.class).single();
    }

    public static String defaultPartition(PartitionedTable table) {
        return table.tableName() + "_default";
    }

    static String name(PartitionedTable table, Instant periodStart) {
        return table.tableName() + NAME_INFIX + NAME_TIME.format(periodStart);
    }

    private static Optional<Instant> periodStart(PartitionedTable table, String partitionName) {
        var prefix = table.tableName() + NAME_INFIX;
        if (!partitionName.startsWith(prefix)) {
            return Optional.empty();
        }
        return Optional.of(NAME_TIME.parse(partitionName.substring(prefix.length()), Instant::from));
    }
}
