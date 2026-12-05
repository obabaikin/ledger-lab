package com.ledgerlab.control.load;

import com.ledgerlab.control.ControlProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Read from the pulses kept: a restarted control still tells it, and a scrape never waits for the database. */
@Component
public class LoadAbovePromise {

    /** Read by release_check.py: a window with it at 1 or unknown is not judged within the promise. */
    public static final String METRIC = "control.load.above.promise";

    private static final double ABOVE = 1;
    private static final double WITHIN = 0;
    private static final double UNKNOWN = Double.NaN;

    private final LoadRepository pulses;
    private final ControlProperties.Outside outside;
    private final AtomicReference<Double> state = new AtomicReference<>(UNKNOWN);

    public LoadAbovePromise(LoadRepository pulses, ControlProperties props, MeterRegistry registry) {
        this.pulses = pulses;
        this.outside = props.outside();
        Gauge.builder(METRIC, state, AtomicReference::get)
            .description("1 from the start of a pulse above the promised speed to the end of its aftermath, else 0;"
                + " NaN until the pulses are first read and while they cannot be read")
            .register(registry);
    }

    @Scheduled(fixedDelayString = "${control.outside.load-poll-interval}")
    public void read() {
        try {
            state.set(pulses.aboveNow(outside.guaranteedTps(), outside.loadAftermath()) ? ABOVE : WITHIN);
        } catch (RuntimeException e) {
            // The last value would be told as this second's.
            state.set(UNKNOWN);
            throw e;
        }
    }
}
