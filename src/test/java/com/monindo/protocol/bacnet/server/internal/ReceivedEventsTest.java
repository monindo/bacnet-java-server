package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.AV;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.NC;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.address;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.listen;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.next;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.none;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.to;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.toClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.EnrollmentFilter;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.apdu.AlarmEventCodec;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.client.EventNotification;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.type.BufferReadyParameter;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.EventLogDatum;
import com.monindo.protocol.bacnet.type.EventLogRecord;
import com.monindo.protocol.bacnet.type.EventNotificationSubscription;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.ExtendedNotificationParameter;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.PortPermission;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Event Log, Alert Enrollment and Notification Forwarder objects, and what tells of a lost notification. */
@Timeout(30)
class ReceivedEventsTest {

    private static final ObjectIdentifier LOG = ObjectIdentifier.of(ObjectType.EVENT_LOG, 1);
    private static final ObjectIdentifier FORWARDER = ObjectIdentifier.of(ObjectType.NOTIFICATION_FORWARDER, 1);
    private static final ObjectIdentifier ALERTS = ObjectIdentifier.of(ObjectType.ALERT_ENROLLMENT, 1);
    private static final ObjectIdentifier SELF = ServerLoopbackTest.DEVICE.objectIdentifier();
    private static final ObjectIdentifier OTHER = ObjectIdentifier.of(ObjectType.DEVICE, 77);
    private static final ObjectIdentifier FAR = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 3);
    private static final BACnetValue.Bool TRUE = new BACnetValue.Bool(true);
    private static final BACnetValue.Bool FALSE = new BACnetValue.Bool(false);
    private int invokeId;

    private static LoopbackPair start(Consumer<BACnetServer.Builder> custom, LocalObject... objects)
            throws Exception {
        return LoopbackPair.start(b -> {
            b.writePolicy(w -> true).listElementPolicy(c -> true).alarmAcknowledgementPolicy(a -> true);
            custom.accept(b);
        }, s -> {
            s.addObject(LocalObject.notificationClass(7, "Alarms").priorities(40, 100, 200)
                    .ackRequired(EventTransitions.ALL).build());
            s.addObject(LocalObject.analogValue(40, "Supply temperature").writable().presentValue(50f)
                    .eventReporting(LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1))
                    .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0)).build());
            List.of(objects).forEach(s::addObject);
        });
    }

    private static LocalObject.Builder log() {
        return LocalObject.eventLog(1, "Events");
    }

    private static LocalObject.Builder forwarder() {
        return LocalObject.notificationForwarder(1, "Forwarder");
    }

    private static LocalObject alerts() {
        return LocalObject.alertEnrollment(1, "Alerts").eventReporting(LocalObject.EventReporting.alerts(7, 9)).build();
    }

    /** An alarm of device 77; {@code sequence} makes it another one. */
    static byte[] alarm(ObjectIdentifier device, long process, int sequence) {
        return AlarmEventCodec.encodeEventNotification(new AlarmEventCodec.EventNotificationData(process, device, FAR,
                new TimeStamp.OfSequenceNumber(sequence), 3, 100, EventType.CHANGE_OF_VALUE,
                BACnetValue.CharacterString.of("héhé"), NotifyType.ALARM,
                true, EventState.NORMAL, EventState.OFFNORMAL, List.of(new BACnetValue.Constructed(2, List.of(
                new BACnetValue.Constructed(0, List.of(new BACnetValue.Context(1, new byte[] {0, 0, 0, 0}))),
                new BACnetValue.Context(1, new byte[] {4, 0}))))), 1_400);
    }

    private static void receive(LoopbackPair p, Frame how, byte[] parameters) {
        Apdu apdu = new Apdu.UnconfirmedRequest(ServiceChoice.UNCONFIRMED_EVENT_NOTIFICATION, parameters);
        byte[] frame = switch (how) {
            case UNICAST -> Frames.unicast(BACnetAddress.ip(p.server.localAddress()),
                    false, apdu);
            case BROADCAST -> Frames.broadcast(false, apdu);
            case GLOBAL -> Frames.broadcast(true, apdu);
        };
        ((DefaultBACnetServer) p.server).onDatagram(frame, frame.length, other());
    }

    private enum Frame { UNICAST, BROADCAST, GLOBAL }

    private static InetSocketAddress other() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), 9);
    }

    private Apdu confirmed(LoopbackPair p, byte[] parameters) throws Exception {
        return p.raw(++invokeId, ServiceChoice.CONFIRMED_EVENT_NOTIFICATION, parameters);
    }

    private static List<EventLogRecord> records(LoopbackPair p) throws Exception {
        BACnetValue data = new BACnetValue.ValueList(await(p.client.readRange(ServerLoopbackTest.DEVICE, LOG,
                PropertyReference.of(PropertyIdentifier.LOG_BUFFER), RangeSpec.all())).itemData());
        return Datatypes.listOf(EventLogRecord.TYPE).decode(data);
    }

    static List<String> kinds(LoopbackPair p) throws Exception {
        return records(p).stream().map(r -> switch (r.logDatum()) {
            case EventLogDatum.OfLogStatus s -> "status " + s.value();
            case EventLogDatum.OfNotification n -> "event";
            default -> "other";
        }).toList();
    }

    private static void write(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier property, BACnetValue v)
            throws Exception {
        await(p.client.writeProperty(ServerLoopbackTest.DEVICE, o, PropertyReference.of(property), v));
    }

    private static BACnetError refused(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier property, BACnetValue v) {
        return errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, o, PropertyReference.of(property), v));
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier property) throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, o, property));
    }

    private static void value(LoopbackPair p, float v) {
        p.server.updatePresentValue(AV, new BACnetValue.Real(v));
    }

    private static List<String> lost(LoopbackPair p) {
        return p.events.stream().filter(e -> e.kind() == Kind.NOTIFICATION_UNDELIVERED).map(DiagnosticEvent::detail)
                .toList();
    }

    private static void until(BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(10);
        }
        assertThat(done.getAsBoolean()).isTrue();
    }

    private static boolean bit(LoopbackPair p, int bit) throws Exception {
        return ((BACnetValue.BitString) read(p, SELF, PropertyIdentifier.PROTOCOL_SERVICES_SUPPORTED)).get(bit);
    }

    // ---- Event Log -----------------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-OBJ-EL-001", "REQ-OBJ-EL-005"})
    void theLogKeepsItsOwnEventsAndThoseOfOtherDevices() throws Exception {
        try (LoopbackPair p = start(b -> { }, log().build())) {
            assertThat(bit(p, 2)).isTrue();
            assertThat(bit(p, 29)).isTrue();
            value(p, 90f); // nobody is in the Recipient_List: the log has it all the same
            assertThat(confirmed(p, alarm(OTHER, 5, 1))).isInstanceOf(Apdu.SimpleAck.class);
            receive(p, Frame.GLOBAL, alarm(OTHER, 5, 2));

            List<EventLogRecord> records = records(p);
            assertThat(records).hasSize(3);
            var own = ((EventLogDatum.OfNotification) records.getFirst().logDatum()).value();
            assertThat(own.eventObjectIdentifier()).isEqualTo(AV);
            assertThat(own.priority()).isEqualTo(40);
            var far = ((EventLogDatum.OfNotification) records.get(1).logDatum()).value();
            assertThat(far.initiatingDeviceIdentifier()).isEqualTo(OTHER);
            assertThat(far.processIdentifier()).isEqualTo(5);

            assertThat(errorOf(p.client.readProperty(ServerLoopbackTest.DEVICE, LOG, PropertyIdentifier.LOG_BUFFER))
                    .errorCode()).isEqualTo(ErrorCode.READ_ACCESS_DENIED);
            assertThat(read(p, LOG, PropertyIdentifier.TOTAL_RECORD_COUNT)).isEqualTo(new BACnetValue.Unsigned(3));
            // The server's own notification comes back as a broadcast: it is not a second event.
            receive(p, Frame.BROADCAST, alarm(SELF, 5, 3));
            assertThat(records(p)).hasSize(3);
        }
    }

    @Test
    @Requirement({"REQ-OBJ-EL-002", "REQ-OBJ-EL-003", "REQ-OBJ-EL-004"})
    void theLogRecordsWhatHappensToIt() throws Exception {
        try (LoopbackPair p = start(b -> { }, log().bufferSize(5).stopWhenFull().localEventsOnly().build())) {
            BACnetValue size = new BACnetValue.Unsigned(6);
            assertThat(refused(p, LOG, PropertyIdentifier.BUFFER_SIZE, size))
                    .as("while enabled").isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
            for (int i = 0; i < 5; i++) {
                value(p, i % 2 == 0 ? 90f : 50f);
            }
            assertThat(kinds(p)).hasSize(5).startsWith("event", "event", "event", "event");
            assertThat(records(p).getLast().logDatum()).isInstanceOfSatisfying(EventLogDatum.OfLogStatus.class,
                    s -> assertThat(s.value().logDisabled()).isTrue());
            assertThat(read(p, LOG, PropertyIdentifier.ENABLE)).isEqualTo(FALSE);
            assertThat(refused(p, LOG, PropertyIdentifier.ENABLE, TRUE))
                    .isEqualTo(new BACnetError(ErrorClass.OBJECT, ErrorCode.LOG_BUFFER_FULL));

            assertThat(refused(p, LOG, PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(1)).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            write(p, LOG, PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(0));
            assertThat(records(p)).singleElement().satisfies(r -> assertThat(r.logDatum())
                    .isInstanceOfSatisfying(EventLogDatum.OfLogStatus.class,
                            s -> assertThat(s.value().bufferPurged()).isTrue()));
            write(p, LOG, PropertyIdentifier.BUFFER_SIZE, size);
            for (long wrong : new long[] {3, 1_000_000}) {
                assertThat(refused(p, LOG, PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Unsigned(wrong)).errorCode())
                        .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            }
            write(p, LOG, PropertyIdentifier.ENABLE, TRUE);
            write(p, LOG, PropertyIdentifier.ENABLE, TRUE);
            assertThat(kinds(p)).as("purged, enabled once").hasSize(2);
            write(p, LOG, PropertyIdentifier.STOP_WHEN_FULL, FALSE);
            for (int i = 0; i < 10; i++) {
                value(p, i % 2 == 0 ? 50f : 90f);
            }
            assertThat(kinds(p)).as("the oldest records go").hasSize(6).containsOnly("event");
            write(p, LOG, PropertyIdentifier.STOP_WHEN_FULL, TRUE);
            assertThat(read(p, LOG, PropertyIdentifier.ENABLE)).as("it is full").isEqualTo(FALSE);
            assertThat(refused(p, LOG, PropertyIdentifier.TOTAL_RECORD_COUNT, size).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    void theLogTakesNothingOutsideItsWindow() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        try (LoopbackPair p = start(b -> { }, log().logWindow(now.plusDays(1), null).build())) {
            value(p, 90f);
            assertThat(records(p)).isEmpty();
            write(p, LOG, PropertyIdentifier.START_TIME, ServerValues.optionalDateTime(null));
            write(p, LOG, PropertyIdentifier.STOP_TIME, ServerValues.optionalDateTime(now.minusDays(1)));
            value(p, 50f);
            assertThat(records(p)).isEmpty();
            write(p, LOG, PropertyIdentifier.STOP_TIME, ServerValues.optionalDateTime(now.plusDays(1)));
            value(p, 90f);
            assertThat(records(p)).hasSize(1);
        }
    }

    @Test
    void anEnrollmentTellsThatTheLogFillsUpButNotInTheSameLog() throws Exception {
        try (LoopbackPair p = start(b -> { }, log().build(),
                LocalObject.eventEnrollment(1, "Log ready")
                        .eventReporting(LocalObject.EventReporting.alarm(7, EventType.BUFFER_READY, 1))
                        .monitors(LOG, PropertyIdentifier.LOG_BUFFER)
                        .eventParameters(new EventParameter.OfBufferReady(new BufferReadyParameter(2, 0))).build())) {
            BlockingQueue<EventNotification> q = listen(p);
            Destination d = toClient(p, false);
            ServerNotificationTest.add(p, to(d.recipient(), false, new EventTransitions(false, false, true)));
            value(p, 90f);
            value(p, 50f);
            assertThat(next(q).eventObject()).isEqualTo(AV);
            assertThat(next(q).eventType()).isEqualTo(EventType.BUFFER_READY);
            Thread.sleep(1_200); // the periodic work compares the counters again
            none(q);
            assertThat(records(p)).hasSize(2);
        }
    }

    @Test
    @Requirement("REQ-SEC-004")
    void withoutAnObjectThatTakesThemEventsOfOthersAreRefused() throws Exception {
        try (LoopbackPair p = start(b -> { }, log().localEventsOnly().build(),
                forwarder().localEventsOnly().build())) {
            assertThat(bit(p, 2)).isFalse();
            assertThat(bit(p, 29)).isFalse();
            assertThat(confirmed(p, alarm(OTHER, 5, 1))).isInstanceOf(Apdu.Reject.class);
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 2));
            assertThat(records(p)).isEmpty();
        }
    }

    @Test
    void theNetworkConfiguresTheObjectsOnlyWithAPolicy() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> {
            s.addObject(log().build());
            s.addObject(forwarder().build());
        })) {
            assertThat(refused(p, LOG, PropertyIdentifier.ENABLE, FALSE).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(refused(p, FORWARDER, PropertyIdentifier.OUT_OF_SERVICE, TRUE).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER,
                    PropertyReference.of(PropertyIdentifier.SUBSCRIBED_RECIPIENTS), subscription(p, 1, 5)))
                    .errorCode()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    @Requirement({"REQ-AE-020"})
    void malformedLongAndTooManyEventsAreRefused() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxRequestsPerSecond(20).build()),
                log().build())) {
            assertThat(confirmed(p, new byte[] {1, 2, 3})).isInstanceOf(Apdu.Reject.class);
            byte[] event = alarm(OTHER, 5, 1);
            byte[] tooLong = AlarmEventCodec.encodeEventNotification(new AlarmEventCodec.EventNotificationData(5, OTHER,
                    FAR, new TimeStamp.OfSequenceNumber(1), 3, 100, EventType.CHANGE_OF_VALUE,
                    BACnetValue.CharacterString.of("x".repeat(1_445)),
                    NotifyType.ALARM, true, EventState.NORMAL, EventState.OFFNORMAL, null), 1_500);
            assertThat(confirmed(p, tooLong)).isInstanceOf(Apdu.Abort.class);
            receive(p, Frame.UNICAST, tooLong);
            until(() -> lost(p).size() == 2);
            assertThat(lost(p)).allSatisfy(d -> assertThat(d).contains("longer than one APDU"));
            for (int i = 0; i < 60; i++) {
                receive(p, Frame.UNICAST, event);
            }
            until(() -> p.events.stream().anyMatch(e -> e.kind() == Kind.RATE_LIMITED));
            assertThat(((BACnetValue.Unsigned) read(p, LOG, PropertyIdentifier.TOTAL_RECORD_COUNT)).value())
                    .isBetween(1L, 45L);
        }
    }

    // ---- Alert Enrollment ----------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-OBJ-AL-001", "REQ-OBJ-AL-002", "REQ-OBJ-AL-003"})
    void anAlertTellsTheRecipientsAndIsNeverAcknowledged() throws Exception {
        try (LoopbackPair p = start(b -> { }, alerts(), log().build())) {
            BlockingQueue<EventNotification> q = listen(p);
            ServerNotificationTest.add(p, toClient(p, true));
            assertThat(read(p, ALERTS, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.ObjectId(SELF));

            assertThat(p.server.issueAlert(ALERTS, AV, 12,
                    List.of(new ExtendedNotificationParameter.OfReal(3.5f)))).isTrue();
            EventNotification alert = next(q);
            assertThat(alert.eventObject()).isEqualTo(ALERTS);
            assertThat(alert.eventType()).isEqualTo(EventType.EXTENDED);
            assertThat(alert.notifyType()).isEqualTo(NotifyType.EVENT);
            assertThat(alert.priority()).as("from the Notification Class").isEqualTo(200);
            assertThat(alert.ackRequired()).as("whatever the Notification Class says").isFalse();
            assertThat(alert.fromState()).isEqualTo(EventState.NORMAL);
            assertThat(alert.toState()).isEqualTo(EventState.NORMAL);
            var values = ((NotificationParameters.OfExtended) NotificationParameters.TYPE
                    .decode(alert.eventValues().getFirst())).value();
            assertThat(values.vendorId()).isEqualTo(999);
            assertThat(values.extendedEventType()).isEqualTo(12);
            assertThat(values.parameters()).containsExactly(new ExtendedNotificationParameter.OfObjectIdentifier(AV),
                    new ExtendedNotificationParameter.OfReal(3.5f));
            assertThat(read(p, ALERTS, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.ObjectId(AV));
            assertThat(read(p, ALERTS, PropertyIdentifier.EVENT_STATE)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, ALERTS, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(EventTransitions.ALL.toBitString());
            assertThat(records(p)).hasSize(1);

            write(p, ALERTS, PropertyIdentifier.EVENT_ENABLE, EventTransitions.NONE.toBitString());
            assertThat(p.server.issueAlert(ALERTS, AV, 12, List.of())).isTrue();
            none(q);
            write(p, ALERTS, PropertyIdentifier.EVENT_DETECTION_ENABLE, FALSE);
            assertThat(p.server.issueAlert(ALERTS, SELF, 12, List.of())).isFalse();
            assertThat(read(p, ALERTS, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.ObjectId(AV));
            assertThat(refused(p, ALERTS, PropertyIdentifier.PRESENT_VALUE, new BACnetValue.ObjectId(SELF)).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    void anAlertThatCannotBeSentIsRefused() throws Exception {
        try (LoopbackPair p = start(b -> { }, alerts())) {
            assertThatThrownBy(() -> p.server.issueAlert(AV, SELF, 1, List.of())).hasMessageContaining("not an Alert");
            assertThatThrownBy(() -> p.server.issueAlert(ALERTS, FAR, 1, List.of())).hasMessageContaining("unknown");
            assertThatThrownBy(() -> p.server.issueAlert(ALERTS, SELF, -1, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.issueAlert(ALERTS, SELF, 1, List.of(
                    new ExtendedNotificationParameter.OfOctetString(new BACnetValue.OctetString(new byte[1_500])))))
                    .hasMessageContaining("one APDU");
        }
        assertThatThrownBy(() -> LocalObject.alertEnrollment(1, "a").build()).hasMessageContaining("extended");
        assertThatThrownBy(() -> LocalObject.alertEnrollment(1, "a")
                .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 1)).build())
                .hasMessageContaining("extended");
        assertThatThrownBy(() -> log().bufferSize(3).build()).hasMessageContaining("at least 4");
        assertThatThrownBy(() -> forwarder().processIdentifierFilter(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.trendLog(1, "t").localEventsOnly())
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- Notification Forwarder ------------------------------------------------------------------------------------

    private static BACnetValue subscription(LoopbackPair p, long process, long minutes) {
        return subscriptions(new EventNotificationSubscription(address(p.clientAddress), process, false, minutes));
    }

    private static BACnetValue subscriptions(EventNotificationSubscription... s) {
        return SubscribedRecipients.LIST.encode(List.of(s));
    }

    private static List<EventNotificationSubscription> subscribed(LoopbackPair p) throws Exception {
        return SubscribedRecipients.LIST.decode(read(p, FORWARDER, PropertyIdentifier.SUBSCRIBED_RECIPIENTS));
    }

    private static LoopbackPair forwarding(Consumer<LocalObject.Builder> custom) throws Exception {
        LoopbackPair p = start(b -> { }, forwarder().build());
        try {
            p.server.removeObject(FORWARDER);
            LocalObject.Builder f = forwarder().recipients(List.of(toClient(p, false)));
            custom.accept(f);
            p.server.addObject(f.build());
            return p;
        } catch (RuntimeException e) {
            p.close();
            throw e;
        }
    }

    @Test
    @Requirement({"REQ-OBJ-NF-001", "REQ-OBJ-NF-002"})
    void aForwarderChangesTheProcessIdentifierOnly() throws Exception {
        try (LoopbackPair p = forwarding(f -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            assertThat(confirmed(p, alarm(OTHER, 5, 1))).isInstanceOf(Apdu.SimpleAck.class);
            EventNotification n = next(q);
            assertThat(n.processIdentifier()).isEqualTo(99);
            assertThat(n.confirmed()).isFalse();
            assertThat(n.initiatingDevice().objectIdentifier()).isEqualTo(OTHER);
            assertThat(n.eventObject()).isEqualTo(FAR);
            assertThat(n.timeStamp()).isEqualTo(new TimeStamp.OfSequenceNumber(1));
            assertThat(n.messageText()).isEqualTo("héhé");
            assertThat(n.ackRequired()).isTrue();
        }
        EventMessage m = EventMessage.received(alarm(OTHER, 70_000, 1),
                DecodeLimits.DEFAULT);
        assertThat(m.parameters(70_000)).isEqualTo(alarm(OTHER, 70_000, 1));
        assertThat(m.parameters(3)).isEqualTo(alarm(OTHER, 3, 1));
    }

    @Test
    @Requirement("REQ-OBJ-NF-003")
    void theFiltersOfAForwarder() throws Exception {
        try (LoopbackPair p = forwarding(f -> f.processIdentifierFilter(5))) {
            BlockingQueue<EventNotification> q = listen(p);
            receive(p, Frame.UNICAST, alarm(OTHER, 6, 1));
            none(q);
            write(p, FORWARDER, PropertyIdentifier.PROCESS_IDENTIFIER_FILTER, new BACnetValue.Unsigned(0));
            receive(p, Frame.UNICAST, alarm(OTHER, 6, 2));
            next(q);
            write(p, FORWARDER, PropertyIdentifier.PROCESS_IDENTIFIER_FILTER, new BACnetValue.Null());
            receive(p, Frame.UNICAST, alarm(OTHER, 6, 3));
            next(q);

            write(p, FORWARDER, PropertyIdentifier.OUT_OF_SERVICE, TRUE);
            assertThat(p.server.outOfService(FORWARDER)).isTrue();
            assertThat(read(p, FORWARDER, PropertyIdentifier.STATUS_FLAGS))
                    .isEqualTo(new BACnetValue.BitString(false, false, false, true));
            receive(p, Frame.UNICAST, alarm(OTHER, 6, 4));
            none(q);
            p.server.setOutOfService(FORWARDER, false);

            BACnetValue closed = PortPermission.TYPE.encode(new PortPermission(0, false));
            assertThat(refused(p, FORWARDER, PropertyIdentifier.PORT_FILTER,
                    PortPermission.TYPE.encode(new PortPermission(1, false))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, FORWARDER,
                    PropertyReference.of(PropertyIdentifier.PORT_FILTER, 1), closed));
            assertThat(read(p, FORWARDER, PropertyIdentifier.PORT_FILTER)).isEqualTo(closed);
            receive(p, Frame.UNICAST, alarm(OTHER, 6, 5));
            none(q);
            for (int index : new int[] {0, 2}) {
                assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, FORWARDER,
                        PropertyReference.of(PropertyIdentifier.PORT_FILTER, index), closed)).errorCode())
                        .isIn(ErrorCode.WRITE_ACCESS_DENIED, ErrorCode.INVALID_ARRAY_INDEX);
            }
            assertThat(refused(p, FORWARDER, PropertyIdentifier.LOCAL_FORWARDING_ONLY, TRUE).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    @Requirement("REQ-OBJ-NF-004")
    void aForwarderMakesNoLoop() throws Exception {
        try (LoopbackPair p = forwarding(f -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            receive(p, Frame.GLOBAL, alarm(OTHER, 5, 1));
            receive(p, Frame.BROADCAST, alarm(OTHER, 5, 2));
            none(q); // the client is on the network of the broadcast: it has them
            receive(p, Frame.UNICAST, alarm(SELF, 5, 3));
            none(q); // it comes from here

            receive(p, Frame.UNICAST, alarm(OTHER, 5, 4));
            next(q);
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 4));
            none(q);
            assertThat(lost(p)).singleElement().asString().contains("not forwarded again");

            Recipient everyone = address(0xFFFF);
            Recipient self = new Recipient.OfDevice(SELF);
            for (Recipient r : List.of(everyone, self, address(p.server.localAddress()))) {
                assertThat(refused(p, FORWARDER, PropertyIdentifier.RECIPIENT_LIST, ServerValues.DESTINATIONS
                        .encode(List.of(to(r, false, EventTransitions.ALL)))).errorCode())
                        .as("%s", r).isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
                assertThat(refused(p, FORWARDER, PropertyIdentifier.SUBSCRIBED_RECIPIENTS, subscriptions(
                        new EventNotificationSubscription(r, 1, false, 5))).errorCode())
                        .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            }
        }
    }

    /** With broadcast recipients, a notification does not go back as a broadcast to the network it came from. */
    @Test
    @Requirement("REQ-OBJ-NF-004")
    void aBroadcastRecipientOfAForwarder() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> b.allowBroadcastRecipients(true).writePolicy(w -> true), s -> {
            s.addObject(LocalObject.notificationClass(7, "Alarms").recipients(List.of(
                    to(new Recipient.OfDevice(SELF), false, EventTransitions.ALL))).build());
            s.addObject(LocalObject.analogValue(40, "Supply temperature").presentValue(50f)
                    .eventReporting(LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1))
                    .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0)).build());
            s.addObject(forwarder().recipients(List.of(to(address(0), false, EventTransitions.ALL))).build());
        })) {
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 1));
            assertThat(p.server.statistics().eventNotificationsSent()).isZero();
            assertThat(lost(p)).as("a rule of the standard, not a loss").isEmpty();
            value(p, 90f);
            until(() -> p.server.statistics().eventNotificationsSent() == 1);
            assertThat(refused(p, FORWARDER, PropertyIdentifier.RECIPIENT_LIST, ServerValues.DESTINATIONS
                    .encode(List.of(to(address(0xFFFF), false, EventTransitions.ALL)))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
        }
    }

    @Test
    @Requirement("REQ-OBJ-NF-006")
    void theEventsOfTheServerReachItsForwarderThroughTheNotificationClass() throws Exception {
        try (LoopbackPair p = forwarding(f -> f.localEventsOnly().processIdentifierFilter(99))) {
            BlockingQueue<EventNotification> q = listen(p);
            value(p, 90f);
            none(q);
            ServerNotificationTest.add(p, to(new Recipient.OfDevice(SELF), true, EventTransitions.ALL));
            value(p, 50f);
            EventNotification n = next(q);
            assertThat(n.eventObject()).isEqualTo(AV);
            assertThat(n.confirmed()).as("as the forwarder says").isFalse();
            none(q);

            p.server.removeObject(FORWARDER);
            value(p, 90f);
            until(() -> lost(p).size() == 1);
            assertThat(lost(p).getFirst()).contains("no Notification Forwarder");
        }
    }

    @Test
    @Requirement("REQ-OBJ-NF-005")
    void aClientSubscribesForATime() throws Exception {
        AtomicLong nanos = new AtomicLong();
        List<BACnetValue> told = new ArrayList<>();
        try (LoopbackPair p = start(b -> b.writeListener(w -> told.add(w.value()))
                .limits(ServerLimits.builder().maxRecipientsPerClass(2).build()))) {
            ObjectDatabase db = ((DefaultBACnetServer) p.server).database();
            db.setNanoClock(nanos::get);
            p.server.addObject(forwarder().build());
            PropertyReference list = PropertyReference.of(PropertyIdentifier.SUBSCRIBED_RECIPIENTS);
            BlockingQueue<EventNotification> q = listen(p);
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER, list, subscription(p, 1, 10)));
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 1));
            assertThat(next(q).processIdentifier()).isEqualTo(1);

            nanos.addAndGet(TimeUnit.SECONDS.toNanos(61));
            assertThat(subscribed(p)).singleElement().satisfies(s -> assertThat(s.timeRemaining()).isEqualTo(9));
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER, list, subscription(p, 2, 1)));
            assertThat(subscribed(p)).extracting(EventNotificationSubscription::timeRemaining).containsExactly(9L, 1L);
            until(() -> told.size() == 2);
            assertThat(SubscribedRecipients.LIST.decode(told.getLast())).as("what the listener gets")
                    .extracting(EventNotificationSubscription::timeRemaining).containsExactly(9L, 1L);
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER, list,
                    subscription(p, 3, 1))).errorClass()).isEqualTo(ErrorClass.RESOURCES);
            for (long wrong : new long[] {0, SubscribedRecipients.MAX_MINUTES + 1, 1L << 40}) {
                assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER, list,
                        subscription(p, 1, wrong))).errorCode()).isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            }

            nanos.addAndGet(TimeUnit.SECONDS.toNanos(59)); // exactly two minutes: 8 are left
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER, list, subscription(p, 1, 20)));
            nanos.addAndGet(TimeUnit.SECONDS.toNanos(2)); // the second one ends
            assertThat(subscribed(p)).singleElement().satisfies(s -> {
                assertThat(s.processIdentifier()).isEqualTo(1);
                assertThat(s.timeRemaining()).as("renewed").isEqualTo(20);
            });

            // To remove an entry, the recipient and the process identifier are enough.
            List<BACnetValue> whole = ((BACnetValue.ValueList) subscription(p, 1, 1)).values();
            BACnetValue two = new BACnetValue.ValueList(whole.subList(0, 2));
            await(p.client.removeListElement(ServerLoopbackTest.DEVICE, FORWARDER, list, two));
            assertThat(subscribed(p)).isEmpty();
            assertThat(errorOf(p.client.removeListElement(ServerLoopbackTest.DEVICE, FORWARDER, list, two)).errorCode())
                    .isEqualTo(ErrorCode.LIST_ELEMENT_NOT_FOUND);
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 2));
            none(q);
        }
    }

    @Test
    @Requirement("REQ-OBJ-NF-005")
    void theObjectsSurviveARestart() throws Exception {
        FaultStore store = new FaultStore();
        AtomicLong nanos = new AtomicLong();
        Consumer<BACnetServer> objects = s -> {
            ((DefaultBACnetServer) s).database().setNanoClock(nanos::get);
            s.addObject(forwarder().build());
            s.addObject(alerts());
            s.addObject(log().build());
        };
        Consumer<BACnetServer.Builder> options = b -> b.stateStore(store).writePolicy(w -> true)
                .listElementPolicy(c -> true);
        BACnetValue subscriber;
        List<String> recorded;
        try (LoopbackPair p = LoopbackPair.start(options, objects)) {
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, FORWARDER,
                    PropertyReference.of(PropertyIdentifier.SUBSCRIBED_RECIPIENTS), subscription(p, 1, 10)));
            subscriber = read(p, FORWARDER, PropertyIdentifier.SUBSCRIBED_RECIPIENTS);
            write(p, FORWARDER, PropertyIdentifier.PROCESS_IDENTIFIER_FILTER, new BACnetValue.Unsigned(5));
            write(p, FORWARDER, PropertyIdentifier.PORT_FILTER, PortPermission.TYPE.encode(new PortPermission(0, false)));
            p.server.setOutOfService(FORWARDER, true);
            p.server.issueAlert(ALERTS, LOG, 1, List.of());
            write(p, LOG, PropertyIdentifier.ENABLE, FALSE);
            write(p, LOG, PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Unsigned(50));
            write(p, LOG, PropertyIdentifier.STOP_WHEN_FULL, TRUE);
            recorded = kinds(p);
            assertThat(recorded).isNotEmpty();
        }
        try (LoopbackPair p = LoopbackPair.start(options, objects)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(read(p, FORWARDER, PropertyIdentifier.SUBSCRIBED_RECIPIENTS)).isEqualTo(subscriber);
            assertThat(read(p, FORWARDER, PropertyIdentifier.PROCESS_IDENTIFIER_FILTER))
                    .isEqualTo(new BACnetValue.Unsigned(5));
            assertThat(read(p, FORWARDER, PropertyIdentifier.PORT_FILTER))
                    .isEqualTo(PortPermission.TYPE.encode(new PortPermission(0, false)));
            assertThat(p.server.outOfService(FORWARDER)).isTrue();
            assertThat(read(p, ALERTS, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.ObjectId(LOG));
            assertThat(read(p, LOG, PropertyIdentifier.ENABLE)).isEqualTo(FALSE);
            assertThat(read(p, LOG, PropertyIdentifier.BUFFER_SIZE)).isEqualTo(new BACnetValue.Unsigned(50));
            assertThat(kinds(p)).as("the log is off: no record about the restart").isEqualTo(recorded);
            nanos.addAndGet(TimeUnit.MINUTES.toNanos(11));
            until(() -> store.states.entrySet().stream().filter(e -> e.getKey().equals(FORWARDER))
                    .noneMatch(e -> new String(e.getValue(), StandardCharsets.ISO_8859_1)
                            .contains(new String(new byte[] {127, 0, 0, 1},
                                    StandardCharsets.ISO_8859_1))));
        }
    }

    /** The time during which the server did not run counts. */
    @Test
    @Requirement("REQ-OBJ-NF-005")
    void theTimeOfASubscriptionGoesOnWhileTheServerIsStopped() throws Exception {
        SubscribedRecipients s = new SubscribedRecipients((r, confirmed, forwarder) -> null, 5, () -> 0);
        EventNotificationSubscription ten = new EventNotificationSubscription(new Recipient.OfDevice(OTHER), 1, true, 10);
        s.write(subscriptions(ten));
        s.elapsed(301);
        assertThat(SubscribedRecipients.LIST.decode(s.read()).getFirst().timeRemaining()).isEqualTo(5);
        s.elapsed(Long.MAX_VALUE);
        assertThat(s.targets()).isEmpty();
        assertThat(SubscribedRecipients.LIST.decode(s.read())).isEmpty();
        s.write(subscriptions(new EventNotificationSubscription(ten.recipient(), 1, true, SubscribedRecipients.KEEP)));
        assertThat(s.targets()).as("nothing to keep").isEmpty();
    }

    /** Two forwarders that name each other: the notification does not go round for ever. */
    @Test
    @Requirement("REQ-OBJ-NF-004")
    void twoForwardersThatNameEachOtherStop() throws Exception {
        int port = TestPorts.udp();
        InetSocketAddress second = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        try (LoopbackPair p = start(b -> { }, forwarder().recipients(List.of(
                to(address(second), true, EventTransitions.ALL))).build());
             BACnetServer other = BACnetServer.builder().device(78, "second").vendor(999, "tests")
                     .bindAddress(InetAddress.getLoopbackAddress()).port(port)
                     .broadcastAddress(InetAddress.getLoopbackAddress()).announceOnStart(false).build()) {
            other.addObject(forwarder().recipients(List.of(
                    to(address(p.server.localAddress()), true, EventTransitions.ALL))).build());
            other.start();
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 1));
            until(() -> !lost(p).isEmpty() || p.server.statistics().eventNotificationsSent() > 1);
            Thread.sleep(500);
            assertThat(p.server.statistics().eventNotificationsSent()
                    + other.statistics().eventNotificationsSent()).isLessThanOrEqualTo(4);
        }
    }

    // ---- lost notifications ----------------------------------------------------------------------------------------

    @Test
    @Requirement("REQ-AE-020")
    void eachLossGivesADiagnosticEvent() throws Exception {
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             LoopbackPair p = start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll())
                     .limits(ServerLimits.builder().maxPendingNotifications(2).build()))) {
            InetSocketAddress at = new InetSocketAddress(silent.getLocalAddress(), silent.getLocalPort());
            ServerNotificationTest.add(p, to(address(at), true, EventTransitions.ALL));
            value(p, 90f);
            until(() -> !lost(p).isEmpty());
            assertThat(lost(p)).singleElement().asString().startsWith("event of " + AV + " not delivered to ")
                    .contains("(process 99)", "not acknowledged");
            assertThat(p.events.stream().filter(e -> e.kind() == Kind.NOTIFICATION_UNDELIVERED).findFirst()
                    .orElseThrow().kind().severity()).isEqualTo(DiagnosticEvent.Severity.WARNING);

            p.events.clear();
            for (int i = 0; i < 4; i++) { // one on its way, two wait, one is too much
                value(p, i % 2 == 0 ? 50f : 90f);
            }
            until(() -> lost(p).stream().anyMatch(d -> d.contains("more than 2 notifications wait")));

            write(p, NC, PropertyIdentifier.RECIPIENT_LIST, ServerValues.DESTINATIONS.encode(List.of(
                    to(new Recipient.OfDevice(OTHER), false, EventTransitions.ALL))));
            value(p, 50f);
            until(() -> lost(p).stream().anyMatch(d -> d.contains("no address found")));
            await(p.client.deviceCommunicationControl(ServerLoopbackTest.DEVICE,
                    CommunicationState.INITIATION_DISABLED, Duration.ofMinutes(1), null));
            value(p, 90f);
            until(() -> lost(p).stream().anyMatch(d -> d.contains("communication is disabled")));
            assertThat(p.server.statistics().eventNotificationsDropped()).isGreaterThanOrEqualTo(3);
        }
    }

    /** A flood of forged notifications does not push out the alarms of the server. */
    @Test
    @Requirement({"REQ-AE-020", "REQ-SEC-004"})
    void forwardedNotificationsHaveABoundOfTheirOwn() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxPendingNotifications(3)
                .maxDiagnosticEventsPerSecond(1_000).build()),
                forwarder().recipients(List.of(to(new Recipient.OfDevice(OTHER), false, EventTransitions.ALL)))
                        .build())) {
            ServerNotificationTest.add(p, to(new Recipient.OfDevice(OTHER), false, EventTransitions.ALL));
            value(p, 90f);
            value(p, 50f);
            for (int i = 0; i < 20; i++) {
                receive(p, Frame.UNICAST, alarm(ObjectIdentifier.of(ObjectType.DEVICE, 79), 5, i));
            }
            until(() -> lost(p).size() == 17);
            assertThat(lost(p)).allSatisfy(d -> assertThat(d).contains("device", "79"));
        }
    }

    @Test
    void anEnrollmentSummaryFindsTheObjectsThatNotifyARecipient() throws Exception {
        try (LoopbackPair p = start(b -> { }, alerts())) {
            ServerNotificationTest.add(p, to(new Recipient.OfDevice(OTHER), false, EventTransitions.ALL));
            EnrollmentFilter.Recipient device = new EnrollmentFilter.Recipient.Device(OTHER);
            assertThat(await(p.client.getEnrollmentSummary(ServerLoopbackTest.DEVICE, EnrollmentFilter.all()
                    .withRecipient(new EnrollmentFilter.RecipientProcess(device, 99))))).hasSize(2);
            assertThat(await(p.client.getEnrollmentSummary(ServerLoopbackTest.DEVICE, EnrollmentFilter.all()
                    .withRecipient(new EnrollmentFilter.RecipientProcess(device, 98))))).isEmpty();
        }
    }

    @Test
    void theMemoryOfRepeatsIsBounded() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxRequestsPerSecond(100_000)
                .maxQueuedRequests(5_000).maxNotificationsPerSecond(10_000).maxPendingNotifications(5_000).build()),
                forwarder().recipients(List.of(toSilence())).build())) {
            LongSupplier sent = () -> p.server.statistics().eventNotificationsSent();
            for (int i = 0; i < 1_001; i++) {
                receive(p, Frame.UNICAST, alarm(OTHER, 5, i));
            }
            until(() -> sent.getAsLong() == 1_001);
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 1_000));
            until(() -> !lost(p).isEmpty()); // still known
            receive(p, Frame.UNICAST, alarm(OTHER, 5, 0));
            until(() -> sent.getAsLong() == 1_002); // forgotten: 1000 others came after it
        }
    }

    /** An unconfirmed recipient on a port where nobody listens. */
    private static Destination toSilence() {
        return to(address(other()), false, EventTransitions.ALL);
    }
}
