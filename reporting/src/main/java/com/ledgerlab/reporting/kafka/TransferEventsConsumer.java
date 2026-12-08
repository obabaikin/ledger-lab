package com.ledgerlab.reporting.kafka;

import com.ledgerlab.common.TransferCommand;
import com.ledgerlab.common.TransferResultEvent;
import com.ledgerlab.reporting.persistence.AcceptedTransfer;
import com.ledgerlab.reporting.persistence.SecondStatsRepository;
import com.ledgerlab.reporting.persistence.TransferKey;
import com.ledgerlab.reporting.persistence.TransferOutcomeRow;
import com.ledgerlab.reporting.persistence.TransferStatsRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.EnumFeature;

@Component
public class TransferEventsConsumer {

    private static final Logger log = LoggerFactory.getLogger(TransferEventsConsumer.class);
    private static final String REJECT_REASON_FIELD = "rejectReason";

    private final TransferStatsRepository transfers;
    private final SecondStatsRepository seconds;
    private final BankLatency bankLatency;
    private final ObjectMapper objectMapper;
    private final ObjectReader commandReader;
    private final ObjectReader resultReader;

    public TransferEventsConsumer(
        TransferStatsRepository transfers,
        SecondStatsRepository seconds,
        BankLatency bankLatency,
        ObjectMapper objectMapper
    ) {
        this.transfers = transfers;
        this.seconds = seconds;
        this.bankLatency = bankLatency;
        this.objectMapper = objectMapper;
        this.commandReader = objectMapper.readerFor(TransferCommand.class);
        this.resultReader = objectMapper.readerFor(TransferResultEvent.class)
            .with(EnumFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL);
    }

    @KafkaListener(topics = "${reporting.transfers-topic}", batch = "true")
    @Transactional
    public void onCommands(List<ConsumerRecord<String, String>> records) {
        var rows = new ArrayList<AcceptedTransfer>();
        for (var record : records) {
            var payload = record.value();
            TransferCommand command = parsed(payload, () -> commandReader.readValue(payload));
            if (command != null) {
                rows.add(new AcceptedTransfer(
                    new TransferKey(command.acceptedAt(), command.transferId()), command.amountCents(), source(record)));
            }
        }
        seconds.add(transfers.writeAccepted(rows));
    }

    @KafkaListener(topics = "${reporting.results-topic}", batch = "true")
    @Transactional
    public void onResults(List<ConsumerRecord<String, String>> records) {
        var rows = new ArrayList<TransferOutcomeRow>();
        for (var record : records) {
            var row = parsed(record.value(), () -> readResult(record));
            if (row != null) {
                rows.add(row);
            }
        }
        seconds.add(transfers.writeOutcomes(rows));
        rows.forEach(row -> bankLatency.record(row.key().acceptedAt(), row.processedAt()));
    }

    /** Tolerant reader (ADR 0011): a reject reason this service does not know yet is kept as text. */
    private TransferOutcomeRow readResult(ConsumerRecord<String, String> record) {
        var tree = objectMapper.readTree(record.value());
        TransferResultEvent event = resultReader.readValue(tree);
        var reasonNode = tree.get(REJECT_REASON_FIELD);
        var reason = reasonNode == null || reasonNode.isNull() ? null : reasonNode.asString();
        return new TransferOutcomeRow(
            new TransferKey(event.acceptedAt(), event.transferId()), event.outcome().name(), reason, event.processedAt(), source(record));
    }

    private static TopicPartition source(ConsumerRecord<String, String> record) {
        return new TopicPartition(record.topic(), record.partition());
    }

    private <T> @Nullable T parsed(String payload, Supplier<T> read) {
        try {
            return read.get();
        } catch (JacksonException e) {
            log.error("Unreadable event skipped: {}", payload, e);
            return null;
        }
    }
}
