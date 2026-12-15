package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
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

    /** When the request was received. */
    Instant time();

    /** The source address of the request (not authenticated on BACnet/IP: it can be forged). */
    BACnetAddress peer();

    /**
     * DeviceCommunicationControl.
     *
     * @param time     when the request was received
     * @param peer     the source address
     * @param state    the communication state requested
     * @param duration how long a disabled state lasts, or {@code null} for "until enabled again"; ignored for
     *                 {@link CommunicationState#ENABLED}
     */
    record CommunicationControl(Instant time, BACnetAddress peer, CommunicationState state,
                                Duration duration) implements RemoteDeviceControl {
        public CommunicationControl {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(state, "state");
        }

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
     */
    record Reinitialize(Instant time, BACnetAddress peer, ReinitializedState state) implements RemoteDeviceControl {
        public Reinitialize {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(state, "state");
        }
    }
}
