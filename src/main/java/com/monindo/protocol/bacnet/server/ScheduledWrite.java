package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A write that a {@linkplain LocalObject#schedule Schedule object} of the server made to one of its members, or could
 * not make. {@link BACnetServer.Builder#scheduledWriteListener} receives it. Immutable.
 *
 * @param time     when the server made the write
 * @param schedule the Schedule object
 * @param target   the member: a property of an object of this server, or of another device when it names one
 * @param value    the value; {@link BACnetValue.Null} releases the priority of a commandable property
 * @param priority the Priority_For_Writing of the schedule
 * @param failure  why the member does not have the value, for a log or an operator; empty after a success
 */
public record ScheduledWrite(Instant time, ObjectIdentifier schedule, DeviceObjectPropertyReference target,
                             BACnetValue value, Priority priority, Optional<String> failure) {

    /**
     * Checks that no component is {@code null}.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public ScheduledWrite {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(schedule, "schedule");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(failure, "failure");
    }
}
