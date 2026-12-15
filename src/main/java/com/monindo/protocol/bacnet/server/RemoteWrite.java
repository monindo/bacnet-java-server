package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyReference;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One write received by a {@link BACnetServer} from the network (WriteProperty, or one element of a
 * WritePropertyMultiple): given to the {@link WritePolicy} before it is executed, and to the write listener after it
 * was committed.
 *
 * @param time     when the request was received
 * @param peer     the source address of the request (not authenticated on BACnet/IP: it can be forged)
 * @param object   the object written
 * @param property the property, with its array index if any
 * @param value    the value written ({@link BACnetValue.Null} relinquishes a command)
 * @param priority the priority carried by the request, or {@code null} when absent
 */
public record RemoteWrite(Instant time, BACnetAddress peer, ObjectIdentifier object, PropertyReference property,
                          BACnetValue value, Priority priority) {

    public RemoteWrite {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(property, "property");
        Objects.requireNonNull(value, "value");
    }

    public Optional<Priority> optionalPriority() {
        return Optional.ofNullable(priority);
    }
}
