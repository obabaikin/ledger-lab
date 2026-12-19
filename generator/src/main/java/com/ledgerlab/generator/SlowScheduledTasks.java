package com.ledgerlab.generator;

import io.micrometer.core.instrument.Clock;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;
import org.springframework.stereotype.Component;

/** The stored metric sums the runs up; the log keeps each slow run with its time. */
@Component
public class SlowScheduledTasks implements ObservationHandler<ScheduledTaskObservationContext> {

    private static final Logger log = LoggerFactory.getLogger(SlowScheduledTasks.class);
    private static final String STARTED = SlowScheduledTasks.class.getName() + ".started";

    private final Duration threshold;
    private final Clock clock;

    public SlowScheduledTasks(Properties props, Clock clock) {
        this.threshold = props.slowAfter();
        this.clock = clock;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ScheduledTaskObservationContext;
    }

    @Override
    public void onStart(ScheduledTaskObservationContext context) {
        context.put(STARTED, clock.monotonicTime());
    }

    @Override
    public void onStop(ScheduledTaskObservationContext context) {
        Long started = context.get(STARTED);
        if (started == null) {
            return;
        }
        var took = Duration.ofNanos(clock.monotonicTime() - started);
        if (took.compareTo(threshold) > 0) {
            log.warn("Scheduled task {}.{} took {} ms, over {} ms", context.getTargetClass().getSimpleName(), context.getMethod().getName(),
                took.toMillis(), threshold.toMillis());
        }
    }

    @ConfigurationProperties("generator.scheduled-tasks")
    public record Properties(Duration slowAfter) {
    }
}
