package com.monindo.protocol.bacnet.server.internal;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** A clock that stands still until a test moves it. */
final class TestClock extends Clock {

    private final ZoneId zone;
    private volatile Instant instant;

    TestClock(String zone, LocalDateTime local) {
        this.zone = ZoneId.of(zone);
        set(local);
    }

    void set(LocalDateTime local) {
        instant = local.atZone(zone).toInstant();
    }

    void set(Instant now) {
        instant = now;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId other) {
        return Clock.fixed(instant, other);
    }

    @Override
    public Instant instant() {
        return instant;
    }
}
