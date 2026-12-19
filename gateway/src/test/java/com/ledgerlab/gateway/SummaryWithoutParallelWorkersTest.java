package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.ledgerlab.gateway.domain.Period;
import com.ledgerlab.gateway.persistence.TransferRepository;
import com.ledgerlab.gateway.service.PeriodService;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class SummaryWithoutParallelWorkersTest extends IntegrationTest {

    private static final String SETTING = "SELECT current_setting('max_parallel_workers_per_gather')";
    private static final String NO_WORKERS = "0";

    @Autowired PeriodService periods;
    @MockitoSpyBean TransferRepository spiedTransfers;

    @Test
    void a_period_is_counted_without_parallel_workers_and_the_connection_goes_back_to_the_pool_with_its_own_setting() {
        var usual = jdbcTemplate.queryForObject(SETTING, String.class);
        var current = Period.containing(Instant.now(), props.periods().length());
        var duringTheCount = new AtomicReference<String>();
        doAnswer(call -> {
            var summary = call.callRealMethod();
            duringTheCount.set(jdbcTemplate.queryForObject(SETTING, String.class));
            return summary;
        }).when(spiedTransfers).summarize(any());

        periods.summarize(current.start());

        assertThat(duringTheCount.get()).isEqualTo(NO_WORKERS).isNotEqualTo(usual);
        // The pool hands this thread the connection it gave back last.
        assertThat(jdbcTemplate.queryForObject(SETTING, String.class)).isEqualTo(usual);
    }
}
