package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;

/** Consumers built from the gateway's own consumer settings, so the assignment strategy is the one it runs with. */
class CooperativeRebalanceTest extends IntegrationTest {

    private static final int PARTITIONS = 6;
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration REBALANCE_LIMIT = Duration.ofSeconds(60);

    @Autowired ConsumerFactory<String, String> consumerFactory;
    @Autowired KafkaAdmin kafkaAdmin;

    @Test
    @DisplayName("a consumer keeps receiving records of the partitions it keeps while a second consumer joins the group")
    void a_consumer_keeps_receiving_records_of_the_partitions_it_keeps_while_a_second_consumer_joins_the_group() throws Exception {
        var topic = "rebalance-" + UUID.randomUUID();
        var group = "rebalance-" + UUID.randomUUID();
        kafkaAdmin.createOrModifyTopics(new NewTopic(topic, PARTITIONS, (short) 1));
        var all = IntStream.range(0, PARTITIONS).mapToObj(p -> new TopicPartition(topic, p)).collect(Collectors.toSet());
        var revocations = new ArrayList<Set<TopicPartition>>();

        ExecutorService second = Executors.newSingleThreadExecutor();
        var stopSecond = new AtomicBoolean();
        var secondAssignment = new AtomicReference<Set<TopicPartition>>(Set.of());
        Future<?> secondRun = null;
        try (var first = consumerFactory.createConsumer(group, "first", null)) {
            first.subscribe(List.of(topic), recordingRevocations(revocations));
            pollUntil(first, () -> first.assignment().equals(all));
            revocations.clear();

            secondRun = second.submit(() -> {
                try (var consumer = consumerFactory.createConsumer(group, "second", null)) {
                    consumer.subscribe(List.of(topic));
                    while (!stopSecond.get()) {
                        consumer.poll(POLL);
                        secondAssignment.set(Set.copyOf(consumer.assignment()));
                    }
                }
            });

            var receivedSinceJoin = new HashSet<TopicPartition>();
            pollUntil(first, receivedSinceJoin, topic, () -> {
                var taken = secondAssignment.get();
                return !taken.isEmpty() && taken.size() + first.assignment().size() == PARTITIONS
                    && receivedSinceJoin.containsAll(first.assignment());
            });

            var kept = new HashSet<>(first.assignment());
            assertThat(kept).isNotEmpty();
            assertThat(revocations).allSatisfy(revoked -> assertThat(revoked).doesNotContainAnyElementsOf(kept));
            assertThat(revocations.stream().flatMap(Set::stream).collect(Collectors.toSet())).isEqualTo(secondAssignment.get());
            assertThat(receivedSinceJoin).containsAll(kept);
        } finally {
            stopSecond.set(true);
            second.shutdown();
            if (secondRun != null) {
                secondRun.get(REBALANCE_LIMIT.toSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    private static ConsumerRebalanceListener recordingRevocations(List<Set<TopicPartition>> revocations) {
        return new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                if (!partitions.isEmpty()) {
                    revocations.add(Set.copyOf(partitions));
                }
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
            }
        };
    }

    private static void pollUntil(Consumer<String, String> consumer, BooleanSupplier done) {
        var deadline = Instant.now().plus(REBALANCE_LIMIT);
        while (!done.getAsBoolean()) {
            assertThat(Instant.now()).isBefore(deadline);
            consumer.poll(POLL);
        }
    }

    /** Sends a record to every partition before each poll, so the partitions the consumer keeps have records throughout. */
    private void pollUntil(
        Consumer<String, String> consumer, Set<TopicPartition> received, String topic, BooleanSupplier done) {
        var deadline = Instant.now().plus(REBALANCE_LIMIT);
        do {
            assertThat(Instant.now()).isBefore(deadline);
            for (var partition = 0; partition < PARTITIONS; partition++) {
                kafka.send(topic, partition, null, "record").join();
            }
            consumer.poll(POLL).forEach(r -> received.add(new TopicPartition(r.topic(), r.partition())));
        } while (!done.getAsBoolean());
    }
}
