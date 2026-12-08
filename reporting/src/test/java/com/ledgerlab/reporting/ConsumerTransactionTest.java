package com.ledgerlab.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerlab.reporting.kafka.TransferEventsConsumer;
import java.time.Instant;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.ObjectMapper;

class ConsumerTransactionTest extends IntegrationTest {

    private static final String REFUSE_NUMBERS = "ALTER TABLE second_counts ADD CONSTRAINT refuse_numbers CHECK (false) NOT VALID";

    @Autowired TransferEventsConsumer consumer;
    @Autowired ObjectMapper objectMapper;

    @AfterEach
    void numbersTakenAgain() {
        jdbcTemplate.update("ALTER TABLE second_counts DROP CONSTRAINT IF EXISTS refuse_numbers");
    }

    @Test
    void a_command_whose_numbers_cannot_be_written_leaves_no_row() {
        var command = command(100, Instant.now());
        jdbcTemplate.update(REFUSE_NUMBERS);

        assertThatThrownBy(() -> consumer.onCommands(List.of(record(props.transfersTopic(), objectMapper.writeValueAsString(command)))))
            .isInstanceOf(DataAccessException.class);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM transfer_stats", Long.class)).isZero();
    }

    @Test
    void a_result_whose_numbers_cannot_be_written_leaves_the_row_without_its_outcome() {
        var command = command(100, Instant.now());
        store(command);
        jdbcTemplate.update(REFUSE_NUMBERS);

        assertThatThrownBy(() -> consumer.onResults(List.of(record(props.resultsTopic(), objectMapper.writeValueAsString(posted(command, Instant.now()))))))
            .isInstanceOf(DataAccessException.class);

        assertThat(jdbcTemplate.queryForList("SELECT outcome FROM transfer_stats", String.class)).containsExactly((String) null);
    }

    private static ConsumerRecord<String, String> record(String topic, String payload) {
        return new ConsumerRecord<>(topic, 0, 0, null, payload);
    }
}
