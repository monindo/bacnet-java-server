package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import java.time.Instant;
import java.util.Objects;

/**
 * A TimeSynchronization or UTCTimeSynchronization received by a {@link BACnetServer}, handed to the application's
 * time-synchronisation listener. The server never answers it and never sets any clock: what to do
 * with the time is the application's decision. The source is not authenticated; any host on the network can send
 * one.
 *
 * @param received when it was received
 * @param peer     its source address
 * @param date     the date sent (fields may be unspecified)
 * @param time     the time of day sent (fields may be unspecified)
 * @param utc      {@code true} for UTCTimeSynchronization, {@code false} for TimeSynchronization (local time)
 */
public record TimeSynchronization(Instant received, BACnetAddress peer, BACnetValue.Date date, BACnetValue.Time time,
                                  boolean utc) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public TimeSynchronization {
        Objects.requireNonNull(received, "received");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(date, "date");
        Objects.requireNonNull(time, "time");
    }
}
