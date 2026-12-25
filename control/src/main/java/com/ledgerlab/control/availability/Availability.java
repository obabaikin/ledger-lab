package com.ledgerlab.control.availability;

import com.ledgerlab.control.ControlProperties;
import com.ledgerlab.control.DatabaseClock;
import com.ledgerlab.control.generator.GeneratorClient;
import com.ledgerlab.control.generator.MinutesPage;
import com.ledgerlab.control.http.Reply;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class Availability {

    private static final Logger log = LoggerFactory.getLogger(Availability.class);

    public static final int MONTHS_SERVED = 12;
    private static final Duration FORECAST_AFTER = Duration.ofDays(1);

    private final AvailabilityRepository minutes;
    private final GeneratorClient generator;
    private final PostingCollector posting;
    private final DatabaseClock clock;
    private final ControlProperties.Availability props;
    private final ControlProperties.Posting postingProps;
    private final AvailabilityRepository.Rules rules;
    private volatile boolean lastAnswered = true;

    public Availability(
        AvailabilityRepository minutes,
        GeneratorClient generator,
        PostingCollector posting,
        DatabaseClock clock,
        ControlProperties props
    ) {
        this.minutes = minutes;
        this.generator = generator;
        this.posting = posting;
        this.clock = clock;
        this.props = props.availability();
        this.postingProps = props.posting();
        var outside = props.outside();
        this.rules = new AvailabilityRepository.Rules(
            props.maintenance().notice(), outside.guaranteedTps(),
            outside.chaosAftermath(), outside.loadAftermath(), outside.restartMargin());
    }

    @Scheduled(fixedDelayString = "${control.availability.poll-interval}", initialDelayString = "${control.availability.poll-interval}")
    public void collect() throws InterruptedException {
        var reply = generator.minutesAfter(minutes.lastMinute());
        var answered = reply instanceof Reply.Answered<MinutesPage>;
        if (reply instanceof Reply.Answered<MinutesPage>(var code, var page)) {
            minutes.insert(Objects.requireNonNull(page, "the minutes of an answered call").minutes());
        }
        if (answered != lastAnswered) {
            log.warn("Minutes of the clients' answers read: {}; the generator hands over those it kept once it answers again", answered);
        }
        lastAnswered = answered;
        posting.collect(clock.now());
        minutes.rollUpHours(clock.now(), props.minutesRetention(), rules);
    }

    public Slo slo(Instant now) {
        return objectives(now).slo();
    }

    /** The month {@code now} is in. */
    public ServiceLevels objectives(Instant now) {
        return objectives(monthOf(now), now);
    }

    /** Both objectives from the same reads of the minutes, so that they cover the same ones. */
    public ServiceLevels objectives(YearMonth month, Instant now) {
        var counts = counts(month);
        var days = minutes.byDayBetween(startOf(month), startOf(month.plusMonths(1)), rules);
        return new ServiceLevels(slo(month, counts, days, now), posting(month, counts, days, now));
    }

    /** The last {@link #MONTHS_SERVED} months, oldest first; a month without a count is left out. */
    public List<MonthLevels> months(Instant now) {
        var current = monthOf(now);
        return IntStream.rangeClosed(1 - MONTHS_SERVED, 0)
            .mapToObj(current::plusMonths)
            .flatMap(month -> monthLevels(month, now).stream())
            .toList();
    }

    public static boolean serves(YearMonth month, Instant now) {
        var current = monthOf(now);
        return !month.isAfter(current) && month.isAfter(current.minusMonths(MONTHS_SERVED));
    }

    private Optional<MonthLevels> monthLevels(YearMonth month, Instant now) {
        var counts = counts(month);
        if (counts.total() == 0 && counts.postingSince() == null) {
            return Optional.empty();
        }
        var slo = slo(month, counts, List.of(), now);
        var posting = posting(month, counts, List.of(), now);
        return Optional.of(new MonthLevels(
            slo.month(),
            slo.ended(),
            new MonthLevels.Level(slo.share(), slo.budgetUsed()),
            posting.targets().stream().map(target -> new MonthLevels.Level(target.share(), target.budgetUsed())).toList()));
    }

    private AvailabilityRepository.Counts counts(YearMonth month) {
        return minutes.countsBetween(startOf(month), startOf(month.plusMonths(1)), rules);
    }

    private static YearMonth monthOf(Instant instant) {
        return YearMonth.from(instant.atOffset(ZoneOffset.UTC));
    }

    private static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static boolean ended(YearMonth month, Instant now) {
        return !startOf(month.plusMonths(1)).isAfter(now);
    }

    /**
     * What the month will have judged by its end if the rest of it is as busy as its counted part; the actual count once
     * it is over. Null in the first day counted: a night alone would forecast too little.
     */
    private static @Nullable BigDecimal judgedByMonthEnd(YearMonth month, long judged, @Nullable Instant since, Instant now) {
        if (ended(month, now)) {
            return BigDecimal.valueOf(judged);
        }
        var from = since == null ? startOf(month) : since;
        var counted = Duration.between(from, now);
        if (counted.compareTo(FORECAST_AFTER) < 0) {
            return null;
        }
        var whole = Duration.between(from, startOf(month.plusMonths(1)));
        return BigDecimal.valueOf(judged)
            .multiply(BigDecimal.valueOf(whole.toSeconds()))
            .divide(BigDecimal.valueOf(counted.toSeconds()), MathContext.DECIMAL64);
    }

    private record Budget(@Nullable Long allowed, @Nullable Double used) {

        static Budget of(@Nullable BigDecimal judgedByMonthEnd, BigDecimal target, long spent) {
            if (judgedByMonthEnd == null || judgedByMonthEnd.signum() == 0) {
                return new Budget(judgedByMonthEnd == null ? null : 0L, null);
            }
            var allowed = judgedByMonthEnd.multiply(BigDecimal.ONE.subtract(target));
            return new Budget(
                allowed.setScale(0, RoundingMode.DOWN).longValueExact(),
                BigDecimal.valueOf(spent).divide(allowed, MathContext.DECIMAL64).doubleValue());
        }
    }

    private static @Nullable Double share(long good, long judged) {
        return judged == 0 ? null : BigDecimal.valueOf(good).divide(BigDecimal.valueOf(judged), MathContext.DECIMAL64).doubleValue();
    }

    private static @Nullable Instant laterThanStart(YearMonth month, @Nullable Instant since) {
        return since != null && since.isAfter(startOf(month)) ? since : null;
    }

    private Slo slo(YearMonth month, AvailabilityRepository.Counts counts, List<AvailabilityRepository.DayCounts> days, Instant now) {
        var judged = counts.requestsJudged();
        var failed = counts.requestsFailed();
        var budget = Budget.of(judgedByMonthEnd(month, judged, counts.requestsSince(), now), props.sloTarget(), failed);
        return new Slo(
            props.sloTarget(),
            month.toString(),
            ended(month, now),
            laterThanStart(month, counts.requestsSince()),
            judged,
            failed,
            budget.allowed(),
            share(judged - failed, judged),
            budget.used(),
            counts.requestsPlanned(),
            counts.requestsOutside(),
            counts.total() == 0 ? null : (double) counts.busy() / counts.total(),
            days.stream().filter(day -> day.requestsCounted() > 0).map(day -> new DayCount(day.day(), day.requestsFailed())).toList());
    }

    private Posting posting(YearMonth month, AvailabilityRepository.Counts counts, List<AvailabilityRepository.DayCounts> days, Instant now) {
        var counted = days.stream().filter(day -> day.postedJudged() + day.postedLeftOut() > 0).toList();
        var judged = counts.postedJudged();
        var byMonthEnd = judgedByMonthEnd(month, judged, counts.postingSince(), now);
        return new Posting(
            month.toString(),
            ended(month, now),
            laterThanStart(month, counts.postingSince()),
            judged,
            counts.postedPlanned(),
            counts.postedOutside(),
            List.of(
                target(postingProps.typical(), judged, counts.postedWithinTypical(), byMonthEnd,
                    counted.stream().map(day -> new DayCount(day.day(), day.postedJudged() - day.postedWithinTypical())).toList()),
                target(postingProps.tail(), judged, counts.postedWithinTail(), byMonthEnd,
                    counted.stream().map(day -> new DayCount(day.day(), day.postedJudged() - day.postedWithinTail())).toList())));
    }

    private static Posting.Target target(
        ControlProperties.Target target, long judged, long within, @Nullable BigDecimal judgedByMonthEnd, List<DayCount> days
    ) {
        var budget = Budget.of(judgedByMonthEnd, target.target(), judged - within);
        return new Posting.Target(
            target.threshold().toMillis(), target.target(), within, share(within, judged), budget.allowed(), budget.used(), days);
    }

    public int deleteOldMinutes(Instant now) {
        minutes.deleteStartsBefore(now.minus(props.minutesRetention()));
        return minutes.deleteMinutesBefore(now.minus(props.minutesRetention()));
    }
}
