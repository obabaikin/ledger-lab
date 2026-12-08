package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import com.ledgerlab.common.RejectReason;
import com.ledgerlab.reporting.kafka.TransferEventsConsumer;
import com.ledgerlab.reporting.persistence.StatsChange;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

class SecondCountsTest extends IntegrationTest {

    private static final long WAIT_SECONDS = 10;

    @Autowired TransferEventsConsumer consumer;
    @Autowired ObjectMapper objectMapper;

    @Test
    @DisplayName("a batch delivered again changes no sum")
    void a_batch_delivered_again_changes_no_sum() {
        var ended = lastEndedPeriod();
        var postedCommand = command(100, ended.start().plusSeconds(1));
        var rejectedCommand = command(100, ended.start().plusSeconds(1));
        var commands = List.of(
            record(commandsPartition(0), objectMapper.writeValueAsString(postedCommand)),
            record(commandsPartition(1), objectMapper.writeValueAsString(rejectedCommand)));
        var results = List.of(
            record(resultsPartition(0), objectMapper.writeValueAsString(posted(postedCommand, ended.end()))),
            record(resultsPartition(1), objectMapper.writeValueAsString(rejected(rejectedCommand, RejectReason.INSUFFICIENT_FUNDS, ended.end()))));

        for (var delivery = 0; delivery < 2; delivery++) {
            tx.executeWithoutResult(status -> consumer.onCommands(commands));
            tx.executeWithoutResult(status -> consumer.onResults(results));
        }

        var stats = seconds.sum(ended);
        assertThat(stats.accepted()).isEqualTo(2);
        assertThat(stats.commandsSeen()).isEqualTo(2);
        assertThat(stats.posted()).isEqualTo(1);
        assertThat(stats.rejected()).isEqualTo(1);
        assertThat(stats.postedAmountCents()).isEqualTo(100);
        assertThat(stats.rejectionsByReason()).containsExactly(entry(RejectReason.INSUFFICIENT_FUNDS.name(), 1L));
    }

    @Test
    @DisplayName("a batch from two partitions writes each partition's numbers in its own row of the same second")
    void a_batch_from_two_partitions_writes_each_partitions_numbers_in_its_own_row_of_the_same_second() {
        var second = lastEndedPeriod().start().plusSeconds(1);
        var onPartition0 = command(100, second);
        var onPartition1 = command(200, second.plusMillis(300));
        var alsoOnPartition1 = command(400, second.plusMillis(600));

        consumer.onCommands(List.of(
            record(commandsPartition(0), objectMapper.writeValueAsString(onPartition0)),
            record(commandsPartition(1), objectMapper.writeValueAsString(onPartition1)),
            record(commandsPartition(1), objectMapper.writeValueAsString(alsoOnPartition1))));
        consumer.onResults(List.of(
            record(resultsPartition(0), objectMapper.writeValueAsString(posted(onPartition0, second))),
            record(resultsPartition(1), objectMapper.writeValueAsString(posted(onPartition1, second))),
            record(resultsPartition(1), objectMapper.writeValueAsString(rejected(alsoOnPartition1, RejectReason.INSUFFICIENT_FUNDS, second)))));

        assertThat(jdbcTemplate.queryForList(
            """
            SELECT concat_ws(' ', topic, kafka_partition, accepted, commands_seen, posted, rejected, posted_amount_cents)
            FROM second_counts WHERE second = ?
            """,
            String.class, second.atOffset(ZoneOffset.UTC)))
            .containsExactlyInAnyOrder(
                props.transfersTopic() + " 0 1 1 0 0 0",
                props.transfersTopic() + " 1 2 2 0 0 0",
                props.resultsTopic() + " 0 0 0 1 0 100",
                props.resultsTopic() + " 1 0 0 1 1 200");
        assertThat(jdbcTemplate.queryForList(
            "SELECT concat_ws(' ', topic, kafka_partition, reject_reason, rejected) FROM second_reject_counts WHERE second = ?",
            String.class, second.atOffset(ZoneOffset.UTC)))
            .containsExactly(props.resultsTopic() + " 1 " + RejectReason.INSUFFICIENT_FUNDS.name() + " 1");
    }

