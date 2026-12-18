package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyValue;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * An object-management request received by a {@link BACnetServer} from the network: CreateObject or DeleteObject.
 * Given to the {@link ObjectManagementPolicy} before it is executed, and to the object-management listener once it
 * was.
 */
public sealed interface RemoteObjectManagement permits RemoteObjectManagement.Create,
        RemoteObjectManagement.Delete {

    /**
     * When the request was received.
     *
     * @return the time
     */
    Instant time();

    /**
     * The source address of the request (not authenticated on BACnet/IP: it can be forged).
     *
     * @return the address
     */
    BACnetAddress peer();

    /**
     * The IP endpoint that sent the request, for the address policies: a local BACnet/IP peer, or the original
     * requester behind this device's gateway; {@code null} for any other peer.
     *
     * @return the endpoint, or {@code null}
     */
    InetSocketAddress requester();

    /**
     * The requester, when there is one.
     *
     * @return the endpoint, or empty
     */
    Optional<InetSocketAddress> optionalRequester();

    /**
     * CreateObject.
     *
     * @param time          when the request was received
     * @param peer          the source address
     * @param type          the type of the object to create
     * @param object        the identifier the request names, or {@code null} when it lets the server pick the
     *                      instance; in what the listener receives, always the object created
     * @param initialValues the initial values, in request order; a priority outside 1..16 is given as none (the
     *                      request is then refused by the object model)
     * @param requester     the IP endpoint that sent the request, for the address policies: a local
     *                      BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
     *                      any other peer
     */
    record Create(Instant time, BACnetAddress peer, ObjectType type, ObjectIdentifier object,
                  List<PropertyValue> initialValues, InetSocketAddress requester) implements RemoteObjectManagement {

        /**
         * Checks the components, and copies the initial values.
         *
         * @throws NullPointerException     if {@code time}, {@code peer}, {@code type} or {@code initialValues} is
         *                                  {@code null}
         * @throws IllegalArgumentException if {@code object} is not of the type {@code type}
         */
        public Create {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(type, "type");
            if (object != null && !object.type().equals(type)) {
                throw new IllegalArgumentException("object identifier of another type");
            }
            initialValues = List.copyOf(initialValues);
        }

        /**
         * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none
         * for
         * a routed peer.
         *
         * @param time          when the request was received
         * @param peer          the source address
         * @param type          the object type
         * @param object        the identifier requested, or {@code null} if the server chooses it
         * @param initialValues the initial values
         */
        public Create(Instant time, BACnetAddress peer, ObjectType type, ObjectIdentifier object,
                      List<PropertyValue> initialValues) {
            this(time, peer, type, object, initialValues, peer.isRemote() ? null : peer.socketAddress());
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
         * The identifier requested, as an {@code Optional}.
         *
         * @return the identifier, or empty if the server chooses it
         */
        public Optional<ObjectIdentifier> optionalObject() {
            return Optional.ofNullable(object);
        }
    }

    /**
     * DeleteObject.
     *
     * @param time   when the request was received
     * @param peer   the source address
     * @param object the object to delete
     * @param requester the IP endpoint that sent the request, for the address policies: a local
     *                  BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
     *                  any other peer
     */
    record Delete(Instant time, BACnetAddress peer, ObjectIdentifier object,
                  InetSocketAddress requester) implements RemoteObjectManagement {

        /**
         * Checks the components.
         *
         * @throws NullPointerException if {@code time}, {@code peer} or {@code object} is {@code null}
         */
        public Delete {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(object, "object");
        }

        /**
         * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none
         * for
         * a routed peer.
         *
         * @param time   when the request was received
         * @param peer   the source address
         * @param object the object to delete
         */
        public Delete(Instant time, BACnetAddress peer, ObjectIdentifier object) {
            this(time, peer, object, peer.isRemote() ? null : peer.socketAddress());
        }

        /**
         * The IP endpoint that sent the request (see {@code requester}).
         *
         * @return the endpoint, or empty
         */
        public Optional<InetSocketAddress> optionalRequester() {
            return Optional.ofNullable(requester);
        }
    }
}
