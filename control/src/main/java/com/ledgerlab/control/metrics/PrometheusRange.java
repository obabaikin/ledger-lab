package com.ledgerlab.control.metrics;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

public record PrometheusRange(Map<String, String> metric, List<List<Object>> values) {

    public PrometheusRange(@Nullable Map<String, String> metric, List<List<Object>> values) {
        this.metric = metric == null ? Map.of() : Map.copyOf(metric);
        this.values = List.copyOf(Objects.requireNonNull(values, "values"));
    }
}
