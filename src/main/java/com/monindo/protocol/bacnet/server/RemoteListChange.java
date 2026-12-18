package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import java.time.Instant;
import java.util.Objects;

/**
 * An AddListElement or RemoveListElement request, given to the {@link ListElementPolicy} before it is executed.
 *
 * @param time     when the request was received
 * @param peer     source address (not authenticated on BACnet/IP: it can be forged)
 * @param object   the object changed
 * @param property the list property
 * @param elements the elements to add or to remove
 * @param removal  {@code true} for RemoveListElement
 */
public record RemoteListChange(Instant time, BACnetAddress peer, ObjectIdentifier object, PropertyReference property,
                               BACnetValue elements, boolean removal) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public RemoteListChange {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(property, "property");
        Objects.requireNonNull(elements, "elements");
    }
}
