package com.ledgerlab.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

@ExtendWith(OutputCaptureExtension.class)
class SlowScheduledTaskLogTest {

    private static final Duration THRESHOLD = Duration.ofSeconds(10);
    private static final Instant STARTED_AT = Instant.parse("2026-12-19T20:10:00Z");

    static class Job {
        public void deleteOldRows() {
        }
    }

    private static void run(Duration took) throws NoSuchMethodException {
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(STARTED_AT, STARTED_AT.plus(took));
        var log = new SlowScheduledTaskLog(new ScheduledTasksProperties(THRESHOLD), clock);
        var context = new ScheduledTaskObservationContext(new Job(), Job.class.getMethod("deleteOldRows"));

        log.onStart(context);
        log.onStop(context);
    }

    @Test
    void a_run_longer_than_the_threshold_is_logged_once_with_its_task_and_duration(CapturedOutput output) throws Exception {
        run(THRESHOLD.plusMillis(1));

        assertThat(output.getAll().lines().filter(line -> line.contains("Scheduled task Job.deleteOldRows took 10001 ms, over 10000 ms"))).hasSize(1);
    }

    @Test
    void a_run_within_the_threshold_is_not_logged(CapturedOutput output) throws Exception {
        run(THRESHOLD);

        assertThat(output.getAll()).doesNotContain("Scheduled task");
    }
}
