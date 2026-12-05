package com.ledgerlab.common;

public final class Observability {
    private static final double[] LATENCY_PERCENTILES = {0.5, 0.95, 0.99};

    private Observability() {
    }

    public static double[] latencyPercentiles() {
        return LATENCY_PERCENTILES.clone();
    }
}
