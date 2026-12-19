package com.ledgerlab.generator;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MockClock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;

@ExtendWith(OutputCaptureExtension.class)
class SlowScheduledTasksTest {

    private static final Duration THRESHOLD = Duration.ofSeconds(10);
    private static final String SLOW_LINE = "Scheduled task SlowScheduledTasksTest.task took ";

    private final MockClock clock = new MockClock();
    private final SlowScheduledTasks handler = new SlowScheduledTasks(new SlowScheduledTasks.Properties(THRESHOLD), clock);

    void task() {
    }

    private void run(Duration took) throws NoSuchMethodException {
        var context = new ScheduledTaskObservationContext(this, SlowScheduledTasksTest.class.getDeclaredMethod("task"));
        handler.onStart(context);
        clock.add(took.toNanos(), TimeUnit.NANOSECONDS);
        handler.onStop(context);
    }

    @Test
    void a_run_longer_than_the_threshold_is_logged_once_with_its_task_and_time(CapturedOutput output) throws Exception {
        run(THRESHOLD.plusSeconds(1));

        assertThat(output.getOut().split(SLOW_LINE, -1)).hasSize(2);
        assertThat(output.getOut()).contains(SLOW_LINE + "%d ms, over %d ms".formatted(THRESHOLD.plusSeconds(1).toMillis(), THRESHOLD.toMillis()));
    }

    @Test
    void a_run_within_the_threshold_is_not_logged(CapturedOutput output) throws Exception {
        run(THRESHOLD);

        assertThat(output.getOut()).doesNotContain(SLOW_LINE);
    }
}
