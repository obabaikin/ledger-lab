package com.ledgerlab.ledger;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ledger.scheduled-tasks")
public record ScheduledTasksProperties(Duration slowThreshold) {
}
