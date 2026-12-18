package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.type.WriteGroupLayout;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetRejectException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.ListElementPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteRequest;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.AuditNotificationRequest;
import com.monindo.protocol.bacnet.type.AccessToken;
import com.monindo.protocol.bacnet.type.AuthTokenRequest;
import com.monindo.protocol.bacnet.type.AuthorizationConstraint;
import com.monindo.protocol.bacnet.type.DateTime;
import com.monindo.protocol.bacnet.type.AuthRequest;
import com.monindo.protocol.bacnet.type.AuthResponse;
import com.monindo.protocol.bacnet.type.COVReference;
import com.monindo.protocol.bacnet.type.COVSubscriptionSpecification;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.ChannelValue;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.GroupChannelValue;
import com.monindo.protocol.bacnet.type.LifeSafetyOperationRequest;
import com.monindo.protocol.bacnet.type.PrivateTransfer;
import com.monindo.protocol.bacnet.type.TextMessage;
import com.monindo.protocol.bacnet.type.WhoAmIRequest;
import com.monindo.protocol.bacnet.type.WriteGroupRequest;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The list element, message, life safety, write group, audit and multiple COV services, client against server. */
@Timeout(30)
class ServerServicesTest {

    private static final ObjectIdentifier LISTS = ObjectIdentifier.of(ObjectType.of(200), 90);
    private static final PropertyIdentifier NUMBERS = PropertyIdentifier.of(1000);
    private static final PropertyReference NUMBER_LIST = PropertyReference.of(NUMBERS);
    private static final PropertyReference DATES = PropertyReference.of(PropertyIdentifier.DATE_LIST);
    private static final PropertyReference PRESENT = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);

    private static BACnetValue numbers(long... values) {
        return new BACnetValue.ValueList(java.util.Arrays.stream(values)
                .<BACnetValue>mapToObj(BACnetValue.Unsigned::new).toList());
    }

    private static BACnetValue dates(BACnetValue.Date... days) {
        return Datatypes.listOf(CalendarEntry.TYPE).encode(java.util.Arrays.stream(days)
                .<CalendarEntry>map(CalendarEntry.OfDate::new).toList());
    }

    private static void addListObject(com.monindo.protocol.bacnet.server.BACnetServer server) {
        server.addObject(LocalObject.proprietary(ObjectType.of(200), 90, "lists")
                .writableProperty(NUMBERS, numbers(1))
                // a list is declared as a ValueList, also with a single element
                .writableProperty(PropertyIdentifier.DATE_LIST,
                        new BACnetValue.ValueList(List.of(dates(new BACnetValue.Date(2026, 1, 1, 4)))))
                .build());
    }

    private static AuthRequest tokenRequest() {
        return new AuthRequest.OfTokenRequest(new AuthTokenRequest(1, List.of(2L), Optional.empty()));
    }

    private static AuthResponse token() {
        return new AuthResponse.OfTokenResponse(new AccessToken(1,
                new DateTime(new BACnetValue.Date(2026, 12, 13, 7), new BACnetValue.Time(12, 0, 0, 0)), List.of(2L),
                Optional.empty(), Optional.empty(), 3, new AuthorizationConstraint(0, 0), Optional.empty(), 4,
                new BACnetValue.OctetString(new byte[] {1})));
    }

    @Test
    @Requirement("REQ-SVC-001")
    void listElementsAreAddedAndRemovedOnlyWhenThePolicyPermits() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> b.writePolicy(WritePolicy.allowAll()),
                ServerServicesTest::addListObject)) {
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST, numbers(2)))
                    .errorCode()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
        try (LoopbackPair p = LoopbackPair.start(b -> b.listElementPolicy(ListElementPolicy.allowAll())
                .limits(ServerLimits.builder().maxListElements(3).build()), ServerServicesTest::addListObject)) {
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST, numbers(2, 1, 3)));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST)))
                    .isEqualTo(numbers(1, 2, 3));
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST, numbers(4)))
                    .errorCode()).isEqualTo(ErrorCode.NO_SPACE_TO_ADD_LIST_ELEMENT);
            await(p.client.removeListElement(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST, numbers(1, 3)));
            assertThat(errorOf(p.client.removeListElement(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST,
                    numbers(2, 9))).errorCode()).isEqualTo(ErrorCode.LIST_ELEMENT_NOT_FOUND);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, LISTS, NUMBER_LIST,
                    Datatypes.listOf(Datatypes.UNSIGNED)))).containsExactly(2L);
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AI1, PRESENT,
                    numbers(2)))
                    .errorCode()).isEqualTo(ErrorCode.PROPERTY_IS_NOT_A_LIST);
            BACnetValue.Date second = new BACnetValue.Date(2026, 2, 2, 1);
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, LISTS, DATES, dates(second)));
            await(p.client.removeListElement(ServerLoopbackTest.DEVICE, LISTS, DATES,
                    dates(new BACnetValue.Date(2026, 1, 1, 4))));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, LISTS, DATES,
                    Datatypes.listOf(CalendarEntry.TYPE)))).containsExactly(new CalendarEntry.OfDate(second));
        }
    }

    private static TextMessage text(String message) {
        return new TextMessage(ObjectIdentifier.of(ObjectType.DEVICE, 1), Optional.empty(), 0,
                BACnetValue.CharacterString.of(message));
    }

    @Test
    @Requirement("REQ-SVC-002")
    void withoutAHandlerTheServiceIsNotExecuted() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> { })) {
            assertThatThrownBy(() -> await(p.client.textMessage(ServerLoopbackTest.DEVICE, text("hello"))))
                    .isInstanceOf(BACnetRejectException.class);
            assertThatThrownBy(() -> await(p.client.privateTransfer(ServerLoopbackTest.DEVICE,
                    new PrivateTransfer(999, 1, Optional.empty())))).isInstanceOf(BACnetRejectException.class);
        }
    }

    @Test
    @Requirement({"REQ-SVC-003", "REQ-SVC-004", "REQ-SVC-007"})
    void theApplicationHandlesMessagesLifeSafetyAndAudit() throws Exception {
        BlockingQueue<RemoteRequest<?>> seen = new LinkedBlockingQueue<>();
        try (LoopbackPair p = LoopbackPair.start(b -> b
                .privateTransferHandler(r -> r.request().serviceNumber() == 1
                        ? Optional.of(new PrivateTransfer(999, 1, Optional.of(new BACnetValue.Unsigned(42))))
                        : Optional.empty())
                .textMessageHandler(r -> seen.add(r) && !r.request().message().text().equals("no"))
                .lifeSafetyHandler(seen::add)
                .auditNotificationHandler(seen::add)
                .authRequestHandler(r -> Optional.of(token())), s -> { })) {
            assertThat(await(p.client.privateTransfer(ServerLoopbackTest.DEVICE,
                    new PrivateTransfer(999, 1, Optional.empty()))).parameters())
                    .contains(new BACnetValue.Unsigned(42));
            assertThat(errorOf(p.client.privateTransfer(ServerLoopbackTest.DEVICE,
                    new PrivateTransfer(999, 2, Optional.empty()))).errorCode())
                    .isEqualTo(ErrorCode.SERVICE_REQUEST_DENIED);
            await(p.client.textMessage(ServerLoopbackTest.DEVICE, text("hello")));
            assertThat(seen.poll(3, TimeUnit.SECONDS).request()).isEqualTo(text("hello"));
            assertThat(errorOf(p.client.textMessage(ServerLoopbackTest.DEVICE, text("no"))).errorCode())
                    .isEqualTo(ErrorCode.SERVICE_REQUEST_DENIED);
            seen.clear();
            await(p.client.lifeSafetyOperation(ServerLoopbackTest.DEVICE, new LifeSafetyOperationRequest(1,
                    BACnetValue.CharacterString.of("operator"), 1, Optional.empty())));
            assertThat(errorOf(p.client.lifeSafetyOperation(ServerLoopbackTest.DEVICE, new LifeSafetyOperationRequest(
                    1, BACnetValue.CharacterString.of("operator"), 1,
                    Optional.of(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 999))))).errorCode())
                    .isEqualTo(ErrorCode.UNKNOWN_OBJECT);
            await(p.client.auditNotification(ServerLoopbackTest.DEVICE, new AuditNotificationRequest(List.of())));
            assertThat(await(p.client.authRequest(ServerLoopbackTest.DEVICE, tokenRequest())))
                    .isEqualTo(token());
            seen.clear();
            await(p.client.sendTextMessage(ServerLoopbackTest.DEVICE, text("unconfirmed")));
            RemoteRequest<?> unconfirmed = seen.poll(3, TimeUnit.SECONDS);
            assertThat(unconfirmed.confirmed()).isFalse();
            assertThat(unconfirmed.request()).isEqualTo(text("unconfirmed"));
        }
    }

    @Test
    @Requirement({"REQ-SVC-005", "REQ-SVC-008"})
    void writeGroupAndYouAreReachTheApplication() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        try (LoopbackPair p = LoopbackPair.start(b -> b.writeGroupListener(r -> seen.add(r.request()))
                .youAreListener(r -> seen.add(r.request())).modelName("unit"), s -> { })) {
            WriteGroupRequest group = new WriteGroupRequest(1, 8,
                    List.of(new GroupChannelValue(2, new ChannelValue.OfReal(1.5f), Optional.empty())),
                    Optional.of(true));
            await(p.client.writeGroup(ServerLoopbackTest.DEVICE, group));
            assertThat(seen.poll(3, TimeUnit.SECONDS)).isEqualTo(group);
            YouAreRequest other = new YouAreRequest(999, BACnetValue.CharacterString.of("other model"),
                    BACnetValue.CharacterString.of("S1"), Optional.empty(), Optional.empty());
            YouAreRequest mine = new YouAreRequest(999, BACnetValue.CharacterString.of("unit"),
                    BACnetValue.CharacterString.of("S1"),
                    Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 77)), Optional.empty());
            await(p.client.broadcastYouAre(other)); // another model: not reported
            await(p.client.broadcastYouAre(mine));
            assertThat(seen.poll(3, TimeUnit.SECONDS)).isEqualTo(mine);
        }
    }

    @Test
    @Requirement("REQ-SVC-011")
    void otherWriteGroupLayoutsAreRefusedUnlessTheApplicationAcceptsThem() throws Exception {
        WriteGroupRequest group = new WriteGroupRequest(1, 8,
                List.of(new GroupChannelValue(2, new ChannelValue.OfReal(1.5f), Optional.of(9L))), Optional.empty());
        for (boolean accept : new boolean[] {false, true}) {
            BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
            try (LoopbackPair p = LoopbackPair.start(b -> b.writeGroupListener(r -> seen.add(r.request()))
                    .acceptNonStandardWriteGroup(accept), s -> { })) {
                for (WriteGroupLayout layout : List.of(WriteGroupLayout.PRIORITY_FIRST_TAGGED_VALUE,
                        WriteGroupLayout.PRIORITY_FIRST_UNTAGGED_VALUE)) {
                    await(p.client.writeGroup(ServerLoopbackTest.DEVICE, group, layout));
                    if (accept) {
                        assertThat(seen.poll(3, TimeUnit.SECONDS)).isEqualTo(group);
                    }
                }
                // the standard layout always arrives, and shows that the others were handled before it
                await(p.client.writeGroup(ServerLoopbackTest.DEVICE, group));
                assertThat(seen.poll(3, TimeUnit.SECONDS)).isEqualTo(group);
                assertThat(seen).isEmpty();
                Predicate<DiagnosticEvent> nonStandard = e -> e.kind() == DiagnosticEvent.Kind.NON_STANDARD_ENCODING;
                Predicate<DiagnosticEvent> refused = e -> e.kind() == DiagnosticEvent.Kind.MALFORMED_DATAGRAM
                        && e.detail().contains("acceptNonStandardWriteGroup");
                // wait for the two expected events; the events keep their order, so an unexpected one came before them
                assertThat(p.awaitEvents(accept ? nonStandard : refused, 2)).hasSize(2);
                assertThat(p.events).filteredOn(accept ? refused : nonStandard).isEmpty();
            }
        }
    }

    private static final class Collector implements Flow.Subscriber<CovNotification> {
        final BlockingQueue<CovNotification> items = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(CovNotification item) {
            items.add(item);
        }

        @Override
        public void onError(Throwable t) {
            errors.add(t);
        }

        @Override
        public void onComplete() {
        }
    }

    private static COVSubscriptionSpecification monitor(ObjectIdentifier object) {
        return new COVSubscriptionSpecification(object, List.of(new COVReference(PRESENT, Optional.empty(), true)));
    }

    @Test
    @Requirement("REQ-SVC-006")
    void severalPropertiesAreSubscribedAtOnceOrNotAtAll() throws Exception {
        for (boolean confirmed : new boolean[] {false, true}) {
            try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> { })) {
                Collector c = new Collector();
                p.client.subscribeCovMultiple(ServerLoopbackTest.DEVICE,
                        List.of(monitor(ServerLoopbackTest.AI1), monitor(ServerLoopbackTest.AV1)),
                        CovOptions.defaults().confirmed(confirmed).lifetime(Duration.ofSeconds(60))).subscribe(c);
                assertThat(List.of(c.items.poll(3, TimeUnit.SECONDS).object(),
                        c.items.poll(3, TimeUnit.SECONDS).object()))
                        .containsExactly(ServerLoopbackTest.AI1, ServerLoopbackTest.AV1);
                p.server.updatePresentValue(ServerLoopbackTest.AI1, new BACnetValue.Real(99f));
                CovNotification changed = c.items.poll(3, TimeUnit.SECONDS);
                assertThat(changed.object()).isEqualTo(ServerLoopbackTest.AI1);
                assertThat(changed.values().get(0).value()).isEqualTo(new BACnetValue.Real(99f));
                assertThat(changed.confirmed()).isEqualTo(confirmed);
                c.subscription.cancel();
                Thread.sleep(200);
                p.server.updatePresentValue(ServerLoopbackTest.AI1, new BACnetValue.Real(1f));
                assertThat(c.items.poll(300, TimeUnit.MILLISECONDS)).isNull();

                Collector refused = new Collector();
                p.client.subscribeCovMultiple(ServerLoopbackTest.DEVICE,
                        List.of(monitor(ServerLoopbackTest.AI1),
                                monitor(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 999))),
                        CovOptions.defaults()).subscribe(refused);
                assertThat(refused.errors.poll(3, TimeUnit.SECONDS)).isNotNull();
                assertThat(refused.items.poll(300, TimeUnit.MILLISECONDS)).isNull();
            }
        }
    }

    @Test
    @Requirement("REQ-SVC-008")
    void whoAmIIsBroadcastWithVendorModelAndSerialNumber() throws Exception {
        try (DatagramSocket network = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                LoopbackPair p = LoopbackPair.start(b -> b.vendor(999, "v").modelName("model")
                        .broadcastPort(network.getLocalPort()), s -> { })) {
            network.setSoTimeout(5_000);
            p.server.sendWhoAmI("SN-1");
            DatagramPacket packet = new DatagramPacket(new byte[1500], 1500);
            network.receive(packet);
            byte[] apdu = java.util.Arrays.copyOfRange(packet.getData(), 6, packet.getLength());
            assertThat(java.util.Arrays.copyOf(apdu, 2)).containsExactly(0x10, 13);
            assertThat(ServiceCodec.decode(WhoAmIRequest.TYPE, java.util.Arrays.copyOfRange(apdu, 2, apdu.length),
                    DecodeLimits.DEFAULT)).isEqualTo(new WhoAmIRequest(999,
                    BACnetValue.CharacterString.of("model"), BACnetValue.CharacterString.of("SN-1")));
        }
    }

    private static final WhoAmIRequest NEWCOMER = new WhoAmIRequest(999, BACnetValue.CharacterString.of("unit"),
            BACnetValue.CharacterString.of("S1"));

    private static void sendWhoAmI(DatagramSocket from, LoopbackPair p, byte[] params) throws Exception {
        byte[] frame = Frames.unicast(BACnetAddress.ip(p.server.localAddress()), false,
                new Apdu.UnconfirmedRequest(ServiceChoice.WHO_AM_I, params));
        from.send(new DatagramPacket(frame, frame.length, p.server.localAddress()));
    }

    private static boolean executesWhoAmI(LoopbackPair p) throws Exception {
        BACnetValue bits = await(p.client.readProperty(ServerLoopbackTest.DEVICE,
                ObjectIdentifier.of(ObjectType.DEVICE, ServerLoopbackTest.INSTANCE),
                PropertyReference.of(PropertyIdentifier.PROTOCOL_SERVICES_SUPPORTED)));
        return ((BACnetValue.BitString) bits).get(47);
    }

    @Test
    @Requirement("REQ-SVC-008")
    void whoAmIReachesTheListenerAndIsDeclared() throws Exception {
        BlockingQueue<RemoteRequest<WhoAmIRequest>> seen = new LinkedBlockingQueue<>();
        byte[] params = ServiceCodec.encode(WhoAmIRequest.TYPE, NEWCOMER, 100);
        try (DatagramSocket device = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                LoopbackPair p = LoopbackPair.start(b -> b.whoAmIListener(seen::add), s -> { })) {
            sendWhoAmI(device, p, params);
            RemoteRequest<WhoAmIRequest> request = seen.poll(3, TimeUnit.SECONDS);
            assertThat(request.request()).isEqualTo(NEWCOMER);
            assertThat(request.confirmed()).isFalse();
            assertThat(executesWhoAmI(p)).isTrue();
            sendWhoAmI(device, p, new byte[] {0x22, 0x03});
            p.awaitEvent(DiagnosticEvent.Kind.MALFORMED_DATAGRAM);
            assertThat(seen).isEmpty();
        }
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> { })) {
            assertThat(executesWhoAmI(p)).isFalse();
        }
    }

    @Test
    @Requirement({"REQ-SVC-008", "SEC-SRV-004"})
    void aFloodOfWhoAmIIsDropped() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        byte[] params = ServiceCodec.encode(WhoAmIRequest.TYPE, NEWCOMER, 100);
        try (DatagramSocket device = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                LoopbackPair p = LoopbackPair.start(b -> b.whoAmIListener(seen::add)
                        .limits(ServerLimits.builder().maxRequestsPerSecond(3).build()), s -> { })) {
            for (int i = 0; i < 20; i++) {
                sendWhoAmI(device, p, params);
            }
            p.awaitEvent(DiagnosticEvent.Kind.RATE_LIMITED);
            Thread.sleep(200);
            assertThat(seen.size()).isBetween(1, 5);
        }
    }

    @Test
    @Requirement("REQ-SVC-008")
    void youAreIsBroadcastUnlessInitiationIsDisabled() throws Exception {
        YouAreRequest assignment = new YouAreRequest(999, BACnetValue.CharacterString.of("unit"),
                BACnetValue.CharacterString.of("S1"),
                Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 77)), Optional.empty());
        try (DatagramSocket network = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                LoopbackPair p = LoopbackPair.start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll())
                        .broadcastPort(network.getLocalPort()), s -> { })) {
            network.setSoTimeout(5_000);
            await(p.server.broadcastYouAre(assignment));
            DatagramPacket packet = new DatagramPacket(new byte[1500], 1500);
            network.receive(packet);
            byte[] apdu = java.util.Arrays.copyOfRange(packet.getData(), 6, packet.getLength());
            assertThat(java.util.Arrays.copyOf(apdu, 2)).containsExactly(0x10, ServiceChoice.YOU_ARE);
            assertThat(ServiceCodec.decode(YouAreRequest.TYPE, java.util.Arrays.copyOfRange(apdu, 2, apdu.length),
                    DecodeLimits.DEFAULT)).isEqualTo(assignment);

            await(p.client.deviceCommunicationControl(ServerLoopbackTest.DEVICE,
                    CommunicationState.INITIATION_DISABLED));
            await(p.server.broadcastYouAre(assignment));
            network.setSoTimeout(300);
            assertThatThrownBy(() -> network.receive(new DatagramPacket(new byte[1500], 1500)))
                    .isInstanceOf(SocketTimeoutException.class);
        }
    }
}

