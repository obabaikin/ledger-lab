package com.ledgerlab.ledger.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ledger.snapshot-cleanup")
public record SnapshotCleanupProperties(
    Duration chunk,
    int chunksPerRun,
    Duration pause
) {
}
