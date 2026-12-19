package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

@ExtendWith(OutputCaptureExtension.class)
class SlowScheduledTasksTest {

    private static final Duration SLOW_AFTER = Duration.ofSeconds(10);

    private final MockClock clock = new MockClock();
    private final ObservationRegistry registry = ObservationRegistry.create();

    SlowScheduledTasksTest() {
        registry.observationConfig().observationHandler(new SlowScheduledTasks(clock, SLOW_AFTER));
    }

    static class Job {
        public void runSlowly() {
        }

        public void runQuickly() {
        }
    }

    private void run(String method, Duration took) throws NoSuchMethodException {
        var context = new ScheduledTaskObservationContext(new Job(), Job.class.getMethod(method));
        Observation.createNotStarted("tasks.scheduled.execution", () -> context, registry)
            .observe(() -> clock.add(took.toNanos(), TimeUnit.NANOSECONDS));
    }

    @Test
    void a_run_longer_than_the_threshold_is_logged_once_with_its_task_and_time_and_a_run_within_it_is_not(CapturedOutput output) throws Exception {
        run("runSlowly", SLOW_AFTER.plusMillis(1));
        run("runQuickly", SLOW_AFTER);

        assertThat(output.getAll().lines().filter(line -> line.contains("Scheduled task"))).singleElement().satisfies(line -> assertThat(line)
            .contains("Job.runSlowly")
            .contains("took %d ms, over %d ms".formatted(SLOW_AFTER.plusMillis(1).toMillis(), SLOW_AFTER.toMillis())));
    }
}
