package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.ledgerlab.ledger.persistence.PeriodRepository;
import com.ledgerlab.ledger.service.LedgerService;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@TestPropertySource(
    properties = {
        // One pooled connection: a setting the transaction left behind would be read after it.
        "spring.datasource.hikari.maximum-pool-size=1",
        "ledger.results.publish-interval=1h",
        "ledger.periods.maintenance-interval=1h",
    })
class NoParallelWorkersTest extends IntegrationTest {

    private static final String NO_WORKERS = "0";

    @Autowired LedgerService ledger;
    @Autowired JdbcClient jdbc;
    @MockitoSpyBean PeriodRepository spiedPeriods;

    private String workersPerGather() {
        return jdbc.sql("SELECT current_setting('max_parallel_workers_per_gather')").query(String.class).single();
    }

    @Test
    void the_check_reads_the_period_without_parallel_workers_and_leaves_the_setting_as_it_was() {
        openBank(3, 1_000);
        applyOne(ledger, transfer(1, 2, 100));
        var before = workersPerGather();
        var during = new AtomicReference<String>();
        doAnswer(call -> {
            during.set(workersPerGather());
            return call.callRealMethod();
        }).when(spiedPeriods).journalTotals(any());

        check();

        assertThat(during.get()).isEqualTo(NO_WORKERS);
        assertThat(workersPerGather()).isEqualTo(before).isNotEqualTo(NO_WORKERS);
    }

    @Test
    void the_reconciliation_counts_without_parallel_workers_and_leaves_the_setting_as_it_was() {
        var before = workersPerGather();
        var during = new AtomicReference<String>();
        doAnswer(call -> {
            during.set(workersPerGather());
            return call.callRealMethod();
        }).when(spiedPeriods).countTransfers(any());

        reconciliation();

        assertThat(during.get()).isEqualTo(NO_WORKERS);
        assertThat(workersPerGather()).isEqualTo(before).isNotEqualTo(NO_WORKERS);
    }
}