    @Test
    @DisplayName("a period's sum adds the numbers in second_stats to the ones in second_counts")
    void a_periods_sum_adds_the_numbers_in_second_stats_to_the_ones_in_second_counts() {
        var ended = lastEndedPeriod();
        writtenToSecondStats(ended.start().plusSeconds(1));
        writtenToSecondCounts(ended.start().plusSeconds(2));

        var stats = seconds.sum(ended);

        assertThat(stats.accepted()).isEqualTo(3);
        assertThat(stats.commandsSeen()).isEqualTo(3);
        assertThat(stats.posted()).isEqualTo(1);
        assertThat(stats.rejected()).isEqualTo(2);
        assertThat(stats.postedAmountCents()).isEqualTo(100);
        assertThat(stats.rejectionsByReason()).containsExactly(entry(RejectReason.INSUFFICIENT_FUNDS.name(), 2L));
    }

    @Test
    void old_numbers_are_deleted_from_second_stats_and_second_counts() {
        var ended = lastEndedPeriod();
        writtenToSecondStats(ended.start().plusSeconds(1));
        writtenToSecondCounts(ended.start().plusSeconds(2));

        tx.executeWithoutResult(status -> seconds.deleteBefore(ended.end()));

        assertThat(seconds.sum(ended).accepted()).isZero();
        assertThat(seconds.sum(ended).rejectionsByReason()).isEmpty();
    }

    private void writtenToSecondStats(Instant second) {
        jdbcTemplate.update(
            "INSERT INTO second_stats (second, accepted, commands_seen, posted, rejected, posted_amount_cents) VALUES (?, 1, 1, 0, 1, 0)",
            second.atOffset(ZoneOffset.UTC));
        jdbcTemplate.update(
            "INSERT INTO second_rejections (second, reject_reason, rejected) VALUES (?, ?, 1)",
            second.atOffset(ZoneOffset.UTC), RejectReason.INSUFFICIENT_FUNDS.name());
    }

    private void writtenToSecondCounts(Instant second) {
        jdbcTemplate.update(
            """
            INSERT INTO second_counts (second, topic, kafka_partition, accepted, commands_seen, posted, rejected, posted_amount_cents)
            VALUES (?, ?, 0, 2, 2, 1, 1, 100)
            """,
            second.atOffset(ZoneOffset.UTC), props.resultsTopic());
        jdbcTemplate.update(
            "INSERT INTO second_reject_counts (second, topic, kafka_partition, reject_reason, rejected) VALUES (?, ?, 0, ?, 1)",
            second.atOffset(ZoneOffset.UTC), props.resultsTopic(), RejectReason.INSUFFICIENT_FUNDS.name());
    }

    @Test
    @DisplayName("consumers of two partitions add to the same second without waiting for each other")
    void consumers_of_two_partitions_add_to_the_same_second_without_waiting_for_each_other() throws Exception {
        var ended = lastEndedPeriod();
        var second = ended.start().plusSeconds(1);
        var firstWrote = new CountDownLatch(1);
        var secondCommitted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);

        try {
            var first = pool.submit(() -> tx.executeWithoutResult(status -> {
                seconds.add(List.of(accepted(second, commandsPartition(0))));
                firstWrote.countDown();
                awaitOrFail(secondCommitted);
            }));
            assertThat(firstWrote.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            var other = pool.submit(() -> tx.executeWithoutResult(status -> seconds.add(List.of(accepted(second, commandsPartition(1))))));
            other.get(WAIT_SECONDS, TimeUnit.SECONDS);
            secondCommitted.countDown();
            first.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            secondCommitted.countDown();
            pool.shutdownNow();
        }

        assertThat(seconds.sum(ended).accepted()).isEqualTo(2);
    }

    private static StatsChange accepted(Instant second, TopicPartition source) {
        return new StatsChange(second, source, true, true, false, false, 0, null);
    }

    private static ConsumerRecord<String, String> record(TopicPartition source, String payload) {
        return new ConsumerRecord<>(source.topic(), source.partition(), 0, null, payload);
    }

    private static void awaitOrFail(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("the other partition's consumer did not commit in " + WAIT_SECONDS + " s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the other partition's consumer", e);
        }
    }
}
