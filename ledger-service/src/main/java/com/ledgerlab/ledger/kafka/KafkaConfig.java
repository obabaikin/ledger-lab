package com.ledgerlab.ledger.kafka;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
public class KafkaConfig {

    // Transient failures are retried until they succeed: a stalled partition rather than lost money. Messages that
    // can never be parsed are skipped by the consumer, not here.
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(ConsumerProperties consumer) {
        return new DefaultErrorHandler(new FixedBackOff(consumer.retryBackoff().toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS));
    }
}
