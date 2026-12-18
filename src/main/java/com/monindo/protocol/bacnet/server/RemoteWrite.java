package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyReference;

import java.net.InetSocketAddress;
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
 * @param requester the IP endpoint that sent the request, for the address policies: a local
 *                  BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
 *                  any other peer
 */
public record RemoteWrite(Instant time, BACnetAddress peer, ObjectIdentifier object, PropertyReference property,
                          BACnetValue value, Priority priority, InetSocketAddress requester) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if a component other than {@code priority} and {@code requester} is {@code null}
     */
    public RemoteWrite {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(property, "property");
        Objects.requireNonNull(value, "value");
    }

    /**
     * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none for
     * a routed peer.
     *
     * @param time     when the request was received
     * @param peer     the source address
     * @param object   the object written
     * @param property the property, with its array index if any
     * @param value    the value written
     * @param priority the priority of the request, or {@code null}
     */
    public RemoteWrite(Instant time, BACnetAddress peer, ObjectIdentifier object, PropertyReference property,
                       BACnetValue value, Priority priority) {
        this(time, peer, object, property, value, priority, peer.isRemote() ? null : peer.socketAddress());
    }

    /**
     * The IP endpoint that sent the request (see {@code requester}).
     *
     * @return the endpoint, or empty
     */
    public Optional<InetSocketAddress> optionalRequester() {
        return Optional.ofNullable(requester);
    }

    /**
     * The priority of the request, as an {@code Optional}.
     *
     * @return the priority, or empty if the request has none
     */
    public Optional<Priority> optionalPriority() {
        return Optional.ofNullable(priority);
    }
}
