package com.ledgerlab.gateway.kafka;

import com.ledgerlab.gateway.service.ResultWaiters;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

// Every instance sees every result, to answer its own open requests. An anonymous group that never commits
// offsets: nothing to replay after a restart, and the broker drops the empty group.
@Component
public class ResultNotifier {

    private final ResultWaiters waiters;
    private final ResultEventReader reader;

    public ResultNotifier(ResultWaiters waiters, ResultEventReader reader) {
        this.waiters = waiters;
        this.reader = reader;
    }

    @KafkaListener(
        topics = "${gateway.results-topic}",
        groupId = "gateway-notify-#{T(java.util.UUID).randomUUID()}",
        containerFactory = KafkaConfig.NOTIFIER_CONTAINER_FACTORY,
        properties = "auto.offset.reset=latest")
    public void onResult(String payload) {
        waiters.complete(reader.read(payload, ResultEventReader.Listener.NOTIFIER));
    }
}
