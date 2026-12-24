package com.jobscheduler.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jobscheduler.controlplane.error.InvalidRequestException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ScheduleTriggerTest {

    private static final Instant NOW = Instant.parse("2026-12-23T16:00:00Z");

    @ParameterizedTest
    @CsvSource({
        "0 0 2 * * *,        UTC,              2026-12-24T02:00:00Z",
        "0 0 2 * * *,        Asia/Kolkata,     2026-12-23T20:30:00Z",
        "0 0 2 * * *,        America/New_York, 2026-12-24T07:00:00Z",
        "0 */15 * * * *,     UTC,              2026-12-23T16:15:00Z",
        "0 0 9 * * MON-FRI,  UTC,              2026-12-24T09:00:00Z",
        "0 0 9 * * SAT,      UTC,              2026-12-26T09:00:00Z",
        "0 0 0 L * *,        UTC,              2026-12-31T00:00:00Z",
        "0 0 0 29 2 *,       UTC,              2028-02-29T00:00:00Z",
        "@daily,             UTC,              2026-12-24T00:00:00Z",
    })
    void cronIsEvaluatedInItsTimeZone(String cron, String timezone, Instant expected) {
        assertThat(cron(cron, timezone).first(NOW)).isEqualTo(expected);
    }

    @Test
    void cronKeepsItsLocalTimeAcrossDaylightSavingChanges() {
        ScheduleTrigger trigger = cron("0 0 9 * * *", "America/New_York");

        assertThat(trigger.preview(Instant.parse("2027-03-13T00:00:00Z"), 3)).containsExactly(
                Instant.parse("2027-03-13T14:00:00Z"),
                Instant.parse("2027-03-14T13:00:00Z"),
                Instant.parse("2027-03-15T13:00:00Z"));
    }

    @Test
    void cronInsideTheSkippedHourDoesNotFireThatDay() {
        // 02:30 does not exist on 14 March 2027 in New York.
        assertThat(cron("0 30 2 * * *", "America/New_York").preview(Instant.parse("2027-03-13T12:00:00Z"), 2))
                .containsExactly(Instant.parse("2027-03-15T06:30:00Z"), Instant.parse("2027-03-16T06:30:00Z"));
    }

    @Test
    void cronInsideTheRepeatedHourFiresTwiceThatDay() {
        // 01:30 happens twice on 7 November 2027 in New York.
        List<ZonedDay> days = cron("0 30 1 * * *", "America/New_York")
                .preview(Instant.parse("2027-11-06T00:00:00Z"), 4).stream().map(ZonedDay::of).toList();

        assertThat(days).extracting(ZonedDay::day).containsExactly(6, 7, 7, 8);
        assertThat(days).extracting(ZonedDay::time).containsOnly("01:30");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2027-03-14T00:00:00Z", "2027-11-07T00:00:00Z"})
    void hourlyCronFiresEveryHourAcrossDaylightSavingChanges(Instant start) {
        List<Instant> firings = cron("0 0 * * * *", "America/New_York").preview(start, 24);

        for (int i = 0; i < firings.size(); i++) {
            assertThat(firings.get(i)).isEqualTo(start.plusSeconds(3600L * (i + 1)));
        }
    }

    @Test
    void cronSkipsEverythingUpToNow() {
        Instant planned = Instant.parse("2026-12-20T02:00:00Z");

        assertThat(cron("0 0 2 * * *", "UTC").next(planned, NOW)).isEqualTo(Instant.parse("2026-12-24T02:00:00Z"));
    }

    @ParameterizedTest
    @CsvSource({
        "2026-12-23T16:00:00Z,   2026-12-23T16:01:00Z",
        "2026-12-23T15:59:59.5Z, 2026-12-23T16:00:59.5Z",
        "2026-12-23T15:59:00Z,   2026-12-23T16:01:00Z",
        "2026-12-23T15:58:59Z,   2026-12-23T16:00:59Z",
        "2026-12-20T00:00:30Z,   2026-12-23T16:00:30Z",
    })
    void intervalStaysOnItsOriginalTimes(Instant planned, Instant expected) {
        Instant next = new ScheduleTrigger(null, 60, "UTC").next(planned, NOW);

        assertThat(next).isEqualTo(expected).isAfter(NOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "nonsense", "0 0 2 * *", "0 0 2 * * * *", "0 60 * * * *", "0 0 25 * * *",
        "0 0 0 32 * *", "0 0 0 * 13 *", "0 0 0 * * NOPE", "-1 0 0 * * *", "0 */0 * * * *"})
    void rejectsInvalidCron(String cron) {
        assertRejected(cron, null, "UTC", "cron", "is not a valid six-field cron expression");
    }

    @Test
    void rejectsCronThatNeverFires() {
        assertRejected("0 0 0 31 2 *", null, "UTC", "cron", "never fires");
    }

    @ParameterizedTest
    @ValueSource(strings = {"* * * * * *", "*/9 * * * * *", "0,5 0 0 1 1 *", "5,58 * * * * *", "0,10,20,30,40,49 0 * * * *"})
    void rejectsCronThatFiresTooOften(String cron) {
        assertRejected(cron, null, "UTC", "cron", "must not fire more often than every 10 seconds");
    }

    @Test
    void acceptsTheShortestAllowedCron() {
        assertThat(cron("*/10 * * * * *", "UTC").first(NOW)).isEqualTo(NOW.plusSeconds(10));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Asia/Nowhere", "", "+05:30", "IST+1", "asia/kolkata"})
    void rejectsUnknownTimeZones(String timezone) {
        assertRejected("0 0 2 * * *", null, timezone, "timezone", "must be a time zone name such as Asia/Kolkata");
    }

    @Test
    void requiresExactlyOneTrigger() {
        assertRejected(null, null, "UTC", "cron", "either cron or intervalSeconds is required");
        assertRejected("0 0 2 * * *", 60, "UTC", "intervalSeconds", "must not be combined with cron");
    }

    private static ScheduleTrigger cron(String cron, String timezone) {
        return ScheduleTrigger.validated(cron, null, timezone, NOW);
    }

    private static void assertRejected(String cron, Integer interval, String timezone, String field, String message) {
        assertThatThrownBy(() -> ScheduleTrigger.validated(cron, interval, timezone, NOW))
                .isInstanceOf(InvalidRequestException.class)
                .extracting("problems").asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .singleElement().hasToString("FieldProblem[field=" + field + ", message=" + message + "]");
    }

    private record ZonedDay(int day, String time) {

        static ZonedDay of(Instant instant) {
            var local = instant.atZone(ZoneId.of("America/New_York"));
            return new ZonedDay(local.getDayOfMonth(), local.toLocalTime().toString());
        }
    }
}
