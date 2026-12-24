package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.AlarmEventCodec;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.AlarmSummary;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EnrollmentFilter;
import com.monindo.protocol.bacnet.EnrollmentSummary;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.EventInformation;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventSummary;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Hex;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteAlarmAcknowledgement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Event reporting driven by the application: GetEventInformation, GetAlarmSummary, GetEnrollmentSummary and
 * AcknowledgeAlarm against the library's server (REQ-AE-001, REQ-AE-002, SEC-SRV-010).
 */
@Timeout(30)
class ServerEventTest {

    static final ObjectIdentifier AV20 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 20);
    static final ObjectIdentifier BI20 = ObjectIdentifier.of(ObjectType.BINARY_INPUT, 20);
    private static final Instant T1 = Instant.parse("2026-12-05T08:30:00Z");

    private static void alarmed(BACnetServer s) {
        s.addObject(LocalObject.analogValue(20, "Supply temperature")
                .eventReporting(LocalObject.EventReporting.alarm(5, EventType.OUT_OF_RANGE, 100)).build());
        s.addObject(LocalObject.binaryInput(20, "Door")
                .eventReporting(new LocalObject.EventReporting(7, NotifyType.EVENT, EventType.CHANGE_OF_STATE,
                        EventTransitions.ALL, EventTransitions.NONE, 10, 20, 30)).build());
    }

    private static LoopbackPair start(Consumer<BACnetServer.Builder> custom) throws Exception {
        return LoopbackPair.start(custom, ServerEventTest::alarmed);
    }

    private static TimeStamp stamp(Instant t) {
        return ServerValues.stamp(LocalDateTime.ofInstant(t, ZoneId.systemDefault()));
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, o, PropertyReference.of(id)));
    }

    @Test
    @Requirement({"REQ-AE-001", "REQ-AE-002", "REQ-AE-006", "REQ-OBJ-EVT"})
    void eventStateIsReportedByTheSummaries() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            assertThat(await(p.client.getEventInformation(ServerLoopbackTest.DEVICE)))
                    .isEqualTo(new EventInformation(List.of(), false));
            assertThat(await(p.client.getAlarmSummary(ServerLoopbackTest.DEVICE))).isEmpty();
            assertThat(read(p, AV20, PropertyIdentifier.EVENT_STATE)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, AV20, PropertyIdentifier.NOTIFICATION_CLASS)).isEqualTo(new BACnetValue.Unsigned(5));
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(true, true, true));
            assertThat(read(p, AV20, PropertyIdentifier.EVENT_ENABLE))
                    .isEqualTo(new BACnetValue.BitString(true, true, true));
            assertThat(read(p, AV20, PropertyIdentifier.NOTIFY_TYPE)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, AV20, PropertyIdentifier.EVENT_DETECTION_ENABLE)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(((BACnetValue.ValueList) read(p, AV20, PropertyIdentifier.EVENT_TIME_STAMPS)).values())
                    .hasSize(3);

            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            p.server.setEventState(BI20, EventState.OFFNORMAL, T1.plusSeconds(5));
            assertThat(read(p, AV20, PropertyIdentifier.STATUS_FLAGS))
                    .isEqualTo(new BACnetValue.BitString(true, false, false, false));
            assertThat(read(p, AV20, PropertyIdentifier.EVENT_STATE))
                    .isEqualTo(new BACnetValue.Enumerated(EventState.HIGH_LIMIT.value()));
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(false, true, true));

            EventInformation info = await(p.client.getEventInformation(ServerLoopbackTest.DEVICE));
            assertThat(info.moreEvents()).isFalse();
            assertThat(info.summaries()).extracting(EventSummary::object).containsExactly(AV20, BI20);
            EventSummary av = info.summaries().getFirst();
            assertThat(av.eventState()).isEqualTo(EventState.HIGH_LIMIT);
            assertThat(av.acknowledgedTransitions()).isEqualTo(new EventTransitions(false, true, true));
            assertThat(av.eventTimeStamps().getFirst()).isEqualTo(stamp(T1));
            assertThat(av.eventTimeStamps().get(1)).isEqualTo(ServerValues.UNSPECIFIED_STAMP);
            assertThat(av.notifyType()).isEqualTo(NotifyType.ALARM);
            assertThat(av.eventPriorities()).containsExactly(100L, 100L, 100L);
            // No acknowledgement needed for the door: its transition is acknowledged already.
            assertThat(info.summaries().get(1).acknowledgedTransitions()).isEqualTo(EventTransitions.ALL);
            // After the last received: the rest only.
            assertThat(await(p.client.getEventInformation(ServerLoopbackTest.DEVICE, AV20)).summaries())
                    .extracting(EventSummary::object).containsExactly(BI20);

            // The door reports events, not alarms.
            assertThat(await(p.client.getAlarmSummary(ServerLoopbackTest.DEVICE))).containsExactly(
                    new AlarmSummary(AV20, EventState.HIGH_LIMIT, new EventTransitions(false, true, true)));

            // Back to normal with the door: no unacked transition, so it leaves the event information.
            p.server.setEventState(BI20, EventState.NORMAL, T1.plusSeconds(9));
            assertThat(await(p.client.getEventInformation(ServerLoopbackTest.DEVICE)).summaries())
                    .extracting(EventSummary::object).containsExactly(AV20);
            p.server.setEventState(AV20, EventState.FAULT, T1.plusSeconds(10));
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(false, false, true));

            assertThatThrownBy(() -> p.server.setEventState(ServerLoopbackTest.AI1, EventState.FAULT, T1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.setEventState(AV20, EventState.FAULT,
                    Instant.parse("1800-01-01T00:00:00Z"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> LocalObject.file(9, "f").eventReporting(
                    LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 1)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @Requirement("REQ-AE-003")
    void enrollmentSummaryFilters() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            assertThat(enrollments(p, EnrollmentFilter.all())).containsExactly(
                    new EnrollmentSummary(AV20, EventType.OUT_OF_RANGE, EventState.HIGH_LIMIT, 100, OptionalLong.of(5)),
                    new EnrollmentSummary(BI20, EventType.CHANGE_OF_STATE, EventState.NORMAL, 30,
                            OptionalLong.of(7)));
            EnrollmentFilter all = EnrollmentFilter.all();
            assertThat(objects(p, all.withAcknowledgment(EnrollmentFilter.Acknowledgment.ACKED)))
                    .containsExactly(BI20);
            assertThat(objects(p, all.withAcknowledgment(EnrollmentFilter.Acknowledgment.NOT_ACKED)))
                    .containsExactly(AV20);
            assertThat(objects(p, all.withEventState(EnrollmentFilter.EventStateFilter.ACTIVE)))
                    .containsExactly(AV20);
            assertThat(objects(p, all.withEventState(EnrollmentFilter.EventStateFilter.OFFNORMAL)))
                    .containsExactly(AV20);
            assertThat(objects(p, all.withEventState(EnrollmentFilter.EventStateFilter.NORMAL)))
                    .containsExactly(BI20);
            assertThat(objects(p, all.withEventState(EnrollmentFilter.EventStateFilter.FAULT))).isEmpty();
            assertThat(objects(p, all.withEventState(EnrollmentFilter.EventStateFilter.ALL))).hasSize(2);
            assertThat(objects(p, all.withEventType(EventType.CHANGE_OF_STATE))).containsExactly(BI20);
            assertThat(objects(p, all.withPriority(new EnrollmentFilter.PriorityRange(20, 40))))
                    .containsExactly(BI20);
            assertThat(objects(p, all.withPriority(new EnrollmentFilter.PriorityRange(100, 100))))
                    .containsExactly(AV20);
            assertThat(objects(p, all.withNotificationClass(5))).containsExactly(AV20);
            assertThat(objects(p, all.withNotificationClass(6))).isEmpty();
            // No recipient lists in this server: a recipient filter matches nothing.
            assertThat(objects(p, all.withRecipient(new EnrollmentFilter.RecipientProcess(
                    new EnrollmentFilter.Recipient.Device(ServerLoopbackTest.DEVICE_OID), 1)))).isEmpty();
        }
    }

    private static List<EnrollmentSummary> enrollments(LoopbackPair p, EnrollmentFilter f) throws Exception {
        return await(p.client.getEnrollmentSummary(ServerLoopbackTest.DEVICE, f));
    }

    private static List<ObjectIdentifier> objects(LoopbackPair p, EnrollmentFilter f) throws Exception {
        return enrollments(p, f).stream().map(EnrollmentSummary::object).toList();
    }

    @Test
    @Requirement("SEC-SRV-010")
    void acknowledgementsAreDeniedByDefault() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            BACnetError denied = new BACnetError(ErrorClass.SERVICES, ErrorCode.SERVICE_REQUEST_DENIED);
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.HIGH_LIMIT,
                    stamp(T1), "operator", stamp(T1.plusSeconds(60))))).isEqualTo(denied);
            // The policy runs before the model: an object without alarms gets the same refusal.
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, ServerLoopbackTest.AI1,
                    EventState.HIGH_LIMIT, stamp(T1), "operator", stamp(T1)))).isEqualTo(denied);
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(false, true, true));
            assertThat(p.server.statistics().alarmAcknowledgementsDenied()).isEqualTo(2);
            assertThat(p.server.statistics().alarmAcknowledgementsAccepted()).isZero();
            p.awaitEvent(DiagnosticEvent.Kind.ALARM_ACK_DENIED);
        }
    }

    @Test
    @Requirement("REQ-AE-012")
    void anObjectWithDetectionDisabledKeepsItsInitialValuesAndLeavesTheSummaries() throws Exception {
        try (LoopbackPair p = start(b -> b.writePolicy(WritePolicy.allowAll())
                .alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll()))) {
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            PropertyReference detection = PropertyReference.of(PropertyIdentifier.EVENT_DETECTION_ENABLE);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV20, detection, new BACnetValue.Bool(false)));

            assertInitialEventValues(p);
            // The application cannot put an event on an object that detects none.
            p.server.setEventState(AV20, EventState.FAULT, T1.plusSeconds(1));
            assertInitialEventValues(p);
            assertThat(await(p.client.getEventInformation(ServerLoopbackTest.DEVICE)).summaries()).isEmpty();
            assertThat(await(p.client.getAlarmSummary(ServerLoopbackTest.DEVICE))).isEmpty();
            assertThat(await(p.client.getEnrollmentSummary(ServerLoopbackTest.DEVICE, EnrollmentFilter.all())))
                    .extracting(EnrollmentSummary::object).containsExactly(BI20);
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.HIGH_LIMIT,
                    stamp(T1), "operator", stamp(T1.plusSeconds(2)))))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_TIMESTAMP));

            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV20, detection, new BACnetValue.Bool(true)));
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1.plusSeconds(3));
            assertThat(await(p.client.getEventInformation(ServerLoopbackTest.DEVICE)).summaries())
                    .extracting(EventSummary::object).containsExactly(AV20);
        }
    }

    private static void assertInitialEventValues(LoopbackPair p) throws Exception {
        assertThat(read(p, AV20, PropertyIdentifier.EVENT_STATE))
                .isEqualTo(new BACnetValue.Enumerated(EventState.NORMAL.value()));
        assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                .isEqualTo(new BACnetValue.BitString(true, true, true));
        assertThat(((BACnetValue.ValueList) read(p, AV20, PropertyIdentifier.EVENT_TIME_STAMPS)).values())
                .isEqualTo(((BACnetValue.ValueList) read(p, BI20, PropertyIdentifier.EVENT_TIME_STAMPS)).values());
    }

    @Test
    @Requirement("REQ-AE-016")
    void anOffnormalAcknowledgementMatchesAnyOffnormalState() throws Exception {
        try (LoopbackPair p = start(b -> b.alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll()))) {
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.OFFNORMAL, stamp(T1),
                    "operator", stamp(T1.plusSeconds(1))));
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(true, true, true));
        }
    }

    @Test
    @Requirement({"REQ-AE-001", "REQ-AE-004", "REQ-AE-005", "REQ-AE-006"})
    void permittedAcknowledgementsAreCheckedAgainstTheTransition() throws Exception {
        List<RemoteAlarmAcknowledgement> seen = new CopyOnWriteArrayList<>();
        try (LoopbackPair p = start(b -> b.alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll())
                .alarmAcknowledgementListener(seen::add))) {
            p.server.setEventState(AV20, EventState.HIGH_LIMIT, T1);
            TimeStamp now = stamp(T1.plusSeconds(60));
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.HIGH_LIMIT,
                    stamp(T1.plusSeconds(1)), "operator", now)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_TIMESTAMP));
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.LOW_LIMIT,
                    stamp(T1), "operator", now)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_EVENT_STATE));
            // A transition that never occurred has no time stamp to match.
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.FAULT,
                    ServerValues.UNSPECIFIED_STAMP, "operator", now)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.INVALID_TIMESTAMP));
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, ServerLoopbackTest.AI1,
                    EventState.HIGH_LIMIT, stamp(T1), "operator", now)))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.NO_ALARM_CONFIGURED));
            assertThat(errorOf(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1,
                    new ObjectIdentifier(ObjectType.ANALOG_VALUE, 9999), EventState.HIGH_LIMIT, stamp(T1),
                    "operator", now)))
                    .isEqualTo(new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));

            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.HIGH_LIMIT, stamp(T1),
                    "operator", now));
            assertThat(read(p, AV20, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new BACnetValue.BitString(true, true, true));
            // Acknowledged twice: accepted, nothing changes, counted once.
            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV20, EventState.HIGH_LIMIT, stamp(T1),
                    "operator", now));
            assertThat(p.server.statistics().alarmAcknowledgementsAccepted()).isEqualTo(1);
            p.awaitEvent(DiagnosticEvent.Kind.ALARM_ACK_ACCEPTED);
            for (int i = 0; i < 100 && seen.isEmpty(); i++) {
                Thread.sleep(20);
            }
            assertThat(seen).hasSize(1);
            assertThat(seen.getFirst().object()).isEqualTo(AV20);
            assertThat(seen.getFirst().source()).isEqualTo(BACnetValue.CharacterString.of("operator"));
            // Acknowledged and still in alarm: it stays in both summaries, with every transition acknowledged.
            assertThat(await(p.client.getAlarmSummary(ServerLoopbackTest.DEVICE))).containsExactly(
                    new AlarmSummary(AV20, EventState.HIGH_LIMIT, EventTransitions.ALL));
        }
    }

    @Test
    @Requirement({"REQ-AE-001", "REQ-SEG-005", "REQ-AE-018"})
    void eventInformationIsPagedToWhatTheRequesterCanReceive() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> {
            for (int i = 0; i < 12; i++) {
                s.addObject(LocalObject.analogValue(100 + i, "Alarm " + i)
                        .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 50)).build());
            }
        })) {
            for (int i = 0; i < 12; i++) {
                p.server.setEventState(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 100 + i), EventState.HIGH_LIMIT,
                        T1);
            }
            // Max-APDU 206 octets (code 2), no segmentation: a page, with more-events set.
            Apdu a = p.raw(1, ServiceChoice.GET_EVENT_INFORMATION, AlarmEventCodec.encodeGetEventInformation(null),
                    false, 0, 2);
            assertThat(a).isInstanceOf(Apdu.ComplexAck.class);
            byte[] params = ((Apdu.ComplexAck) a).parameters();
            assertThat(params.length).isLessThanOrEqualTo(206 - 3);
            EventInformation page = AlarmEventCodec.decodeGetEventInformationAck(params, DecodeLimits.DEFAULT);
            assertThat(page.moreEvents()).isTrue();
            assertThat(page.summaries()).isNotEmpty().hasSizeLessThan(12);
            // The client pages through with last-received; the whole list arrives once.
            int seen = page.summaries().size();
            ObjectIdentifier last = page.summaries().getLast().object();
            for (int guard = 0; guard < 20; guard++) {
                Apdu next = p.raw(2 + guard, ServiceChoice.GET_EVENT_INFORMATION,
                        AlarmEventCodec.encodeGetEventInformation(last), false, 0, 2);
                EventInformation more = AlarmEventCodec.decodeGetEventInformationAck(
                        ((Apdu.ComplexAck) next).parameters(), DecodeLimits.DEFAULT);
                seen += more.summaries().size();
                if (!more.moreEvents()) {
                    break;
                }
                last = more.summaries().getLast().object();
            }
            assertThat(seen).isEqualTo(12);

            // Malformed requests: GetAlarmSummary takes no parameters; a bad enrollment filter is rejected.
            assertThat(p.raw(40, ServiceChoice.GET_ALARM_SUMMARY, new byte[] {0x09, 0x00}))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(41, ServiceChoice.GET_ENROLLMENT_SUMMARY, new byte[] {0x09, 0x07}))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(42, ServiceChoice.ACKNOWLEDGE_ALARM, Hex.bytes("0901")))
                    .isInstanceOf(Apdu.Reject.class);
            assertThat(p.raw(43, ServiceChoice.GET_EVENT_INFORMATION, Hex.bytes("0c00800002")))
                    .isInstanceOf(Apdu.ComplexAck.class);
        }
    }
}
