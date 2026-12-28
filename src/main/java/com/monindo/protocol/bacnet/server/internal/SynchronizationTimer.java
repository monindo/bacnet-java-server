package com.monindo.protocol.bacnet.server.internal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * When the time master sends. An aligned time follows the clock of the device, so a clock that is set changes it. An
 * interval that is not aligned follows the monotonic clock: a clock that is set does not change it. Not thread-safe.
 */
final class SynchronizationTimer {

    private static final long MINUTES_PER_DAY = 1_440;
    private static final long NANOS_PER_MINUTE = Duration.ofMinutes(1).toNanos();
    /** Two days: a day whose time is skipped by a change of the zone still gives a result. */
    private static final long SEARCH = 2 * MINUTES_PER_DAY;

    private boolean started;
    private long interval;
    private boolean align;
    private long offset;
    /** The next aligned time, or {@code null}. */
    private Instant next;
    /** The clock of the device at the last call. */
    private Instant seen;
    /** The start of the running interval that is not aligned, on the monotonic clock. */
    private long since;

    /** Whether a round is due at {@code now}; each round is due once. The first call is the start. */
    boolean due(TimeMasterSettings.Values s, Instant now, ZoneId zone, long nanos) {
        boolean first = !started;
        boolean changed = first || s.interval() != interval || s.align() != align || s.offset() != offset;
        boolean back = seen != null && now.isBefore(seen);
        started = true;
        seen = now;
        interval = s.interval();
        align = s.align();
        offset = s.offset();
        if (interval == 0) {
            next = null;
            return false;
        }
        if (align && MINUTES_PER_DAY % interval == 0) {
            boolean due = !changed && !back && !now.isBefore(next);
            if (changed || back || due) {
                next = nextAligned(now, zone, interval, offset);
            }
            return due;
        }
        next = null;
        if (changed) {
            since = nanos;
            return first;
        }
        if ((nanos - since) / NANOS_PER_MINUTE < interval) {
            return false;
        }
        since += interval * NANOS_PER_MINUTE;
        if ((nanos - since) / NANOS_PER_MINUTE >= interval) {
            since = nanos; // the process stood still: one round, not one for each interval
        }
        return true;
    }

    /**
     * The first aligned minute after {@code now}. A time that the zone skips is reached when the local time jumps over it.
     *
     * @param interval minutes, a divisor of a day
     */
    static Instant nextAligned(Instant now, ZoneId zone, long interval, long offset) {
        long shift = offset % interval;
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        long before = localMinutes(minute, zone);
        for (int i = 1; i <= SEARCH; i++) {
            Instant candidate = minute.plus(i, ChronoUnit.MINUTES);
            long local = localMinutes(candidate, zone);
            boolean reached = local > before
                    ? Math.floorDiv(local - shift, interval) != Math.floorDiv(before - shift, interval)
                    : Math.floorMod(local - shift, interval) == 0;
            if (reached) {
                return candidate;
            }
            before = local;
        }
        throw new IllegalStateException("no aligned time in two days"); // not possible with a divisor of a day
    }

    /** The minutes of the local time since the start of a day: days have 1440 of them in this count. */
    private static long localMinutes(Instant t, ZoneId zone) {
        return Math.floorDiv(LocalDateTime.ofInstant(t, zone).toEpochSecond(ZoneOffset.UTC), 60L);
    }
}
