package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy;
import com.monindo.protocol.bacnet.apdu.AlarmEventCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.EnrollmentFilter;
import com.monindo.protocol.bacnet.EventInformation;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.server.RemoteAlarmAcknowledgement;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.AbortReason;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.node.internal.Reach;
import com.monindo.protocol.bacnet.support.RateLimiter;
import java.time.Instant;
import java.util.function.Consumer;

/**
 * GetEventInformation, the alarm and enrollment summaries and AcknowledgeAlarm (request workers), and the event
 * notifications of other devices.
 */
final class AlarmEventHandler extends ServiceHandler {

    private final EventDistributor notifications;
    /** The number of the virtual network that the node of the server routes to, or 0. */
    private final int virtualNetwork;
    private final RateLimiter unconfirmed;

    AlarmEventHandler(ServerContext context, EventDistributor notifications, int virtualNetwork) {
        super(context);
        this.notifications = notifications;
        this.virtualNetwork = virtualNetwork;
        this.unconfirmed = new RateLimiter(limits.maxRequestsPerSecond());
    }

    /** GetEventInformation. */
    Answer eventInformation(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        ObjectIdentifier last = AlarmEventCodec.decodeGetEventInformation(c.parameters(), decodeLimits);
        EventInformation info = EventAndLogAnswers.eventInformation(database.events().eventObjects(), last,
                answerBudget(c));
        return new Answer(null, AlarmEventCodec.encodeGetEventInformationAck(info, capacity), null);
    }

    /** GetAlarmSummary. */
    Answer alarmSummary(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        AlarmEventCodec.decodeGetAlarmSummary(c.parameters(), decodeLimits);
        return new Answer(null, AlarmEventCodec.encodeGetAlarmSummaryAck(
                EventAndLogAnswers.alarmSummary(database.events().eventObjects()), capacity), null);
    }

    /** GetEnrollmentSummary. */
    Answer enrollmentSummary(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        EnrollmentFilter filter = AlarmEventCodec.decodeGetEnrollmentSummary(c.parameters(), decodeLimits);
        return new Answer(null, AlarmEventCodec.encodeGetEnrollmentSummaryAck(
                EventAndLogAnswers.enrollmentSummary(database.events().eventObjects(), filter), capacity), null);
    }

    /** ConfirmedEventNotification: for the Event Log and the Notification Forwarder objects. */
    Answer eventNotification(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (!database.events().takesRemote()) {
            diagnostics.emit(Kind.REQUEST_REJECTED, source, "confirmed service "
                    + ServiceChoice.confirmedName(c.serviceChoice()));
            return Answer.of(new Apdu.Reject(c.invokeId(), (int) RejectReason.UNRECOGNIZED_SERVICE.value()));
        }
        EventMessage message = EventMessage.received(c.parameters(), decodeLimits);
        if (!message.fits()) {
            tooLong(source, message);
            return Answer.of(new Apdu.Abort(true, c.invokeId(), (int) AbortReason.OUT_OF_RESOURCES.value()));
        }
        notifications.received(message, reception(source, Reach.UNICAST));
        return Answer.of(new Apdu.SimpleAck(c.invokeId(), c.serviceChoice()));
    }

    /** UnconfirmedEventNotification, on the receive thread: at a bounded rate. */
    void onEventNotification(BACnetAddress source, byte[] parameters, Reach reach) throws DecodeException {
        if (!database.events().takesRemote()) {
            return;
        }
        if (!unconfirmed.tryAcquire()) {
            stats.datagramsDropped.increment();
            diagnostics.emit(Kind.RATE_LIMITED, source, "event notification rate limit");
            return;
        }
        EventMessage message = EventMessage.received(parameters, decodeLimits);
        if (message.fits()) {
            notifications.received(message, reception(source, reach));
        } else {
            tooLong(source, message);
        }
    }

    private void tooLong(BACnetAddress source, EventMessage message) {
        diagnostics.emit(Kind.NOTIFICATION_UNDELIVERED, source, "event of " + message.eventObject() + " in "
                + message.initiatingDevice() + " not logged or forwarded: longer than one APDU");
    }

    private Reception reception(BACnetAddress source, Reach reach) {
        return new Reception(reach, source.isRemote() && source.network() == virtualNetwork ? virtualNetwork : 0);
    }

    /** AcknowledgeAlarm. */
    Answer acknowledge(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int invokeId = c.invokeId();
        return acknowledgeAlarm(source, invokeId,
                AlarmEventCodec.decodeAcknowledgeAlarm(c.parameters(), decodeLimits));
    }

    /** AcknowledgeAlarm: the policy, then the object's event state and time stamps. */
    private Answer acknowledgeAlarm(BACnetAddress source, int invokeId, AlarmEventCodec.AcknowledgeAlarmRequest req) {
        int service = ServiceChoice.ACKNOWLEDGE_ALARM;
        RemoteAlarmAcknowledgement request = new RemoteAlarmAcknowledgement(Instant.now(), source, req.processId(),
                req.object(), req.stateAcknowledged(), req.timeStamp(), req.source(), req.timeOfAcknowledgment(),
                requester(source));
        String what = "acknowledge-alarm " + req.object() + " state " + req.stateAcknowledged().value();
        AlarmAcknowledgementPolicy policy = config.access().alarmAcknowledgementPolicy();
        String refused = refusal(policy::permits, request, "alarm-acknowledgement policy",
                policy == AlarmAcknowledgementPolicy.denyAll(), source, request.requester() != null);
        if (refused != null) {
            stats.alarmAcknowledgementsDenied.increment();
            diagnostics.emit(Kind.ALARM_ACK_DENIED, source, what + ": " + refused);
            return error(invokeId, service, SERVICE_REQUEST_DENIED);
        }
        boolean acknowledged;
        try {
            acknowledged = database.events().acknowledge(req.object(), req.stateAcknowledged(), req.timeStamp());
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
        if (acknowledged) {
            stats.alarmAcknowledgementsAccepted.increment();
            diagnostics.emit(Kind.ALARM_ACK_ACCEPTED, source, what);
            Consumer<RemoteAlarmAcknowledgement> listener = config.access().alarmAcknowledgementListener();
            if (listener != null) {
                callback(() -> listener.accept(request));
            }
        }
        return Answer.of(new Apdu.SimpleAck(invokeId, service));
    }
}
