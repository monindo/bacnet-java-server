package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.TimeStamp;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * An AcknowledgeAlarm received by a {@link BACnetServer} from the network: given to the
 * {@link AlarmAcknowledgementPolicy} before it is applied, and to the alarm-acknowledgement listener once it was.
 *
 * @param time                 when the request was received
 * @param peer                 the source address of the request (not authenticated on BACnet/IP: it can be forged)
 * @param processId            the acknowledging process identifier
 * @param object               the event-initiating object
 * @param stateAcknowledged    the event state acknowledged
 * @param eventTimeStamp       the time stamp of the transition acknowledged
 * @param source               the acknowledgment source, as the peer sent it (not checked, not trusted)
 * @param timeOfAcknowledgment the time of acknowledgment the peer gave
 * @param requester            the IP endpoint that sent the request, for the address policies: a local
 *                             BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
 *                             any other peer
 */
public record RemoteAlarmAcknowledgement(Instant time, BACnetAddress peer, long processId, ObjectIdentifier object,
                                         EventState stateAcknowledged, TimeStamp eventTimeStamp,
                                         BACnetValue.CharacterString source, TimeStamp timeOfAcknowledgment,
                                         InetSocketAddress requester) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if a component other than {@code requester} is {@code null}
     */
    public RemoteAlarmAcknowledgement {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(stateAcknowledged, "stateAcknowledged");
        Objects.requireNonNull(eventTimeStamp, "eventTimeStamp");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(timeOfAcknowledgment, "timeOfAcknowledgment");
    }

    /**
     * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none for
     * a routed peer.
     *
     * @param time                 when the request was received
     * @param peer                 the source address
     * @param processId            the acknowledging process identifier
     * @param object               the object whose event is acknowledged
     * @param stateAcknowledged    the event state acknowledged
     * @param eventTimeStamp       the time stamp of the transition acknowledged
     * @param source               who acknowledges
     * @param timeOfAcknowledgment when the acknowledgement occurred
     */
    public RemoteAlarmAcknowledgement(Instant time, BACnetAddress peer, long processId, ObjectIdentifier object,
                                      EventState stateAcknowledged, TimeStamp eventTimeStamp,
                                      BACnetValue.CharacterString source, TimeStamp timeOfAcknowledgment) {
        this(time, peer, processId, object, stateAcknowledged, eventTimeStamp, source, timeOfAcknowledgment,
                peer.isRemote() ? null : peer.socketAddress());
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
