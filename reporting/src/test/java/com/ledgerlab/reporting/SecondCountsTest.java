package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import com.ledgerlab.common.RejectReason;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SecondCountsTest extends IntegrationTest {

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
}
