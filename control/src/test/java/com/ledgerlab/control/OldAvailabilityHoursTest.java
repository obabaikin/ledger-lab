package com.ledgerlab.control;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerlab.control.availability.Availability;
import com.ledgerlab.control.availability.DayCount;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;

/** The migration that counts the requests of the hours summed up before requests were counted, from their own sums. */
class OldAvailabilityHoursTest extends IntegrationTest {

    private static final String MIGRATION = "db/migration/V16__availability_old_hours.sql";

    @Autowired Availability availability;
    @Autowired DatabaseClock clock;

    record RequestCounts(long judged, long failed, long planned, long outside) {
    }

    private Instant hourAgo(int hours) {
        return clock.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(hours));
    }

    /** As the version before requests were counted summed it up: no request counts. */
    private void oldHour(Instant hour, long total, long errors, long busy, int plannedMinutes, int outsideMinutes) {
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, bad_minutes, planned_minutes, outside_minutes, total, errors, busy)
            VALUES (:hour, 60, 0, :planned, :outside, :total, :errors, :busy)
            """)
            .param("hour", Timestamp.from(hour))
            .param("planned", plannedMinutes)
            .param("outside", outsideMinutes)
            .param("total", total)
            .param("errors", errors)
            .param("busy", busy)
            .update();
    }

    private void migrate() throws IOException {
        jdbc.sql(new ClassPathResource(MIGRATION).getContentAsString(StandardCharsets.UTF_8)).update();
    }

    private RequestCounts counts(Instant hour) {
        return jdbc.sql("SELECT requests_judged AS judged, requests_failed AS failed, requests_planned AS planned, requests_outside AS outside FROM availability_hours WHERE hour = :hour")
            .param("hour", Timestamp.from(hour))
            .query(RequestCounts.class)
            .single();
    }

    @Test
    @DisplayName("an old hour without a planned or outside minute has all its requests judged, its errors and busy refusals failed")
    void an_old_hour_without_a_planned_or_outside_minute_has_all_its_requests_judged_its_errors_and_busy_refusals_failed() throws IOException {
        var hour = hourAgo(5);
        oldHour(hour, 1000, 3, 2, 0, 0);

        migrate();

        assertThat(counts(hour)).isEqualTo(new RequestCounts(1000, 5, 0, 0));
    }

    @Test
    @DisplayName("an old hour with a planned minute has all its requests planned, none judged or failed")
    void an_old_hour_with_a_planned_minute_has_all_its_requests_planned_none_judged_or_failed() throws IOException {
        var hour = hourAgo(5);
        oldHour(hour, 1000, 3, 2, 5, 0);

        migrate();

        assertThat(counts(hour)).isEqualTo(new RequestCounts(0, 0, 1000, 0));
    }

    @Test
    @DisplayName("an old hour with an outside minute and none planned has all its requests outside, none judged")
    void an_old_hour_with_an_outside_minute_and_none_planned_has_all_its_requests_outside_none_judged() throws IOException {
        var hour = hourAgo(5);
        oldHour(hour, 1000, 3, 2, 0, 3);

        migrate();

        assertThat(counts(hour)).isEqualTo(new RequestCounts(0, 0, 0, 1000));
    }

    @Test
    @DisplayName("an old hour with planned and outside minutes is planned, not outside")
    void an_old_hour_with_planned_and_outside_minutes_is_planned_not_outside() throws IOException {
        var hour = hourAgo(5);
        oldHour(hour, 1000, 3, 2, 2, 3);

        migrate();

        assertThat(counts(hour)).isEqualTo(new RequestCounts(0, 0, 1000, 0));
    }

    @Test
    @DisplayName("an hour that already has request counts keeps them, one summed up to zeros too")
    void an_hour_that_already_has_request_counts_keeps_them_one_summed_up_to_zeros_too() throws IOException {
        var counted = hourAgo(5);
        var zeros = hourAgo(6);
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, planned_minutes, outside_minutes, total, errors, busy,
                                            requests_judged, requests_failed, requests_planned, requests_outside)
            VALUES (:counted, 60, 0, 0, 1000, 3, 2, 400, 1, 500, 100), (:zeros, 60, 0, 0, 1000, 3, 2, 0, 0, 0, 0)
            """)
            .param("counted", Timestamp.from(counted))
            .param("zeros", Timestamp.from(zeros))
            .update();

        migrate();

        assertThat(counts(counted)).isEqualTo(new RequestCounts(400, 1, 500, 100));
        assertThat(counts(zeros)).isEqualTo(new RequestCounts(0, 0, 0, 0));
    }

    @Test
    @DisplayName("after the migration availability counts an old hour: its judged and failed requests, its busy share, and since tells its hour")
    void after_the_migration_availability_counts_an_old_hour_its_judged_and_failed_requests_its_busy_share_and_since_tells_its_hour() throws IOException {
        var now = clock.now();
        var oldHour = now.minus(Duration.ofDays(10)).truncatedTo(ChronoUnit.HOURS);
        oldHour(oldHour, 1000, 3, 2, 0, 0);

        migrate();
        var slo = availability.slo(now);

        assertThat(slo.judged()).isEqualTo(1000);
        assertThat(slo.failed()).isEqualTo(5);
        assertThat(slo.busyShare()).isEqualTo(0.002);
        assertThat(slo.since()).isEqualTo(oldHour);
        assertThat(slo.days()).containsExactly(new DayCount(oldHour.atOffset(ZoneOffset.UTC).toLocalDate(), 5));
    }
}
