package com.ledgerlab.reporting.persistence;

import org.apache.kafka.common.TopicPartition;

public record AcceptedTransfer(TransferKey key, long amountCents, TopicPartition source) {
}
