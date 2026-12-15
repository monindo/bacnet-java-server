package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.TimeStamp;
import java.time.Instant;
import java.util.Objects;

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
 */
public record RemoteAlarmAcknowledgement(Instant time, BACnetAddress peer, long processId, ObjectIdentifier object,
                                         EventState stateAcknowledged, TimeStamp eventTimeStamp,
                                         BACnetValue.CharacterString source, TimeStamp timeOfAcknowledgment) {

    public RemoteAlarmAcknowledgement {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(stateAcknowledged, "stateAcknowledged");
        Objects.requireNonNull(eventTimeStamp, "eventTimeStamp");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(timeOfAcknowledgment, "timeOfAcknowledgment");
    }
}
