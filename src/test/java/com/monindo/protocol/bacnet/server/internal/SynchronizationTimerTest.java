package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.kb.Requirement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

/** When the time master sends: intervals, alignment, and a clock that jumps. */
class SynchronizationTimerTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final long MINUTE = 60_000_000_000L;
    private static final Instant T = local("2027-01-15T10:00:40");

    private final SynchronizationTimer timer = new SynchronizationTimer();

    private static Instant local(String text) {
        return LocalDateTime.parse(text).atZone(PARIS).toInstant();
    }

    private static TimeMasterSettings.Values settings(long interval, boolean align, long offset) {
        return new TimeMasterSettings.Values(List.of(), List.of(), interval, align, offset);
    }

    private boolean due(TimeMasterSettings.Values s, Instant now, long nanos) {
        return timer.due(s, now, PARIS, nanos);
    }

    private static Instant next(String now, long interval, long offset) {
        return SynchronizationTimer.nextAligned(local(now), PARIS, interval, offset);
    }

    @Test
    @Requirement("REQ-TS-003")
    void alignedTimesAreAtTheOffsetAfterTheHourOrTheDay() {
        assertThat(next("2027-01-15T10:00:40", 1, 0)).isEqualTo(local("2027-01-15T10:01:00"));
        assertThat(next("2027-01-15T10:59:45", 60, 1)).isEqualTo(local("2027-01-15T11:01:00"));
        assertThat(next("2027-01-15T10:00:00", 60, 0)).as("after now").isEqualTo(local("2027-01-15T11:00:00"));
        assertThat(next("2027-01-15T10:16:00", 15, 5)).isEqualTo(local("2027-01-15T10:20:00"));
        assertThat(next("2027-01-15T10:16:00", 15, 65)).as("the offset modulo the interval")
                .isEqualTo(local("2027-01-15T10:20:00"));
        assertThat(next("2027-01-15T10:00:00", 1_440, 0)).as("local midnight").isEqualTo(local("2027-01-16T00:00:00"));
        assertThat(next("2027-01-15T10:00:00", 1_440, 150)).isEqualTo(local("2027-01-16T02:30:00"));
        assertThat(next("2027-01-15T05:00:00", 360, 0)).isEqualTo(local("2027-01-15T06:00:00"));
    }

    @Test
    @Requirement("REQ-TS-003")
    void daylightSavingTimeSkipsNoAlignedTime() {
        assertThat(next("2027-03-28T01:00:00", 1_440, 150)).as("02:30 does not exist: at the change")
                .isEqualTo(Instant.parse("2027-03-28T01:00:00Z"));
        assertThat(SynchronizationTimer.nextAligned(Instant.parse("2027-10-31T00:30:00Z"), PARIS, 60, 0))
                .as("the second 02:00").isEqualTo(Instant.parse("2027-10-31T01:00:00Z"));
        assertThat(SynchronizationTimer.nextAligned(Instant.parse("2011-12-30T09:00:00Z"), ZoneId.of("Pacific/Apia"), 1_440,
                0)).as("a zone that skips a day").isEqualTo(Instant.parse("2011-12-30T10:00:00Z"));
    }

    @Test
    @Requirement("REQ-TS-003")
    void anAlignedTimeIsDueOnceAndFollowsAClockThatJumps() {
        TimeMasterSettings.Values s = settings(1, true, 0);
        assertThat(due(s, T, 0)).as("nothing at the start").isFalse();
        assertThat(due(s, T.plusSeconds(19), 0)).isFalse();
        assertThat(due(s, T.plusSeconds(20), 0)).isTrue();
        assertThat(due(s, T.plusSeconds(21), 0)).isFalse();
        assertThat(due(s, T.plusSeconds(3_600), 0)).as("a jump forward: one round").isTrue();
        assertThat(due(s, T.plusSeconds(3_601), 0)).isFalse();
        assertThat(due(s, T, 0)).as("a jump back").isFalse();
        assertThat(due(s, T.plusSeconds(20), 0)).as("the next minute of the new time").isTrue();
    }

    @Test
    @Requirement("REQ-TS-003")
    void anIntervalThatIsNotAlignedStartsAtOnceAndIgnoresTheClock() {
        TimeMasterSettings.Values s = settings(2, false, 0);
        assertThat(due(s, T, 5)).isTrue();
        assertThat(due(s, T.plusSeconds(86_400), 5 + 2 * MINUTE - 1)).isFalse();
        assertThat(due(s, T, 5 + 2 * MINUTE)).isTrue();
        assertThat(due(s, T, 5 + 3 * MINUTE)).isFalse();
        assertThat(due(s, T, 5 + 4 * MINUTE + 9)).isTrue();
        assertThat(due(s, T, 5 + 6 * MINUTE)).as("no drift").isTrue();
        assertThat(due(s, T, 5 + 100 * MINUTE)).as("the process stood still").isTrue();
        assertThat(due(s, T, 6 + 100 * MINUTE)).isFalse();
        assertThat(due(s, T, 5 + 102 * MINUTE)).isTrue();
    }

    @Test
    @Requirement("REQ-TS-003")
    void aChangeStartsANewIntervalAndZeroStops() {
        assertThat(due(settings(0, false, 0), T, 0)).isFalse();
        assertThat(due(settings(5, false, 0), T, 0)).as("not at a change").isFalse();
        assertThat(due(settings(5, false, 0), T, 4 * MINUTE)).isFalse();
        assertThat(due(settings(6, false, 0), T, 5 * MINUTE)).isFalse();
        assertThat(due(settings(6, false, 0), T, 11 * MINUTE)).isTrue();
        assertThat(due(settings(7, true, 0), T, 12 * MINUTE)).as("7 does not divide a day: not aligned").isFalse();
        assertThat(due(settings(7, true, 0), T.plusSeconds(3_600), 18 * MINUTE)).isFalse();
        assertThat(due(settings(7, true, 0), T, 19 * MINUTE)).isTrue();
        assertThat(due(settings(0, true, 0), T, 40 * MINUTE)).isFalse();
        assertThat(due(settings(0xFFFF_FFFFL, false, 0), T, 40 * MINUTE)).isFalse();
        assertThat(due(settings(0xFFFF_FFFFL, false, 0), T, Long.MAX_VALUE)).isFalse();
    }
}
