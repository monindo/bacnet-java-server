package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A device-management request received by a {@link BACnetServer} from the network: DeviceCommunicationControl or
 * ReinitializeDevice. Given to the {@link DeviceControlPolicy} before it is executed; a {@link Reinitialize} is also
 * given to the application's reinitialize handler once it was accepted. The request's password is never part of it.
 */
public sealed interface RemoteDeviceControl permits RemoteDeviceControl.CommunicationControl,
        RemoteDeviceControl.Reinitialize {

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
     * DeviceCommunicationControl.
     *
     * @param time     when the request was received
     * @param peer     the source address
     * @param state    the communication state requested
     * @param duration how long a disabled state lasts, or {@code null} for "until enabled again"; ignored for
     *                 {@link CommunicationState#ENABLED}
     * @param requester the IP endpoint that sent the request, for the address policies: a local
     *                  BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
     *                  any other peer
     */
    record CommunicationControl(Instant time, BACnetAddress peer, CommunicationState state,
                                Duration duration, InetSocketAddress requester) implements RemoteDeviceControl {
        /**
         * Checks the components.
         *
         * @throws NullPointerException if {@code time}, {@code peer} or {@code state} is {@code null}
         */
        public CommunicationControl {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(state, "state");
        }

        /**
         * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none
         * for
         * a routed peer.
         *
         * @param time     when the request was received
         * @param peer     the source address
         * @param state    the communication state requested
         * @param duration how long a disabled state lasts, or {@code null}
         */
        public CommunicationControl(Instant time, BACnetAddress peer, CommunicationState state, Duration duration) {
            this(time, peer, state, duration, peer.isRemote() ? null : peer.socketAddress());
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
         * How long a disabled state lasts, as an {@code Optional}.
         *
         * @return the duration, or empty for "until enabled again"
         */
        public Optional<Duration> optionalDuration() {
            return Optional.ofNullable(duration);
        }
    }

    /**
     * ReinitializeDevice.
     *
     * @param time  when the request was received
     * @param peer  the source address
     * @param state the reinitialized state requested
     * @param requester the IP endpoint that sent the request, for the address policies: a local
     *                  BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
     *                  any other peer
     */
    record Reinitialize(Instant time, BACnetAddress peer, ReinitializedState state,
                        InetSocketAddress requester) implements RemoteDeviceControl {
        /**
         * Checks the components.
         *
         * @throws NullPointerException if {@code time}, {@code peer} or {@code state} is {@code null}
         */
        public Reinitialize {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(state, "state");
        }

        /**
         * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none
         * for
         * a routed peer.
         *
         * @param time  when the request was received
         * @param peer  the source address
         * @param state the reinitialized state requested
         */
        public Reinitialize(Instant time, BACnetAddress peer, ReinitializedState state) {
            this(time, peer, state, peer.isRemote() ? null : peer.socketAddress());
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
