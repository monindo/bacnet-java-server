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
import java.time.Instant;
import java.util.function.Consumer;

/**
 * GetEventInformation, the alarm and enrollment summaries and AcknowledgeAlarm (request workers).
 */
final class AlarmEventHandler extends ServiceHandler {

    AlarmEventHandler(ServerContext context) {
        super(context);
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
