package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerlab.gateway.domain.Period;
import com.ledgerlab.gateway.service.PeriodService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class SummaryWithoutParallelWorkersTest extends IntegrationTest {

    private static final String SETTING = "SELECT current_setting('max_parallel_workers_per_gather')";

    @Autowired PeriodService periods;
    @Autowired TransactionTemplate tx;

    @Test
    void a_period_is_counted_without_parallel_workers_and_the_connection_goes_back_to_the_pool_with_its_own_setting() {
        var usual = jdbcTemplate.queryForObject(SETTING, String.class);
        var current = Period.containing(Instant.now(), props.periods().length());

        var duringTheCount = tx.execute(status -> {
            periods.summarize(current.start());
            return jdbcTemplate.queryForObject(SETTING, String.class);
        });

        assertThat(duringTheCount).isEqualTo("0").isNotEqualTo(usual);
        // The pool hands this thread the connection it gave back last.
        assertThat(jdbcTemplate.queryForObject(SETTING, String.class)).isEqualTo(usual);
    }
}
