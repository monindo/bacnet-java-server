package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import java.time.LocalDateTime;

/**
 * One transition, or one acknowledgement, of an event object: what its notification says, taken when it occurs.
 *
 * @param from       the state that the object left; {@code null} for an acknowledgement
 * @param to         the new state, or the acknowledged one
 * @param time       the local time of the transition (for an acknowledgement, of the acknowledged one), which the time window of a recipient is compared with
 * @param notifyType alarm or event, or ack-notification for an acknowledgement
 * @param values     the event values, or {@code null} when there are none
 */
record EventTransition(ObjectIdentifier object, EventState from, EventState to, LocalDateTime time, TimeStamp stamp,
                       long notificationClass, EventType eventType, NotifyType notifyType,
                       NotificationParameters values) {

    boolean acknowledgement() {
        return from == null;
    }
}
