package com.ledgerlab.ledger;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.support.ScheduledTaskObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

/** The timer of scheduled tasks gives a sum a minute; this names the run that took long, and when. */
@Component
public class SlowScheduledTaskLog implements ObservationHandler<ScheduledTaskObservationContext> {

    private static final Logger log = LoggerFactory.getLogger(SlowScheduledTaskLog.class);
    private static final String STARTED_AT = SlowScheduledTaskLog.class.getName() + ".startedAt";

    private final Duration threshold;
    private final Clock clock;

    public SlowScheduledTaskLog(ScheduledTasksProperties props, Clock clock) {
        this.threshold = props.slowThreshold();
        this.clock = clock;
    }

    @Override
    public void onStart(ScheduledTaskObservationContext context) {
        context.put(STARTED_AT, clock.instant());
    }

    @Override
    public void onStop(ScheduledTaskObservationContext context) {
        Instant startedAt = context.get(STARTED_AT);
        if (startedAt == null) {
            return;
        }
        var took = Duration.between(startedAt, clock.instant());
        if (took.compareTo(threshold) > 0) {
            log.warn("Scheduled task {}.{} took {} ms, above {} ms",
                ClassUtils.getUserClass(context.getTargetClass()).getSimpleName(), context.getMethod().getName(), took.toMillis(), threshold.toMillis());
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ScheduledTaskObservationContext;
    }
}
