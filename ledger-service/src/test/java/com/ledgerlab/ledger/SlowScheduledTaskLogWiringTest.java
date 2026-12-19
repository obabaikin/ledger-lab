package com.ledgerlab.ledger;

import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

/** The scheduler reports every run to the log's handler: with no threshold, the frequent jobs show up at once. */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "ledger.scheduled-tasks.slow-threshold=-1ms")
class SlowScheduledTaskLogWiringTest extends IntegrationTest {

    @Test
    void the_runs_of_scheduled_tasks_reach_the_slow_task_log(CapturedOutput output) {
        await().atMost(Duration.ofSeconds(10)).until(() -> output.getAll().contains("Scheduled task "));
    }
}
