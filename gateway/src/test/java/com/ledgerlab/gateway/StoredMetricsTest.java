package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Under the names the chart's list of stored metrics keeps (infra/helm/ledger-lab/values.yaml). */
class StoredMetricsTest extends IntegrationTest {

    @Test
    void the_gateway_publishes_the_pool_wait_the_scheduled_task_times_and_the_joined_repeats() {
        var metrics = http.getForEntity("/actuator/prometheus", String.class).getBody();

        assertThat(metrics).contains(
            "hikaricp_connections_acquire_seconds_count",
            "hikaricp_connections_acquire_seconds_max",
            "hikaricp_connections_pending",
            "hikaricp_connections_active",
            "tasks_scheduled_execution_seconds_count",
            "tasks_scheduled_execution_seconds_max",
            "gateway_accept_joined_total");
    }
}
