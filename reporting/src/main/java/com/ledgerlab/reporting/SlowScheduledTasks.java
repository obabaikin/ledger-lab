package com.ledgerlab.reporting;

import io.micrometer.core.instrument.Clock;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;
import org.springframework.stereotype.Component;

/** The task timer keeps only the slowest run of a scrape; the log says which run it was, next to the database's own log. */
@Component
public class SlowScheduledTasks implements ObservationHandler<ScheduledTaskObservationContext> {

    private static final Logger log = LoggerFactory.getLogger(SlowScheduledTasks.class);

    private final Clock clock;
    private final Duration slowAfter;

    public SlowScheduledTasks(Clock clock, @Value("${reporting.scheduled-tasks.slow-after}") Duration slowAfter) {
        this.clock = clock;
        this.slowAfter = slowAfter;
    }

    @Override
    public void onStart(ScheduledTaskObservationContext context) {
        context.put(Start.class, new Start(clock.monotonicTime()));
    }

    @Override
    public void onStop(ScheduledTaskObservationContext context) {
        Start start = context.get(Start.class);
        if (start == null) {
            return;
        }
        var took = Duration.ofNanos(clock.monotonicTime() - start.nanos());
        if (took.compareTo(slowAfter) > 0) {
            log.warn("Scheduled task {}.{} took {} ms, over {} ms", context.getTargetClass().getSimpleName(), context.getMethod().getName(),
                took.toMillis(), slowAfter.toMillis());
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ScheduledTaskObservationContext;
    }

    private record Start(long nanos) {
    }
}
