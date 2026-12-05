package com.ledgerlab.reporting;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreConstructCallback;

/** Near the hour's end a test starts after it: a new hour between two reads of the current period reads two periods. */
public class AwayFromTheHoursEnd implements TestInstancePreConstructCallback {

    private static final Duration LONGEST_START_AND_TEST = Duration.ofMinutes(2);

    @Override
    public void preConstructTestInstance(TestInstanceFactoryContext factoryContext, ExtensionContext context) throws Exception {
        var now = Instant.now();
        var nextHour = now.truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
        var left = Duration.between(now, nextHour);
        if (left.compareTo(LONGEST_START_AND_TEST) < 0) {
            Thread.sleep(left.plusSeconds(1));
        }
    }
}
