package com.ledgerlab.control.load;

import java.time.Instant;
import java.util.Objects;

public record LoadPulse(Instant at, int tps, int seconds, Instant until) {

    public LoadPulse {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(until, "until");
    }
}
