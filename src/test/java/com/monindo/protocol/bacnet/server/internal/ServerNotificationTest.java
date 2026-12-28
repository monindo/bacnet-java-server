package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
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
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.EventNotification;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.DaysOfWeek;
import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Event notifications of the server, received by the library's client on 127.0.0.1. */
@Timeout(30)
class ServerNotificationTest {

    private static final int BROADCASTS = TestPorts.udp();

    static final ObjectIdentifier AV = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 40);
    static final ObjectIdentifier NC = ObjectIdentifier.of(ObjectType.NOTIFICATION_CLASS, 7);
    private static final PropertyReference RECIPIENTS = PropertyReference.of(PropertyIdentifier.RECIPIENT_LIST);
    private static final DaysOfWeek EVERY_DAY = new DaysOfWeek(true, true, true, true, true, true, true);
    private static final BACnetValue.Time FIRST = new BACnetValue.Time(0, 0, 0, 0);
    private static final BACnetValue.Time LAST = new BACnetValue.Time(23, 59, 59, 99);

    private static void objects(BACnetServer s) {
        s.addObject(LocalObject.notificationClass(7, "Alarms").priorities(40, 100, 200)
                .ackRequired(new EventTransitions(true, false, false)).build());
        s.addObject(LocalObject.analogValue(40, "Supply temperature").writable().presentValue(50f)
                .eventReporting(LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1))
                .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0)).build());
    }

    private static LoopbackPair start(Consumer<BACnetServer.Builder> custom) throws Exception {
        return LoopbackPair.start(b -> {
            b.writePolicy(w -> true).listElementPolicy(c -> true).alarmAcknowledgementPolicy(a -> true);
            custom.accept(b);
        }, ServerNotificationTest::objects);
    }

    static Recipient address(InetSocketAddress a) {
        byte[] ip = a.getAddress().getAddress();
        return address(0, ip[0], ip[1], ip[2], ip[3], a.getPort() >> 8, a.getPort());
    }

    static Recipient address(int network, int... mac) {
        byte[] octets = new byte[mac.length];
        for (int i = 0; i < mac.length; i++) {
            octets[i] = (byte) mac[i];
        }
        return new Recipient.OfAddress(new Address(network, new BACnetValue.OctetString(octets)));
    }

    static Destination to(Recipient r, boolean confirmed, EventTransitions transitions) {
        return new Destination(EVERY_DAY, FIRST, LAST, r, 99, confirmed, transitions);
    }

    static Destination toClient(LoopbackPair p, boolean confirmed) {
        return to(address(p.clientAddress), confirmed, EventTransitions.ALL);
    }

    static void add(LoopbackPair p, Destination d) throws Exception {
        await(p.client.addListElement(ServerLoopbackTest.DEVICE, NC, RECIPIENTS,
                ServerValues.DESTINATIONS.encode(List.of(d))));
    }

    static BlockingQueue<EventNotification> listen(LoopbackPair p) {
        return listen(p.client);
    }

    static BlockingQueue<EventNotification> listen(BACnetClient client) {
        BlockingQueue<EventNotification> received = new LinkedBlockingQueue<>();
        client.eventNotifications().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(EventNotification n) {
                received.add(n);
            }

            @Override
            public void onError(Throwable t) {
                // nothing: the test then receives nothing
            }

            @Override
            public void onComplete() {
                // nothing
            }
        });
        return received;
    }

    static EventNotification next(BlockingQueue<EventNotification> q) throws InterruptedException {
        EventNotification n = q.poll(5, TimeUnit.SECONDS);
        assertThat(n).as("an event notification").isNotNull();
        return n;
    }

    static void none(BlockingQueue<EventNotification> q) throws InterruptedException {
        assertThat(q.poll(400, TimeUnit.MILLISECONDS)).isNull();
    }

    private static void value(LoopbackPair p, float v) {
        p.server.updatePresentValue(AV, new BACnetValue.Real(v));
    }

    @Test
    @Requirement({"REQ-AE-014", "REQ-AE-015", "REQ-AE-017", "REQ-OBJ-NC-001"})
    void aClientSubscribesReceivesTheAlarmAcknowledgesItAndSeesTheReturnToNormal() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, true));

            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                    new BACnetValue.Real(90f)));
            EventNotification alarm = next(q);
            assertThat(alarm.confirmed()).isTrue();
            assertThat(alarm.processIdentifier()).isEqualTo(99);
            assertThat(alarm.initiatingDevice()).isEqualTo(ServerLoopbackTest.DEVICE);
            assertThat(alarm.eventObject()).isEqualTo(AV);
            assertThat(alarm.notificationClass()).isEqualTo(7);
            assertThat(alarm.priority()).as("from the Notification Class").isEqualTo(40);
            assertThat(alarm.eventType()).isEqualTo(EventType.OUT_OF_RANGE);
            assertThat(alarm.notifyType()).isEqualTo(NotifyType.ALARM);
            assertThat(alarm.ackRequired()).isTrue();
            assertThat(alarm.fromState()).isEqualTo(EventState.NORMAL);
            assertThat(alarm.toState()).isEqualTo(EventState.HIGH_LIMIT);
            var values = ((NotificationParameters.OfOutOfRange) NotificationParameters.TYPE
                    .decode(alarm.eventValues().getFirst())).value();
            assertThat(values.exceedingValue()).isEqualTo(90f);
            assertThat(values.exceededLimit()).isEqualTo(80f);
            assertThat(values.deadband()).isEqualTo(5f);
            assertThat(values.statusFlags().inAlarm()).isTrue();

            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV, EventState.HIGH_LIMIT,
                    alarm.timeStamp(), "operator", alarm.timeStamp()));
            EventNotification ack = next(q);
            assertThat(ack.notifyType()).isEqualTo(NotifyType.ACK_NOTIFICATION);
            assertThat(ack.confirmed()).isTrue();
            assertThat(ack.toState()).isEqualTo(EventState.HIGH_LIMIT);
            assertThat(ack.ackRequired()).isNull();
            assertThat(ack.fromState()).isNull();
            assertThat(ack.eventValues()).isEmpty();
            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AV, EventState.HIGH_LIMIT,
                    alarm.timeStamp(), "operator", alarm.timeStamp()));
            none(q); // a second acknowledgement tells nobody

            value(p, 60f);
            EventNotification normal = next(q);
            assertThat(normal.toState()).isEqualTo(EventState.NORMAL);
            assertThat(normal.fromState()).isEqualTo(EventState.HIGH_LIMIT);
            assertThat(normal.priority()).isEqualTo(200);
            assertThat(normal.ackRequired()).isFalse();
            assertThat(((NotificationParameters.OfOutOfRange) NotificationParameters.TYPE
                    .decode(normal.eventValues().getFirst())).value().exceededLimit())
                    .as("the limit of the state it leaves").isEqualTo(80f);
            assertThat(p.server.statistics().eventNotificationsSent()).isEqualTo(3);
            assertThat(p.server.statistics().eventNotificationsFailed()).isZero();
        }
    }

    @Test
    @Requirement({"REQ-AE-008", "REQ-AE-013"})
    void aFaultGoesFirstAndReturnsThroughNormal() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            value(p, 90f);
            assertThat(next(q).confirmed()).isFalse();

            p.server.setReliability(AV, 1); // no-sensor
            EventNotification fault = next(q);
            assertThat(fault.toState()).isEqualTo(EventState.FAULT);
            assertThat(fault.eventType()).isEqualTo(EventType.CHANGE_OF_RELIABILITY);
            assertThat(fault.priority()).isEqualTo(100);
            var values = ((NotificationParameters.OfChangeOfReliability) NotificationParameters.TYPE
                    .decode(fault.eventValues().getFirst())).value();
            assertThat(values.reliability()).isEqualTo(1);
            assertThat(values.statusFlags().fault()).isTrue();
            assertThat(values.propertyValues()).singleElement()
                    .satisfies(v -> assertThat(v.value()).isEqualTo(new BACnetValue.Real(90f)));

            value(p, 10f); // the algorithm does not run
            p.server.setEventState(AV, EventState.NORMAL, Instant.now()); // and the application cannot end a fault
            none(q);
            p.server.setReliability(AV, 4);
            assertThat(next(q).fromState()).as("another fault is a transition").isEqualTo(EventState.FAULT);

            p.server.setReliability(AV, 0);
            EventNotification normal = next(q);
            assertThat(normal.fromState()).isEqualTo(EventState.FAULT);
            assertThat(normal.toState()).isEqualTo(EventState.NORMAL);
            assertThat(normal.eventType()).isEqualTo(EventType.CHANGE_OF_RELIABILITY);
            EventNotification low = next(q);
            assertThat(low.fromState()).isEqualTo(EventState.NORMAL);
            assertThat(low.toState()).isEqualTo(EventState.LOW_LIMIT);
        }
    }

    @Test
    @Requirement({"REQ-OBJ-NC-002", "REQ-AE-011"})
    void aRecipientReceivesOnlyItsTransitionsDaysAndHours() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            Recipient me = address(p.clientAddress);
            add(p, to(me, false, new EventTransitions(false, false, true)));
            value(p, 90f);
            value(p, 50f);
            assertThat(next(q).toState()).as("to-normal only").isEqualTo(EventState.NORMAL);
            none(q);

            // Event_Enable stops the notification, not the state.
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PropertyReference.of(PropertyIdentifier.EVENT_ENABLE),
                    new EventTransitions(true, true, false).toBitString()));
            value(p, 90f);
            value(p, 50f);
            none(q);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV, PropertyIdentifier.EVENT_STATE)))
                    .isEqualTo(new BACnetValue.Enumerated(0));
        }
    }

    @Test
    @Requirement("REQ-OBJ-NC-002")
    void theDayAndTheTimeWindowIncludeTheirLimits() {
        // 2026-12-25 is a Friday.
        LocalDateTime friday = LocalDateTime.of(2026, 12, 25, 8, 0, 0, 0);
        DaysOfWeek fridays = new DaysOfWeek(false, false, false, false, true, false, false);
        Destination d = new Destination(fridays, new BACnetValue.Time(8, 0, 0, 0),
                new BACnetValue.Time(17, 30, -1, -1), address(0, 192, 0, 2, 1, 0xBA, 0xC0), 1, false,
                EventTransitions.ALL);
        NotificationClassObject c = new NotificationClassObject(
                LocalObject.notificationClass(1, "c").recipients(List.of(d)).build(), (r, confirmed, forwarder) -> null, 5);
        assertThat(c.destinations(0, friday)).hasSize(1);
        assertThat(c.destinations(0, friday.minusNanos(10_000_000))).isEmpty();
        assertThat(c.destinations(0, friday.withHour(17).withMinute(30).withSecond(59))).hasSize(1);
        assertThat(c.destinations(0, friday.withHour(17).withMinute(31))).isEmpty();
        assertThat(c.destinations(0, friday.plusDays(1))).isEmpty();
    }

    @Test
    @Requirement("REQ-AE-014")
    void aDeviceRecipientIsFoundWithWhoIs() throws Exception {
        try (LoopbackPair p = start(b -> { });
             DatagramSocket device = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            device.setSoTimeout(5_000);
            DefaultBACnetServer server = (DefaultBACnetServer) p.server;
            add(p, to(new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 4711)), false,
                    EventTransitions.ALL));
            InetSocketAddress source = new InetSocketAddress(device.getLocalAddress(), device.getLocalPort());
            byte[] iAm = iAm(4711);
            server.onDatagram(iAm, iAm.length, source); // not asked for: not kept
            value(p, 90f);
            Thread.sleep(100);
            assertThat(p.server.statistics().eventNotificationsSent()).isZero();
            iAm = iAm(4711); // the node overwrites a datagram that it handled
            server.onDatagram(iAm, iAm.length, source);

            byte[] buffer = new byte[1500];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            device.receive(packet);
            assertThat(buffer[1]).as("unicast").isEqualTo((byte) 0x0A);
            assertThat(buffer[5] & 3).as("network priority life safety, for priority 40").isEqualTo(3);
            assertThat(buffer[6]).as("unconfirmed request").isEqualTo((byte) 0x10);
            assertThat(buffer[7]).as("UnconfirmedEventNotification").isEqualTo((byte) 3);

            // Another host that claims the device while the server does not ask changes nothing.
            byte[] other = iAm(4711);
            server.onDatagram(other, other.length, new InetSocketAddress(InetAddress.getLoopbackAddress(), 9));
            value(p, 50f);
            device.receive(packet);
            assertThat(buffer[7]).isEqualTo((byte) 3);
        }
    }

    private static byte[] iAm(int device) {
        return com.monindo.protocol.bacnet.tsm.Frames.broadcast(false,
                new com.monindo.protocol.bacnet.apdu.Apdu.UnconfirmedRequest(
                        com.monindo.protocol.bacnet.apdu.ServiceChoice.I_AM,
                        com.monindo.protocol.bacnet.apdu.DiscoveryCodec.encodeIAm(
                                ObjectIdentifier.of(ObjectType.DEVICE, device), 1476,
                                3, 999)));
    }

    @Test
    @Requirement("REQ-AE-020")
    void aSilentRecipientDelaysNoOtherAndTheQueueIsBounded() throws Exception {
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             LoopbackPair p = start(b -> b.limits(com.monindo.protocol.bacnet.server.ServerLimits.builder()
                     .maxPendingNotifications(3).build()))) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, to(address(new InetSocketAddress(silent.getLocalAddress(), silent.getLocalPort())), true,
                    EventTransitions.ALL));
            add(p, toClient(p, false));
            for (int i = 0; i < 4; i++) {
                value(p, 90f);
                value(p, 50f);
            }
            for (int i = 0; i < 8; i++) {
                assertThat(next(q).toState()).isEqualTo(i % 2 == 0 ? EventState.HIGH_LIMIT : EventState.NORMAL);
            }
            // The bound is for all recipients: a notification to the client takes a place too, for a moment. So one is
            // in flight to the silent recipient, two wait, and the five oldest are dropped.
            assertThat(p.server.statistics().eventNotificationsDropped()).isEqualTo(5);
        }
    }

    @Test
    @Requirement("REQ-AE-020")
    void theRateOfOneRecipientIsBoundedAndNothingIsLost() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(com.monindo.protocol.bacnet.server.ServerLimits.builder()
                .maxNotificationsPerSecond(2).build()))) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            for (int i = 0; i < 3; i++) {
                value(p, 90f);
                value(p, 50f);
            }
            next(q);
            next(q);
            assertThat(q.poll(100, TimeUnit.MILLISECONDS)).as("above the rate").isNull();
            for (int i = 0; i < 4; i++) {
                next(q);
            }
            assertThat(p.server.statistics().eventNotificationsDropped()).isZero();
        }
    }

    @Test
    @Requirement("REQ-SEC-004")
    void theRecipientListRefusesEveryChangeByDefault() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerNotificationTest::objects)) {
            BACnetError denied = new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
            BACnetValue list = ServerValues.DESTINATIONS.encode(List.of(toClient(p, false)));
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, NC, RECIPIENTS, list)))
                    .isEqualTo(denied);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, NC,
                    PropertyReference.of(PropertyIdentifier.RECIPIENT_LIST), list)).errorCode()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    @Requirement("REQ-SEC-004")
    void broadcastMulticastAndTheServerItselfAreNoRecipients() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            int port = p.server.localAddress().getPort();
            List<Recipient> refused = List.of(address(0), address(12), address(0xFFFF),
                    address(0, 255, 255, 255, 255, 0xBA, 0xC0), address(5, 0xFF),
                    address(0, 239, 1, 2, 3, 0xBA, 0xC0), address(0, 0, 0, 0, 0, 0xBA, 0xC0),
                    address(0, 127, 0, 0, 1, port >> 8, port), address(0, 1, 2, 3),
                    new Recipient.OfDevice(AV));
            for (Recipient r : refused) {
                assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, NC,
                        PropertyReference.of(PropertyIdentifier.RECIPIENT_LIST),
                        ServerValues.DESTINATIONS.encode(List.of(to(r, false, EventTransitions.ALL)))))
                        .errorCode()).as(r.toString()).isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            }
            assertThatThrownBy(() -> p.server.addObject(LocalObject.notificationClass(8, "Broadcast")
                    .recipients(List.of(to(address(0), false, EventTransitions.ALL))).build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, NC, PropertyIdentifier.RECIPIENT_LIST)))
                    .isEqualTo(new BACnetValue.ValueList(List.of()));
        }
        try (LoopbackPair p = start(b -> b.allowBroadcastRecipients(true))) {
            add(p, to(address(0), false, EventTransitions.ALL));
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, NC, RECIPIENTS,
                    ServerValues.DESTINATIONS.encode(List.of(to(address(0), true, EventTransitions.ALL)))))
                    .errorCode()).as("confirmed to a broadcast").isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
        }
    }

    @Test
    @Requirement("REQ-OBJ-NC-001")
    void theListIsBoundedAndPrioritiesAreAnArray() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(com.monindo.protocol.bacnet.server.ServerLimits.builder()
                .maxRecipientsPerClass(1).build()))) {
            add(p, toClient(p, false));
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, NC, RECIPIENTS,
                    ServerValues.DESTINATIONS.encode(List.of(toClient(p, true)))))
                    .errorClass()).isEqualTo(ErrorClass.RESOURCES);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, NC, PropertyReference.of(PropertyIdentifier.PRIORITY),
                    new BACnetValue.ValueList(List.of(new BACnetValue.Unsigned(1), new BACnetValue.Unsigned(2),
                            new BACnetValue.Unsigned(3)))));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, NC, PropertyIdentifier.PRIORITY)))
                    .isEqualTo(new BACnetValue.ValueList(List.of(new BACnetValue.Unsigned(1),
                            new BACnetValue.Unsigned(2), new BACnetValue.Unsigned(3))));
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, NC, PropertyReference.of(PropertyIdentifier.PRIORITY),
                    new BACnetValue.Unsigned(3))).errorCode()).isEqualTo(ErrorCode.INVALID_DATA_TYPE);
        }
    }

    @Test
    void aChangeThatIsOnlyTriedOrRefusedNotifiesNobody() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            ObjectDatabase db = ((DefaultBACnetServer) p.server).database();
            assertThat(db.trial(AV, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                    new BACnetValue.Real(90f), -1)).isTrue();
            none(q);
            assertThat(p.server.presentValue(AV)).isEqualTo(new BACnetValue.Real(50f));
        }
    }

    @Test
    void withoutTheNotificationClassNothingIsSentAndTheReportingValuesApply() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            assertThat(p.server.removeObject(NC)).isTrue();
            value(p, 90f);
            none(q);
            assertThat(((DefaultBACnetServer) p.server).database().events().eventObjects()).singleElement()
                    .satisfies(v -> assertThat(v.reporting().priorities()).containsExactly(1L, 1L, 1L));
        }
    }

    @Test
    @Requirement({"REQ-AE-014", "REQ-AE-020"})
    void nothingIsSentWhileInitiationIsDisabled() throws Exception {
        try (LoopbackPair p = start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()))) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, true));
            await(p.client.deviceCommunicationControl(ServerLoopbackTest.DEVICE,
                    CommunicationState.INITIATION_DISABLED, null, null));
            // The server answers first, then changes its state.
            for (int i = 0; i < 200 && p.server.communicationState() == CommunicationState.ENABLED; i++) {
                Thread.sleep(10);
            }
            assertThat(p.server.communicationState()).isEqualTo(CommunicationState.INITIATION_DISABLED);

            value(p, 90f);
            none(q);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV,
                    PropertyReference.of(PropertyIdentifier.EVENT_STATE))))
                    .as("the state changes all the same").isEqualTo(new BACnetValue.Enumerated(3));
            assertThat(p.server.statistics().eventNotificationsSent()).isZero();
            assertThat(p.server.statistics().eventNotificationsDropped()).isEqualTo(1);

            p.server.enableCommunication();
            none(q); // the alarm of that time is not sent later
            value(p, 50f);
            assertThat(next(q).toState()).isEqualTo(EventState.NORMAL);
        }
    }

    @Test
    @Requirement("REQ-AE-014")
    void anAlarmFoundBeforeTheStartIsSentWhenTheServerStarts() throws Exception {
        try (DatagramSocket recipient = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            recipient.setSoTimeout(3_000);
            InetSocketAddress to = new InetSocketAddress(recipient.getLocalAddress(), recipient.getLocalPort());
            try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> {
                s.addObject(LocalObject.notificationClass(7, "Alarms")
                        .recipients(List.of(to(address(to), false, EventTransitions.ALL))).build());
                s.addObject(LocalObject.analogInput(40, "Room").presentValue(50f)
                        .eventReporting(LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1))
                        .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0)).build());
                s.updatePresentValue(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 40), new BACnetValue.Real(90f));
            })) {
                byte[] buffer = new byte[1500];
                recipient.receive(new DatagramPacket(buffer, buffer.length));
                assertThat(buffer[7]).as("UnconfirmedEventNotification").isEqualTo((byte) 3);
                assertThat(p.server.statistics().eventNotificationsSent()).isEqualTo(1);
            }
        }
    }

    @Test
    @Requirement("REQ-AE-020")
    void noAddressIsAskedForWhileInitiationIsDisabled() throws Exception {
        try (LoopbackPair p = start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll())
                     .broadcastPort(BROADCASTS));
             DatagramSocket network = new DatagramSocket(BROADCASTS, InetAddress.getLoopbackAddress())) {
            add(p, to(new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 4711)), false,
                    EventTransitions.ALL));
            value(p, 90f);
            DatagramPacket packet = new DatagramPacket(new byte[1500], 1500);
            network.setSoTimeout(2_000);
            network.receive(packet); // Who-Is
            await(p.client.deviceCommunicationControl(ServerLoopbackTest.DEVICE,
                    CommunicationState.INITIATION_DISABLED, null, null));
            network.setSoTimeout(3_500); // the question is repeated after two seconds
            assertThatThrownBy(() -> network.receive(packet)).isInstanceOf(java.net.SocketTimeoutException.class);
        }
    }
}
