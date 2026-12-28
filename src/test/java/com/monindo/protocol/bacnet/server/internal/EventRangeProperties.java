package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.EventState;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.FloatRange;
import net.jqwik.api.constraints.IntRange;

/** The range comparison for any limits, deadband and value. */
class EventRangeProperties {

    private static final EventState[] STATES = {EventState.NORMAL, EventState.HIGH_LIMIT, EventState.LOW_LIMIT};

    @Property
    void theStateFollowsTheLimits(@ForAll @FloatRange(min = -1000, max = 1000) float value,
                                  @ForAll @FloatRange(min = -500, max = 0) float low,
                                  @ForAll @FloatRange(min = 0, max = 500) float high,
                                  @ForAll @FloatRange(min = 0, max = 100) float deadband,
                                  @ForAll @IntRange(min = 0, max = 2) int from) {
        EventState current = STATES[from];
        EventState next = EventAlgorithms.range(current, value, high, high - deadband, low, low + deadband);
        if (value > high) {
            assertThat(next).isEqualTo(EventState.HIGH_LIMIT);
        } else if (value < low) {
            assertThat(next).isEqualTo(EventState.LOW_LIMIT);
        } else {
            boolean held = current.equals(EventState.HIGH_LIMIT) && value >= high - deadband
                    || current.equals(EventState.LOW_LIMIT) && value <= low + deadband;
            assertThat(next).isEqualTo(held ? current : EventState.NORMAL);
        }
        assertThat(EventAlgorithms.range(next, value, high, high - deadband, low, low + deadband))
                .as("the same value changes nothing more").isEqualTo(next);
    }
}
