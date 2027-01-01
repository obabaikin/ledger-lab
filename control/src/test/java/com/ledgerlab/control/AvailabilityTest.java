package com.ledgerlab.control;

import static com.ledgerlab.control.Fixtures.mapOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerlab.control.availability.Availability;
import com.ledgerlab.control.availability.AvailabilityRepository;
import com.ledgerlab.control.availability.DayCount;
import com.ledgerlab.control.availability.Posting;
import com.ledgerlab.control.availability.ServiceLevels;
import com.ledgerlab.control.availability.Slo;
import com.ledgerlab.control.generator.GeneratorApi;
import com.ledgerlab.control.periods.PeriodLoad;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AvailabilityTest extends IntegrationTest {

    private static final long REQUESTS = 24_000;
    private static final Duration NOTICE = Duration.ofHours(3);

    private static final long TRANSFERS = 10_000;
    private static final int GUARANTEED_TPS = 1300;
    private static final String LEDGER = "ledger-0";
    private static final String GATEWAY = "gateway-7d9f-abcde";

    private static final YearMonth MONTH = YearMonth.of(2026, 11);
    private static final Instant MONTH_START = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant NEXT_MONTH = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-11-16T12:34:56Z");

    @Autowired Availability availability;
    @Autowired AvailabilityRepository repository;
    @Autowired DatabaseClock clock;

    private Instant minuteAgo(int minutes) {
        return NOW.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(minutes));
    }

    private void minute(Instant minute, long total, long errors, long busy) {
        jdbc.sql("INSERT INTO availability_minutes (minute, total, errors, busy) VALUES (:minute, :total, :errors, :busy)")
            .param("minute", Timestamp.from(minute))
            .param("total", total)
            .param("errors", errors)
            .param("busy", busy)
            .update();
    }

    private void postedMinute(Instant minute, long errors, @Nullable Long transfers, @Nullable Long withinTypical, @Nullable Long withinTail) {
        jdbc.sql(
            """
            INSERT INTO availability_minutes (minute, total, errors, busy, transfers, within_typical, within_tail)
            VALUES (:minute, :total, :errors, 0, :transfers, :withinTypical, :withinTail)
            """)
            .param("minute", Timestamp.from(minute))
            .param("total", REQUESTS)
            .param("errors", errors)
            .param("transfers", transfers)
            .param("withinTypical", withinTypical)
            .param("withinTail", withinTail)
            .update();
    }

    private void halfFailedForBoth(Instant minute) {
        postedMinute(minute, REQUESTS / 2, TRANSFERS, TRANSFERS / 2, TRANSFERS * 3 / 4);
    }

    private Posting posting() {
        return objectives().posting();
    }

    private static Posting.Target typical(Posting posting) {
        return posting.targets().getFirst();
    }

    private static Posting.Target tail(Posting posting) {
        return posting.targets().getLast();
    }

    private void started(String instance, Instant at) {
        repository.addStarts(List.of(new AvailabilityRepository.ServiceStart(instance, at)));
    }

    /** A pod that has run for a day, so that its next start is a restart in place. */
    private void running(String instance) {
        started(instance, NOW.minus(Duration.ofDays(1)));
    }

    private void chaos(Instant at) {
        jdbc.sql("INSERT INTO chaos_events (at, instances) VALUES (:at, ARRAY[:crashed])").param("at", Timestamp.from(at)).param("crashed", LEDGER).update();
    }

    private void pulse(Instant at, int tps, int seconds) {
        jdbc.sql("INSERT INTO load_pulses (at, tps, seconds, until) VALUES (:at, :tps, :seconds, :until)")
            .param("at", Timestamp.from(at))
            .param("tps", tps)
            .param("seconds", seconds)
            .param("until", Timestamp.from(at.plusSeconds(seconds)))
            .update();
    }

    private ServiceLevels objectives() {
        return availability.objectives(NOW);
    }

    private ServiceLevels onceOver() {
        return availability.objectives(MONTH, NEXT_MONTH);
    }

    /** For an hour of the real clock, which collect() goes by: its month may have ended since. */
    private ServiceLevels levelsOf(Instant hour) {
        return availability.objectives(YearMonth.from(hour.atOffset(ZoneOffset.UTC)), hour.plus(Duration.ofHours(1)));
    }

    private void goodMinute(Instant minute) {
        minute(minute, REQUESTS, 0, 0);
    }

    private void halfFailedMinute(Instant minute) {
        minute(minute, REQUESTS, REQUESTS / 2, 0);
    }

    private void window(Instant from, Instant to, Instant declaredAt) {
        jdbc.sql("INSERT INTO maintenance_windows (starts_at, ends_at, declared_at) VALUES (:from, :to, :declaredAt)")
            .param("from", Timestamp.from(from))
            .param("to", Timestamp.from(to))
            .param("declaredAt", Timestamp.from(declaredAt))
            .update();
    }

    private Slo slo() {
        return availability.slo(NOW);
    }

    private void generatorHandsOver(List<Map<String, Object>> minutes) {
        generator.answer("GET", GeneratorApi.MINUTES_PATH, 200, mapOf("minutes", minutes));
    }

    private static Map<String, Object> handedOver(Instant minute, long total, long errors, long busy) {
        return mapOf("minute", minute, "total", total, "errors", errors, "busy", busy);
    }

    @Test
    @DisplayName("availability is the share of judged requests answered; an error and a refusal as busy both fail a request")
    void availability_is_the_share_of_judged_requests_answered_an_error_and_a_refusal_as_busy_both_fail_a_request() {
        minute(minuteAgo(3), 1000, 3, 2);
        minute(minuteAgo(2), 1000, 0, 0);

        var slo = slo();

        assertThat(slo.judged()).isEqualTo(2000);
        assertThat(slo.failed()).isEqualTo(5);
        assertThat(slo.share()).isEqualTo(0.9975);
        assertThat(slo.busyShare()).isEqualTo(0.001);
    }

    @Test
    @DisplayName("a minute of 1000 requests with 10 refused as busy and no errors has 10 failed requests")
    void a_minute_of_1000_requests_with_10_refused_as_busy_and_no_errors_has_10_failed_requests() {
        minute(minuteAgo(2), 1000, 0, 10);

        var slo = slo();

        assertThat(slo.failed()).isEqualTo(10);
        assertThat(slo.share()).isEqualTo(0.99);
    }

    @Test
    @DisplayName("a minute without a request is not kept")
    void a_minute_without_a_request_is_not_kept() throws Exception {
        generatorHandsOver(List.of(handedOver(minuteAgo(3), REQUESTS, 0, 0), handedOver(minuteAgo(2), 0, 0, 0)));

        availability.collect();

        assertThat(jdbc.sql("SELECT count(*) FROM availability_minutes").query(Long.class).single()).isEqualTo(1);
        assertThat(slo().judged()).isEqualTo(REQUESTS);
    }

    @Test
    @DisplayName("before the first judged request there is no share, no budget used and no busy share, not 100 %, and nothing says since when")
    void before_the_first_judged_request_there_is_no_share_no_budget_used_and_no_busy_share_not_100_percent_and_nothing_says_since_when() {
        var slo = slo();

        assertThat(slo.share()).isNull();
        assertThat(slo.budgetUsed()).isNull();
        assertThat(slo.busyShare()).isNull();
        assertThat(slo.judged()).isZero();
        assertThat(slo.budget()).isNull();
        assertThat(slo.since()).isNull();
        assertThat(slo.month()).isEqualTo("2026-11");
        assertThat(slo.target()).isEqualByComparingTo("0.999");
    }

    @Test
    @DisplayName("exactly 99.90 % of the requests answered meets the target: the budget is 0.1 % of the judged requests, used exactly whole")
    void exactly_99_90_percent_of_the_requests_answered_meets_the_target_the_budget_is_0_1_percent_of_the_judged_requests_used_exactly_whole() {
        minute(minuteAgo(3), 500_000, 300, 200);
        minute(minuteAgo(2), 500_000, 500, 0);

        var slo = onceOver().slo();

        assertThat(slo.judged()).isEqualTo(1_000_000);
        assertThat(slo.budget()).isEqualTo(1000);
        assertThat(slo.share()).isEqualTo(0.999);
        assertThat(slo.budgetUsed()).isEqualTo(1.0);

        minute(minuteAgo(1), 1, 1, 0);
        assertThat(onceOver().slo().budgetUsed()).isGreaterThan(1.0);
    }

    @Test
    @DisplayName("without a posted transfer in the month both shares are null, not 100 %, and nothing says since when")
    void without_a_posted_transfer_in_the_month_both_shares_are_null_not_100_percent_and_nothing_says_since_when() {
        postedMinute(minuteAgo(4), 0, null, null, null);
        postedMinute(minuteAgo(3), 0, 0L, 0L, 0L);

        var posting = posting();

        assertThat(posting.judged()).isZero();
        assertThat(posting.since()).isNull();
        assertThat(posting.month()).isEqualTo("2026-11");
        assertThat(posting.targets()).extracting(Posting.Target::thresholdMs).containsExactly(3000L, 5000L);
        assertThat(posting.targets()).extracting(Posting.Target::target).usingElementComparator(BigDecimal::compareTo)
            .containsExactly(new BigDecimal("0.999"), new BigDecimal("0.9995"));
        assertThat(posting.targets()).allSatisfy(target -> {
            assertThat(target.share()).isNull();
            assertThat(target.budgetUsed()).isNull();
        });
    }

    @Test
    @DisplayName("20,000 transfers, 16 over 3 s and 5 over 5 s, no events: 99.92 % within 3 s and 99.975 % within 5 s, 80 % and 50 % of the budgets used")
    void twenty_thousand_transfers_16_over_3_s_and_5_over_5_s_no_events_99_92_percent_within_3_s_and_99_975_percent_within_5_s() {
        postedMinute(minuteAgo(3), 0, 12_000L, 12_000L - 10, 12_000L - 3);
        postedMinute(minuteAgo(2), 0, 8_000L, 8_000L - 6, 8_000L - 2);

        var posting = onceOver().posting();

        assertThat(posting.judged()).isEqualTo(20_000);
        assertThat(typical(posting).within()).isEqualTo(19_984);
        assertThat(typical(posting).share()).isEqualTo(0.9992);
        assertThat(typical(posting).budgetUsed()).isEqualTo(0.8);
        assertThat(tail(posting).share()).isEqualTo(0.99975);
        assertThat(tail(posting).budgetUsed()).isEqualTo(0.5);
        assertThat(slo().failed()).isZero();
    }

    @Test
    @DisplayName("exactly 99.90 % within 3 s uses exactly the whole budget: the target is met")
    void exactly_99_9_percent_within_3_s_uses_exactly_the_whole_budget_the_target_is_met() {
        postedMinute(minuteAgo(2), 0, TRANSFERS, TRANSFERS * 999 / 1000, TRANSFERS);

        var typical = typical(onceOver().posting());

        assertThat(typical.share()).isEqualTo(0.999);
        assertThat(typical.budgetUsed()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a minute in a window declared in time takes all its 100 transfers out of the count, the 90 fast ones too")
    void a_minute_in_a_window_declared_in_time_takes_all_its_100_transfers_out_of_the_count_the_90_fast_ones_too() {
        var inWindow = minuteAgo(20);
        postedMinute(inWindow, 0, 100L, 90L, 95L);
        window(inWindow, inWindow.plusSeconds(60), inWindow.minus(NOTICE));
        postedMinute(minuteAgo(5), 0, 1000L, 1000L, 1000L);

        var posting = posting();

        assertThat(posting.judged()).isEqualTo(1000);
        assertThat(posting.planned()).isEqualTo(100);
        assertThat(typical(posting).within()).isEqualTo(1000);
        assertThat(typical(posting).share()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a minute in a window declared in time takes all its 1000 requests out of availability, the 990 answered ones too")
    void a_minute_in_a_window_declared_in_time_takes_all_its_1000_requests_out_of_availability_the_990_answered_ones_too() {
        var inWindow = minuteAgo(20);
        minute(inWindow, 1000, 4, 6);
        window(inWindow, inWindow.plusSeconds(60), inWindow.minus(NOTICE));
        minute(minuteAgo(5), 2000, 0, 0);

        var slo = slo();

        assertThat(slo.planned()).isEqualTo(1000);
        assertThat(slo.judged()).isEqualTo(2000);
        assertThat(slo.failed()).isZero();
        assertThat(slo.share()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a minute during a crash takes all its 1000 requests out of availability as outside, the 990 answered ones too")
    void a_minute_during_a_crash_takes_all_its_1000_requests_out_of_availability_as_outside_the_990_answered_ones_too() {
        var crashed = minuteAgo(20);
        chaos(crashed.plusSeconds(10));
        minute(crashed, 1000, 10, 0);
        minute(minuteAgo(5), 2000, 0, 0);

        var slo = slo();

        assertThat(slo.outside()).isEqualTo(1000);
        assertThat(slo.judged()).isEqualTo(2000);
        assertThat(slo.failed()).isZero();
    }

    @Test
    @DisplayName("a minute with half its requests failed in a window declared in time is planned for both objectives")
    void a_minute_with_half_its_requests_failed_in_a_window_declared_in_time_is_planned_for_both_objectives() {
        var inWindow = minuteAgo(20);
        halfFailedForBoth(inWindow);
        window(inWindow, inWindow.plusSeconds(60), inWindow.minus(NOTICE));

        var objectives = objectives();

        assertThat(objectives.slo().planned()).isEqualTo(REQUESTS);
        assertThat(objectives.slo().judged()).isZero();
        assertThat(objectives.posting().planned()).isEqualTo(TRANSFERS);
        assertThat(objectives.posting().judged()).isZero();
    }

    @Test
    @DisplayName("minutes with half their requests failed during a crash and the 60 s after it are outside for both objectives; the minute after them is judged")
    void minutes_with_half_their_requests_failed_during_a_crash_and_the_60_s_after_it_are_outside_for_both_objectives_the_minute_after_them_is_judged() {
        var crashed = minuteAgo(20);
        chaos(crashed.plusSeconds(10));
        halfFailedForBoth(crashed);
        halfFailedForBoth(crashed.plusSeconds(60));
        halfFailedForBoth(crashed.plusSeconds(120));

        var objectives = objectives();

        assertThat(objectives.slo().outside()).isEqualTo(2 * REQUESTS);
        assertThat(objectives.slo().judged()).isEqualTo(REQUESTS);
        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS / 2);
        assertThat(objectives.posting().outside()).isEqualTo(2 * TRANSFERS);
        assertThat(objectives.posting().judged()).isEqualTo(TRANSFERS);
        assertThat(objectives.slo().share()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("minutes with half their requests failed during a pulse above the promised speed and the 30 s after it are outside; the minute after them is judged")
    void minutes_with_half_their_requests_failed_during_a_pulse_above_the_promised_speed_and_the_30_s_after_it_are_outside_the_minute_after_them_is_judged() {
        var pulsed = minuteAgo(20);
        pulse(pulsed.plusSeconds(10), 2000, 30);
        halfFailedForBoth(pulsed);
        halfFailedForBoth(pulsed.plusSeconds(60));
        halfFailedForBoth(pulsed.plusSeconds(120));

        var objectives = objectives();

        assertThat(objectives.slo().outside()).isEqualTo(2 * REQUESTS);
        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS / 2);
        assertThat(objectives.posting().outside()).isEqualTo(2 * TRANSFERS);
        assertThat(objectives.posting().judged()).isEqualTo(TRANSFERS);
    }

    @Test
    @DisplayName("a minute with half its requests failed during a pulse at the promised speed is judged")
    void a_minute_with_half_its_requests_failed_during_a_pulse_at_the_promised_speed_is_judged() {
        var pulsed = minuteAgo(20);
        pulse(pulsed.plusSeconds(10), GUARANTEED_TPS, 30);
        halfFailedForBoth(pulsed);

        var objectives = objectives();

        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS / 2);
        assertThat(objectives.slo().outside()).isZero();
        assertThat(objectives.posting().judged()).isEqualTo(TRANSFERS);
        assertThat(objectives.posting().outside()).isZero();
    }

    @Test
    @DisplayName("a crashed pod starting again once leaves the crash outside; starting twice makes every request of the crash judged")
    void a_crashed_pod_starting_again_once_leaves_the_crash_outside_starting_twice_makes_every_request_of_the_crash_judged() {
        running(LEDGER);
        var once = minuteAgo(30);
        chaos(once.plusSeconds(10));
        started(LEDGER, once.plusSeconds(40));
        halfFailedForBoth(once);
        halfFailedForBoth(once.plusSeconds(60));
        var twice = minuteAgo(15);
        chaos(twice.plusSeconds(10));
        started(LEDGER, twice.plusSeconds(40));
        started(LEDGER, twice.plusSeconds(100));
        halfFailedForBoth(twice);
        halfFailedForBoth(twice.plusSeconds(60));

        var objectives = objectives();

        assertThat(objectives.slo().outside()).isEqualTo(2 * REQUESTS);
        assertThat(objectives.slo().judged()).isEqualTo(2 * REQUESTS);
        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS);
        assertThat(objectives.posting().outside()).isEqualTo(2 * TRANSFERS);
        assertThat(objectives.posting().judged()).isEqualTo(2 * TRANSFERS);
    }

    @Test
    @DisplayName("a restart in place of a pod the crash did not crash makes the crash judged; so does any restart during a pulse")
    void a_restart_in_place_of_a_pod_the_crash_did_not_crash_makes_the_crash_judged_so_does_any_restart_during_a_pulse() {
        running(GATEWAY);
        running(LEDGER);
        var crashed = minuteAgo(30);
        chaos(crashed.plusSeconds(10));
        started(LEDGER, crashed.plusSeconds(40));
        started(GATEWAY, crashed.plusSeconds(50));
        halfFailedForBoth(crashed);
        var pulsed = minuteAgo(15);
        pulse(pulsed.plusSeconds(10), 2000, 30);
        started(LEDGER, pulsed.plusSeconds(20));
        halfFailedForBoth(pulsed);

        var objectives = objectives();

        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS);
        assertThat(objectives.slo().outside()).isZero();
        assertThat(objectives.posting().judged()).isEqualTo(2 * TRANSFERS);
        assertThat(objectives.posting().outside()).isZero();
    }

    @Test
    @DisplayName("a new pod's first start during a pulse is not a restart: the pulse stays outside")
    void a_new_pods_first_start_during_a_pulse_is_not_a_restart_the_pulse_stays_outside() {
        var pulsed = minuteAgo(15);
        pulse(pulsed.plusSeconds(10), 2000, 30);
        started(GATEWAY, pulsed.plusSeconds(20));
        halfFailedForBoth(pulsed);

        assertThat(objectives().slo().outside()).isEqualTo(REQUESTS);
    }

    @Test
    @DisplayName("a restart 50 s after a crash's aftermath still makes the crash judged; one 70 s after it does not")
    void a_restart_50_s_after_a_crashs_aftermath_still_makes_the_crash_judged_one_70_s_after_it_does_not() {
        running(GATEWAY);
        var within = minuteAgo(30);
        chaos(within.plusSeconds(10));
        started(GATEWAY, within.plusSeconds(10 + 60 + 50));
        halfFailedForBoth(within);
        var past = minuteAgo(15);
        chaos(past.plusSeconds(10));
        started(GATEWAY, past.plusSeconds(10 + 60 + 70));
        halfFailedForBoth(past);

        var objectives = objectives();

        assertThat(objectives.slo().failed()).isEqualTo(REQUESTS / 2);
        assertThat(objectives.slo().outside()).isEqualTo(REQUESTS);
    }

    @Test
    @DisplayName("old starts are deleted, but each pod keeps its newest start before the cutoff, so a later start is still a restart")
    void old_starts_are_deleted_but_each_pod_keeps_its_newest_start_before_the_cutoff_so_a_later_start_is_still_a_restart() {
        var cutoff = clock.now().minus(Duration.ofDays(2));
        started(LEDGER, cutoff.minus(Duration.ofDays(2)));
        started(LEDGER, cutoff.minus(Duration.ofDays(1)));
        started(LEDGER, cutoff.plus(Duration.ofHours(1)));
        started(GATEWAY, cutoff.minus(Duration.ofDays(1)));

        assertThat(repository.deleteStartsBefore(cutoff)).isEqualTo(1);

        assertThat(jdbc.sql("SELECT instance, started_at FROM service_starts ORDER BY instance, started_at").query().listOfRows()).containsExactly(
            Map.of("instance", GATEWAY, "started_at", Timestamp.from(cutoff.minus(Duration.ofDays(1)))),
            Map.of("instance", LEDGER, "started_at", Timestamp.from(cutoff.minus(Duration.ofDays(1)))),
            Map.of("instance", LEDGER, "started_at", Timestamp.from(cutoff.plus(Duration.ofHours(1)))));
    }

    @Test
    @DisplayName("a minute in a window declared three hours ahead does not use the budget; one in a window declared later does")
    void a_minute_in_a_window_declared_three_hours_ahead_does_not_use_the_budget_one_in_a_window_declared_later_does() {
        var inTime = minuteAgo(20);
        var late = minuteAgo(10);
        halfFailedMinute(inTime);
        halfFailedMinute(late);
        window(inTime.minusSeconds(60), inTime.plusSeconds(120), inTime.minusSeconds(60).minus(NOTICE));
        window(late.minusSeconds(60), late.plusSeconds(120), late.minusSeconds(60).minus(NOTICE).plusSeconds(1));

        var slo = slo();

        assertThat(slo.failed()).isEqualTo(REQUESTS / 2);
        assertThat(slo.judged()).isEqualTo(REQUESTS);
        assertThat(slo.planned()).isEqualTo(REQUESTS);
        assertThat(slo.share()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("a minute beside a window, or in a cancelled one, uses the budget")
    void a_minute_beside_a_window_or_in_a_cancelled_one_uses_the_budget() {
        var after = minuteAgo(20);
        var cancelled = minuteAgo(10);
        halfFailedMinute(after);
        halfFailedMinute(cancelled);
        window(after.minusSeconds(600), after, after.minus(Duration.ofDays(1)));
        window(cancelled, cancelled.plusSeconds(60), cancelled.minus(Duration.ofDays(1)));
        jdbc.sql("UPDATE maintenance_windows SET cancelled_at = declared_at + interval '1 hour' WHERE starts_at = :from")
            .param("from", Timestamp.from(cancelled))
            .update();

        var slo = slo();

        assertThat(slo.failed()).isEqualTo(REQUESTS);
        assertThat(slo.planned()).isZero();
    }

    @Test
    @DisplayName("the failed requests of the calendar month use its budget, from its first hour to its last; the hours beside it do not count")
    void the_failed_requests_of_the_calendar_month_use_its_budget_from_its_first_hour_to_its_last_the_hours_beside_it_do_not_count() {
        hour(MONTH_START.minus(Duration.ofHours(1)), 1_000_000, 300);
        hour(MONTH_START, 1_000_000, 70);
        hour(NEXT_MONTH.minus(Duration.ofHours(1)), 1_000_000, 40);
        hour(NEXT_MONTH, 1_000_000, 500);

        var slo = onceOver().slo();

        assertThat(slo.month()).isEqualTo("2026-11");
        assertThat(slo.ended()).isTrue();
        assertThat(slo.failed()).isEqualTo(70 + 40);
        assertThat(slo.judged()).isEqualTo(2_000_000);
        assertThat(slo.budget()).isEqualTo(2_000);
        assertThat(slo.since()).isNull();
        assertThat(slo.days()).containsExactly(new DayCount(LocalDate.of(2026, 11, 1), 70), new DayCount(LocalDate.of(2026, 11, 30), 40));
    }

    @Test
    @DisplayName("minutes not added up yet fall into the month by the minute: 23:59 into the old one, 00:00 into the new one")
    void minutes_not_added_up_yet_fall_into_the_month_by_the_minute_23_59_into_the_old_one_00_00_into_the_new_one() {
        minute(NEXT_MONTH.minusSeconds(60), 1000, 5, 0);
        minute(NEXT_MONTH, 1000, 20, 0);

        var now = NEXT_MONTH.plusSeconds(90);

        assertThat(availability.objectives(MONTH, now).slo().failed()).isEqualTo(5);
        assertThat(availability.objectives(now).slo().failed()).isEqualTo(20);
        assertThat(availability.objectives(now).slo().month()).isEqualTo("2026-12");
    }

    @Test
    @DisplayName("the budget of the month under way is of the requests forecast for all of it, the failed ones and the share stay as counted")
    void the_budget_of_the_month_under_way_is_of_the_requests_forecast_for_all_of_it_the_failed_ones_and_the_share_stay_as_counted() {
        hour(MONTH_START, 40_000_000, 10_000);
        hour(MONTH_START.plus(Duration.ofDays(1)), 40_000_000, 20_000);
        jdbc.sql("UPDATE availability_hours SET posted_judged = 1000000, posted_within_typical = 990000, posted_within_tail = 1000000 WHERE hour = :hour")
            .param("hour", Timestamp.from(MONTH_START))
            .update();

        var levels = availability.objectives(MONTH_START.plus(Duration.ofDays(2)));

        assertThat(levels.slo().ended()).isFalse();
        assertThat(levels.slo().judged()).isEqualTo(80_000_000);
        assertThat(levels.slo().budget()).isEqualTo(1_200_000);
        assertThat(levels.slo().failed()).isEqualTo(30_000);
        assertThat(levels.slo().budgetUsed()).isEqualTo(0.025);
        assertThat(levels.slo().share()).isEqualTo(0.999625);
        assertThat(typical(levels.posting()).budget()).isEqualTo(15_000);
        assertThat(tail(levels.posting()).budget()).isEqualTo(7_500);
    }

    @Test
    @DisplayName("a month counted from its 16th day is forecast from that day to its end, and once over has the budget of what it counted")
    void a_month_counted_from_its_16th_day_is_forecast_from_that_day_to_its_end_and_once_over_has_the_budget_of_what_it_counted() {
        var first = Instant.parse("2026-11-16T00:00:00Z");
        hour(first, 5_000_000, 100);

        var underWay = availability.objectives(first.plus(Duration.ofDays(5))).slo();

        assertThat(underWay.since()).isEqualTo(first);
        assertThat(underWay.budget()).isEqualTo(15_000);
        assertThat(onceOver().slo().budget()).isEqualTo(5_000);
        assertThat(onceOver().slo().since()).isEqualTo(first);
    }

    @Test
    @DisplayName("in the first 24 h of a bank without a month before there is no forecast: no budget and no budget used, but the share is there")
    void in_the_first_24_h_of_a_bank_without_a_month_before_there_is_no_forecast_no_budget_and_no_budget_used_but_the_share_is_there() {
        hour(MONTH_START, 1000, 10);

        var before = availability.objectives(MONTH_START.plus(Duration.ofDays(1)).minusSeconds(1)).slo();

        assertThat(before.budget()).isNull();
        assertThat(before.budgetUsed()).isNull();
        assertThat(before.share()).isEqualTo(0.99);
        assertThat(availability.objectives(MONTH_START.plus(Duration.ofDays(1))).slo().budget()).isEqualTo(30);
    }

    @Test
    @DisplayName("on the first day of a month its budget is of the volume of the month before, without its failures, and from the next midnight of its own")
    void on_the_first_day_of_a_month_its_budget_is_of_the_volume_of_the_month_before_without_its_failures_and_from_the_next_midnight_of_its_own() {
        hour(MONTH_START, 30_000_000, 9_000);
        alsoPosted(MONTH_START, 15_000_000);
        var atStart = availability.objectives(NEXT_MONTH);
        hour(NEXT_MONTH, 2_000_000, 310);
        alsoPosted(NEXT_MONTH, 4_000_000);

        var firstDay = availability.objectives(NEXT_MONTH.plus(Duration.ofDays(1)).minusSeconds(1));
        var secondDay = availability.objectives(NEXT_MONTH.plus(Duration.ofDays(1)));

        assertThat(atStart.slo().budget()).isEqualTo(31_000);
        assertThat(atStart.slo().share()).isNull();
        assertThat(atStart.slo().budgetUsed()).isNull();
        assertThat(typical(atStart.posting()).budgetUsed()).isNull();
        assertThat(firstDay.slo().budget()).isEqualTo(31_000);
        assertThat(firstDay.slo().failed()).isEqualTo(310);
        assertThat(firstDay.slo().budgetUsed()).isEqualTo(0.01);
        assertThat(typical(firstDay.posting()).budget()).isEqualTo(15_500);
        assertThat(tail(firstDay.posting()).budget()).isEqualTo(7_750);
        assertThat(secondDay.slo().budget()).isEqualTo(62_000);
        assertThat(typical(secondDay.posting()).budget()).isEqualTo(124_000);
    }

    @Test
    @DisplayName("a month before counted from its 16th day gives the first day the volume of those days, one with less than 24 h counted gives none")
    void a_month_before_counted_from_its_16th_day_gives_the_first_day_the_volume_of_those_days_one_with_less_than_24_h_gives_none() {
        hour(NEXT_MONTH.minus(Duration.ofHours(23)), 1_000_000, 0);
        assertThat(availability.slo(NEXT_MONTH).budget()).isNull();

        hour(Instant.parse("2026-11-16T00:00:00Z"), 14_000_000, 0);
        assertThat(availability.slo(NEXT_MONTH).budget()).isEqualTo(31_000);
    }

    @Test
    @DisplayName("the first day's budget stays the same when its first request is counted only at 05:00")
    void the_first_days_budget_stays_the_same_when_its_first_request_is_counted_only_at_05_00() {
        hour(MONTH_START, 30_000_000, 0);
        var before = availability.slo(NEXT_MONTH.plus(Duration.ofHours(5)));
        hour(NEXT_MONTH.plus(Duration.ofHours(5)), 1_000_000, 0);

        assertThat(before.budget()).isEqualTo(31_000);
        assertThat(availability.slo(NEXT_MONTH.plus(Duration.ofHours(6))).budget()).isEqualTo(31_000);
    }

    @Test
    @DisplayName("after a first day all left out of the count the second day's budget is still of the month before")
    void after_a_first_day_all_left_out_of_the_count_the_second_days_budget_is_still_of_the_month_before() {
        hour(MONTH_START, 30_000_000, 0);
        hour(NEXT_MONTH, 0, 0);
        hour(NEXT_MONTH.plus(Duration.ofDays(1)), 1_000_000, 0);

        assertThat(availability.slo(NEXT_MONTH.plus(Duration.ofHours(30))).budget()).isEqualTo(31_000);
    }

    @Test
    @DisplayName("transfers counted from a later day of the month before than its requests are forecast from that day")
    void transfers_counted_from_a_later_day_of_the_month_before_than_its_requests_are_forecast_from_that_day() {
        var later = Instant.parse("2026-11-16T00:00:00Z");
        hour(MONTH_START, 15_000_000, 0);
        hour(later, 15_000_000, 0);
        alsoPosted(later, 15_000_000);

        var levels = availability.objectives(NEXT_MONTH);

        assertThat(levels.slo().budget()).isEqualTo(31_000);
        assertThat(typical(levels.posting()).budget()).isEqualTo(31_000);
    }

    @Test
    @DisplayName("the last minute of the month before, not yet added up into its hour, counts in the first day's budget")
    void the_last_minute_of_the_month_before_not_yet_added_up_into_its_hour_counts_in_the_first_days_budget() {
        hour(MONTH_START, 29_000_000, 0);
        minute(NEXT_MONTH.minusSeconds(60), 1_000_000, 0, 0);

        assertThat(availability.slo(NEXT_MONTH).budget()).isEqualTo(31_000);
    }

    @Test
    @DisplayName("the forecast budget stays the same all day, whatever today counts, and changes at 00:00 UTC; the failed ones count at once")
    void the_forecast_budget_stays_the_same_all_day_whatever_today_counts_and_changes_at_midnight_utc_the_failed_ones_count_at_once() {
        var today = MONTH_START.plus(Duration.ofDays(2));
        hour(MONTH_START, 2_000_000, 100);
        alsoPosted(MONTH_START, 2_000_000);

        var atMidnight = availability.objectives(today);
        hour(today, 10_000_000, 500);
        alsoPosted(today, 10_000_000);
        var inTheEvening = availability.objectives(today.plus(Duration.ofHours(23)));
        var nextDay = availability.objectives(today.plus(Duration.ofDays(1)));

        assertThat(atMidnight.slo().budget()).isEqualTo(30_000);
        assertThat(inTheEvening.slo().budget()).isEqualTo(30_000);
        assertThat(inTheEvening.slo().failed()).isEqualTo(600);
        assertThat(inTheEvening.slo().budgetUsed()).isEqualTo(0.02);
        assertThat(nextDay.slo().budget()).isEqualTo(120_000);
        assertThat(typical(atMidnight.posting()).budget()).isEqualTo(30_000);
        assertThat(typical(inTheEvening.posting()).budget()).isEqualTo(30_000);
        assertThat(typical(nextDay.posting()).budget()).isEqualTo(120_000);
    }

    @Test
    @DisplayName("a month counted from the middle of a day is forecast from the first midnight with 24 h counted")
    void a_month_counted_from_the_middle_of_a_day_is_forecast_from_the_first_midnight_with_24_h_counted() {
        var first = Instant.parse("2026-11-16T12:00:00Z");
        hour(first, 1_000_000, 0);

        assertThat(availability.objectives(Instant.parse("2026-11-17T23:59:59Z")).slo().budget()).isNull();
        assertThat(availability.objectives(Instant.parse("2026-11-18T00:00:00Z")).slo().budget()).isEqualTo(9_666);
    }

    @Test
    @DisplayName("an hour without request counts, as before V16 filled them, is left out, its busy share too; since tells the first hour counted")
    void an_hour_without_request_counts_as_before_V16_filled_them_is_left_out_its_busy_share_too_since_tells_the_first_hour_counted() {
        var now = NOW;
        var firstHour = now.minus(Duration.ofDays(3)).truncatedTo(ChronoUnit.HOURS);
        hourWithoutRequestCounts(now.minus(Duration.ofDays(10)), 1_000_000, 500_000);
        hour(firstHour, 100_000, 10);

        var slo = availability.slo(now);

        assertThat(slo.judged()).isEqualTo(100_000);
        assertThat(slo.failed()).isEqualTo(10);
        assertThat(slo.busyShare()).isZero();
        assertThat(slo.since()).isEqualTo(firstHour);
        assertThat(slo.days()).containsExactly(new DayCount(dayOf(firstHour), 10));
    }

    @Test
    @DisplayName("after this version a control of the version before still stores a minute and adds up an hour, and the minute is judged")
    void after_this_version_a_control_of_the_version_before_still_stores_a_minute_and_adds_up_an_hour_and_the_minute_is_judged() {
        var minute = minuteAgo(2);
        jdbc.sql("INSERT INTO availability_minutes (minute, total, errors, busy, base_tps) VALUES (:minute, :total, :errors, :busy, :baseTps)")
            .param("minute", Timestamp.from(minute))
            .param("total", 1000)
            .param("errors", 3)
            .param("busy", 0)
            .param("baseTps", 400)
            .update();
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, bad_minutes, planned_minutes, outside_minutes, total, errors, busy,
                                            posted_judged, posted_within_typical, posted_within_tail, posted_planned, posted_outside)
            VALUES (:hour, 60, 1, 0, 0, 1000, 0, 0, 0, 0, 0, 0, 0)
            """).param("hour", Timestamp.from(NOW.minus(Duration.ofHours(3)).truncatedTo(ChronoUnit.HOURS))).update();

        var slo = slo();

        assertThat(slo.judged()).isEqualTo(1000);
        assertThat(slo.failed()).isEqualTo(3);
    }

    @Test
    @DisplayName("posted transfers counted for a few days only tell since which hour")
    void posted_transfers_counted_for_a_few_days_only_tell_since_which_hour() {
        var now = NOW;
        var firstHour = now.minus(Duration.ofDays(3)).truncatedTo(ChronoUnit.HOURS);
        hour(now.minus(Duration.ofDays(10)), 1000, 0);
        postedHour(firstHour, 1000, 1000);

        assertThat(availability.objectives(now).posting().since()).isEqualTo(firstHour);
    }

    private void postedHour(Instant within, long judged, long withinTypical) {
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, total, errors, busy,
                                            posted_judged, posted_within_typical, posted_within_tail)
            VALUES (date_trunc('hour', CAST(:within AS timestamptz), 'UTC'), 60, :total, 0, 0, :judged, :withinTypical, :judged)
            """)
            .param("within", Timestamp.from(within))
            .param("total", 60 * REQUESTS)
            .param("judged", judged)
            .param("withinTypical", withinTypical)
            .update();
    }

    private void alsoPosted(Instant hour, long judged) {
        jdbc.sql("UPDATE availability_hours SET posted_judged = :judged, posted_within_typical = :judged, posted_within_tail = :judged WHERE hour = :hour")
            .param("judged", judged)
            .param("hour", Timestamp.from(hour))
            .update();
    }

    private void hour(Instant within, long judged, long failed) {
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, total, errors, busy,
                                            requests_judged, requests_failed, requests_planned, requests_outside)
            VALUES (date_trunc('hour', CAST(:within AS timestamptz), 'UTC'), 60, :judged, :failed, 0, :judged, :failed, 0, 0)
            """)
            .param("within", Timestamp.from(within))
            .param("judged", judged)
            .param("failed", failed)
            .update();
    }

    private void hourWithoutRequestCounts(Instant within, long total, long busy) {
        jdbc.sql(
            """
            INSERT INTO availability_hours (hour, measured_minutes, bad_minutes, planned_minutes, total, errors, busy)
            VALUES (date_trunc('hour', CAST(:within AS timestamptz), 'UTC'), 60, 60, 0, :total, 0, :busy)
            """)
            .param("within", Timestamp.from(within))
            .param("total", total)
            .param("busy", busy)
            .update();
    }

    @Test
    @DisplayName("control asks the generator for the minutes after the last one it holds and keeps each minute once")
    void control_asks_the_generator_for_the_minutes_after_the_last_one_it_holds_and_keeps_each_minute_once() throws Exception {
        var first = minuteAgo(3);
        var second = minuteAgo(2);
        generatorHandsOver(List.of(handedOver(first, REQUESTS, 0, 0)));
        availability.collect();
        generatorHandsOver(List.of(handedOver(first, REQUESTS, REQUESTS, 0), handedOver(second, REQUESTS, REQUESTS, 0)));

        availability.collect();

        var asked = generator.calls.stream().filter(it -> it.path().equals(GeneratorApi.MINUTES_PATH)).toList();
        assertThat(asked).hasSize(2);
        assertThat(jdbc.sql("SELECT minute, errors FROM availability_minutes ORDER BY minute").query().listOfRows())
            .extracting(it -> it.get("errors"))
            .containsExactly(0L, REQUESTS);
        assertThat(slo().failed()).isEqualTo(REQUESTS);
    }

    @Test
    @DisplayName("an hour that is over is added up with its judged, failed, planned and outside requests, the same once its minutes are deleted")
    void an_hour_that_is_over_is_added_up_with_its_judged_failed_planned_and_outside_requests_the_same_once_its_minutes_are_deleted()
        throws Exception {
        var lastHour = clock.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(1));
        goodMinute(lastHour.plusSeconds(60));
        minute(lastHour.plusSeconds(120), REQUESTS, 30, 20);
        halfFailedMinute(lastHour.plusSeconds(600));
        window(lastHour.plusSeconds(600), lastHour.plusSeconds(900), lastHour.minus(Duration.ofDays(1)));
        halfFailedMinute(lastHour.plusSeconds(1200));
        chaos(lastHour.plusSeconds(1200));
        generatorHandsOver(List.of());
        prometheus.status = 503;
        var before = levelsOf(lastHour).slo();

        availability.collect();

        assertThat(jdbc.sql(
            """
            SELECT total, errors, busy, requests_judged, requests_failed, requests_planned, requests_outside FROM availability_hours
            """).query().listOfRows())
            .containsExactly(mapOf(
                "total", 4 * REQUESTS, "errors", 30 + REQUESTS, "busy", 20L, "requests_judged", 2 * REQUESTS, "requests_failed", 50L,
                "requests_planned", REQUESTS, "requests_outside", REQUESTS));
        assertThat(levelsOf(lastHour).slo()).isEqualTo(before);
        jdbc.sql("DELETE FROM availability_minutes WHERE minute < :hourEnd").param("hourEnd", Timestamp.from(lastHour.plus(Duration.ofHours(1)))).update();
        assertThat(levelsOf(lastHour).slo()).isEqualTo(before);
        assertThat(before.judged()).isEqualTo(2 * REQUESTS);
        assertThat(before.since()).isEqualTo(lastHour);
    }

    @Test
    @DisplayName("an hour that is over keeps its planned and outside requests and its posted transfers once its minutes are deleted")
    void an_hour_that_is_over_keeps_its_planned_and_outside_requests_and_its_posted_transfers_once_its_minutes_are_deleted() throws Exception {
        var lastHour = clock.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(1));
        halfFailedForBoth(lastHour.plusSeconds(60));
        postedMinute(lastHour.plusSeconds(120), 0, TRANSFERS, TRANSFERS / 2, TRANSFERS);
        halfFailedForBoth(lastHour.plusSeconds(600));
        window(lastHour.plusSeconds(600), lastHour.plusSeconds(660), lastHour.minus(Duration.ofDays(1)));
        halfFailedForBoth(lastHour.plusSeconds(1200));
        chaos(lastHour.plusSeconds(1200));
        postedMinute(lastHour.plusSeconds(1800), 0, null, null, null);
        generatorHandsOver(List.of());
        prometheus.status = 503;
        var before = levelsOf(lastHour);

        availability.collect();

        assertThat(jdbc.sql(
            """
            SELECT measured_minutes, requests_judged, requests_failed, requests_planned, requests_outside,
                   posted_judged, posted_within_typical, posted_within_tail, posted_planned, posted_outside
            FROM availability_hours
            """)
            .query().listOfRows())
            .containsExactly(mapOf(
                "measured_minutes", 5, "requests_judged", 3 * REQUESTS, "requests_failed", REQUESTS / 2,
                "requests_planned", REQUESTS, "requests_outside", REQUESTS,
                "posted_judged", 2 * TRANSFERS, "posted_within_typical", TRANSFERS, "posted_within_tail", TRANSFERS * 3 / 4 + TRANSFERS,
                "posted_planned", TRANSFERS, "posted_outside", TRANSFERS));
        assertThat(levelsOf(lastHour)).isEqualTo(before);
        jdbc.sql("DELETE FROM availability_minutes WHERE minute < :hourEnd").param("hourEnd", Timestamp.from(lastHour.plus(Duration.ofHours(1)))).update();
        assertThat(levelsOf(lastHour)).isEqualTo(before);
        assertThat(before.posting().judged()).isEqualTo(2 * TRANSFERS);
        assertThat(before.posting().since()).isEqualTo(lastHour);
        assertThat(before.slo().outside()).isEqualTo(REQUESTS);
    }

    @Test
    @DisplayName("a period's load is the lowest and highest base of its minutes and the highest pulse that met it, none of the hours beside it")
    void a_periods_load_is_the_lowest_and_highest_base_of_its_minutes_and_the_highest_pulse_that_met_it_none_of_the_hours_beside_it()
        throws Exception {
        var hour = clock.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(2));
        var next = hour.plus(Duration.ofHours(1));
        generatorHandsOver(List.of(
            mapOf("minute", hour.minusSeconds(60), "baseTps", 200, "total", REQUESTS, "errors", 0, "busy", 0),
            mapOf("minute", hour, "baseTps", 300, "total", REQUESTS, "errors", 0, "busy", 0),
            mapOf("minute", hour.plusSeconds(1800), "baseTps", 800, "total", REQUESTS, "errors", 0, "busy", 0),
            mapOf("minute", next, "baseTps", 900, "total", REQUESTS, "errors", 0, "busy", 0)));
        availability.collect();
        pulse(hour.minusSeconds(10), 1400, 20);
        pulse(hour.plusSeconds(600), 1000, 30);
        pulse(next, 2000, 10);

        assertThat(repository.loadBetween(hour, next)).isEqualTo(new PeriodLoad(300, 800, 1400));
        assertThat(repository.loadBetween(next.plus(Duration.ofHours(1)), next.plus(Duration.ofHours(2)))).isEqualTo(new PeriodLoad(null, null, null));
    }

    private static LocalDate dayOf(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC).toLocalDate();
    }

    @Test
    @DisplayName("the days are UTC days: failed requests at 23:59 and at 00:00 fall on two days")
    void the_days_are_utc_days_failed_requests_at_23_59_and_at_00_00_fall_on_two_days() {
        var midnight = NOW.truncatedTo(ChronoUnit.DAYS).minus(Duration.ofDays(1));
        postedMinute(midnight.minusSeconds(60), REQUESTS / 2, 100L, 90L, 99L);
        postedMinute(midnight, REQUESTS / 4, 100L, 80L, 98L);

        var objectives = objectives();

        assertThat(objectives.slo().days()).containsExactly(
            new DayCount(dayOf(midnight.minusSeconds(60)), REQUESTS / 2), new DayCount(dayOf(midnight), REQUESTS / 4));
        assertThat(typical(objectives.posting()).days()).containsExactly(
            new DayCount(dayOf(midnight.minusSeconds(60)), 10), new DayCount(dayOf(midnight), 20));
        assertThat(tail(objectives.posting()).days()).containsExactly(
            new DayCount(dayOf(midnight.minusSeconds(60)), 1), new DayCount(dayOf(midnight), 2));
    }

    @Test
    @DisplayName("a day counts only what was judged: a minute with half its requests failed in a window declared in time and a pulse of 1400 are not in it")
    void a_day_counts_only_what_was_judged_a_planned_minute_with_half_its_requests_failed_and_a_pulse_of_1400_are_not_in_it() {
        var day = NOW.truncatedTo(ChronoUnit.DAYS).minus(Duration.ofDays(2)).plus(Duration.ofHours(10));
        halfFailedForBoth(day);
        window(day, day.plusSeconds(60), day.minus(NOTICE));
        pulse(day.plusSeconds(600), 1400, 30);
        halfFailedForBoth(day.plusSeconds(600));
        halfFailedForBoth(day.plusSeconds(1200));

        var objectives = objectives();

        assertThat(objectives.slo().days()).containsExactly(new DayCount(dayOf(day), REQUESTS / 2));
        assertThat(typical(objectives.posting()).days()).containsExactly(new DayCount(dayOf(day), TRANSFERS / 2));
        assertThat(tail(objectives.posting()).days()).containsExactly(new DayCount(dayOf(day), TRANSFERS / 4));
    }

    @Test
    @DisplayName("only the month's days are shown, a day without a failed request too; the time to posting shows none before it was first counted")
    void only_the_months_days_are_shown_a_day_without_a_failed_request_too_the_time_to_posting_shows_none_before_it_was_first_counted() {
        hour(MONTH_START.minus(Duration.ofHours(1)), 1000, 3);
        hour(MONTH_START, 1000, 2);
        hour(MONTH_START.plus(Duration.ofDays(9)), 1000, 0);
        postedHour(MONTH_START.plus(Duration.ofDays(9)).plus(Duration.ofHours(1)), 1000, 990);

        var objectives = objectives();

        assertThat(objectives.slo().days()).containsExactly(
            new DayCount(LocalDate.of(2026, 11, 1), 2), new DayCount(LocalDate.of(2026, 11, 10), 0));
        assertThat(typical(objectives.posting()).days()).containsExactly(new DayCount(LocalDate.of(2026, 11, 10), 10));
    }

    @Test
    @DisplayName("failed requests of an hour not added up yet already show in their day, beside the hours added up before it")
    void failed_requests_of_an_hour_not_added_up_yet_already_show_in_their_day_beside_the_hours_added_up_before_it() {
        var hour = NOW.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(3));
        hour(hour.minus(Duration.ofHours(1)), 1000, 2);
        halfFailedMinute(hour.plusSeconds(300));

        var days = availability.objectives(hour.plusSeconds(600)).slo().days();

        var counted = days.stream().mapToLong(DayCount::count).sum();
        assertThat(counted).isEqualTo(2 + REQUESTS / 2);
        assertThat(days.getLast().day()).isEqualTo(dayOf(hour));
    }

    @Test
    @DisplayName("minutes older than their retention are deleted by whole hours, the newer ones stay")
    void minutes_older_than_their_retention_are_deleted_by_whole_hours_the_newer_ones_stay() {
        var now = clock.now();
        goodMinute(now.minus(Duration.ofHours(50)).truncatedTo(ChronoUnit.MINUTES));
        goodMinute(now.minus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.MINUTES));

        assertThat(availability.deleteOldMinutes(now)).isEqualTo(1);

        assertThat(jdbc.sql("SELECT count(*) FROM availability_minutes").query(Long.class).single()).isEqualTo(1);
    }
}
