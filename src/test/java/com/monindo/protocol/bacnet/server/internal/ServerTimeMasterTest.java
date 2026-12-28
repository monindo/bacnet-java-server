package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.TimeMaster;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The time master: what a second device on 127.0.0.1 receives, and the properties of the Device object. */
@Timeout(60)
class ServerTimeMasterTest {

    private static final DeviceIdentifier DEVICE = ServerLoopbackTest.DEVICE;
    private static final ObjectIdentifier SELF = DEVICE.objectIdentifier();
    private static final PropertyIdentifier LOCAL = PropertyIdentifier.TIME_SYNCHRONIZATION_RECIPIENTS;
    private static final PropertyIdentifier UTC = PropertyIdentifier.UTC_TIME_SYNCHRONIZATION_RECIPIENTS;
    private static final PropertyIdentifier INTERVAL = PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL;
    private static final PropertyIdentifier ALIGN = PropertyIdentifier.ALIGN_INTERVALS;
    private static final PropertyIdentifier OFFSET = PropertyIdentifier.INTERVAL_OFFSET;
    /** Summer time in Paris: 2 hours ahead of UTC. */
    private static final LocalDateTime START = LocalDateTime.of(2027, 7, 14, 10, 0, 40);
    private static final int FOLLOWER = 4712;

    private final TestClock clock = new TestClock("Europe/Paris", START);
    private final AtomicLong nanos = new AtomicLong();

    /** A device that receives the time. */
    private static final class Follower implements AutoCloseable {
        final BlockingQueue<TimeSynchronization> received = new LinkedBlockingQueue<>();
        final InetSocketAddress address;
        final BACnetServer server;

        Follower() throws Exception {
            address = new InetSocketAddress(InetAddress.getLoopbackAddress(), TestPorts.udp());
            server = BACnetServer.builder().device(FOLLOWER, "Follower").vendor(999, "bacnet-server tests")
                    .bindAddress(address.getAddress()).port(address.getPort())
                    .broadcastAddress(address.getAddress()).announceOnStart(false)
                    .iAmReply(BACnetServer.IAmReply.UNICAST).timeSyncListener(received::add).build();
            server.start();
        }

        Recipient recipient() {
            return ServerNotificationTest.address(address);
        }

        TimeSynchronization next() throws InterruptedException {
            TimeSynchronization t = received.poll(5, TimeUnit.SECONDS);
            assertThat(t).as("a time synchronization").isNotNull();
            return t;
        }

        void nothing() throws InterruptedException {
            assertThat(received.poll(300, TimeUnit.MILLISECONDS)).isNull();
        }

        @Override
        public void close() {
            server.close();
        }
    }

    private static Recipient device(int instance) {
        return new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, instance));
    }

    private static BACnetValue list(Recipient... recipients) {
        BACnetValue list = Datatypes.listOf(Recipient.TYPE).encode(List.of(recipients));
        return list instanceof BACnetValue.ValueList ? list : new BACnetValue.ValueList(List.of(list));
    }

    private static BACnetValue unsigned(long n) {
        return new BACnetValue.Unsigned(n);
    }

    private static BACnetError property(ErrorCode code) {
        return new BACnetError(ErrorClass.PROPERTY, code);
    }

    private LoopbackPair start(TimeMaster master, Consumer<BACnetServer.Builder> custom) throws Exception {
        return LoopbackPair.start(b -> {
            b.clock(clock).writePolicy(w -> true).listElementPolicy(c -> true).timeMaster(master);
            custom.accept(b);
        }, s -> ((DefaultBACnetServer) s).database().setNanoClock(nanos::get));
    }

    private LoopbackPair start(TimeMaster.Builder master) throws Exception {
        return start(master.build(), b -> { });
    }

    private static TimeSynchronizer times(LoopbackPair p) {
        return ((DefaultBACnetServer) p.server).times();
    }

    /** The clock and the elapsed time go on by {@code by}; then the periodic work runs. */
    private void pass(LoopbackPair p, Duration by) {
        clock.set(clock.instant().plus(by));
        nanos.addAndGet(by.toNanos());
        times(p).run();
    }

    /** A list with one element has no other form on the wire than the element: it is a list again here. */
    private static BACnetValue read(LoopbackPair p, PropertyIdentifier id) throws Exception {
        BACnetValue v = await(p.client.readProperty(DEVICE, SELF, id));
        return (id.equals(LOCAL) || id.equals(UTC)) && !(v instanceof BACnetValue.ValueList)
                ? new BACnetValue.ValueList(List.of(v)) : v;
    }

    private static void write(LoopbackPair p, PropertyIdentifier id, BACnetValue value) throws Exception {
        await(p.client.writeProperty(DEVICE, SELF, PropertyReference.of(id), value));
    }

    private static BACnetError refused(LoopbackPair p, PropertyIdentifier id, BACnetValue value) {
        return errorOf(p.client.writeProperty(DEVICE, SELF, PropertyReference.of(id), value));
    }

    private static List<DiagnosticEvent> undelivered(LoopbackPair p, int count) throws InterruptedException {
        return p.awaitEvents(e -> e.kind() == Kind.TIME_SYNCHRONIZATION_UNDELIVERED, count);
    }

    @Test
    @Requirement({"REQ-TS-002", "REQ-TS-003"})
    void theTwoListsGetLocalTimeAndUtcAtTheStartAndEachInterval() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder().interval(Duration.ofMinutes(2))
                .recipients(List.of(f.recipient())).utcRecipients(List.of(f.recipient())))) {
            TimeSynchronization local = f.next();
            assertThat(local.utc()).isFalse();
            assertThat(local.date()).isEqualTo(new BACnetValue.Date(2027, 7, 14, 3));
            assertThat(local.time()).isEqualTo(new BACnetValue.Time(10, 0, 40, 0));
            assertThat(local.peer()).isEqualTo(BACnetAddress.ip(p.server.localAddress()));
            TimeSynchronization utc = f.next();
            assertThat(utc.utc()).isTrue();
            assertThat(utc.time()).isEqualTo(new BACnetValue.Time(8, 0, 40, 0));
            pass(p, Duration.ofSeconds(119));
            f.nothing();
            pass(p, Duration.ofSeconds(1));
            assertThat(f.next().time()).isEqualTo(new BACnetValue.Time(10, 2, 40, 0));
            f.next();
            f.nothing();
            assertThat(p.server.statistics().timeSynchronizationsSent()).isEqualTo(4);
            assertThat(p.server.statistics().timeSynchronizationsFailed()).isZero();
        }
    }

    @Test
    @Requirement({"REQ-TS-002", "REQ-TS-003"})
    void aClientConfiguresTheTimeMasterOnTheWire() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder())) {
            assertThat(read(p, LOCAL)).isEqualTo(new BACnetValue.ValueList(List.of()));
            assertThat(read(p, UTC)).isEqualTo(new BACnetValue.ValueList(List.of()));
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(0));
            assertThat(read(p, ALIGN)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, OFFSET)).isEqualTo(unsigned(0));
            BACnetValue.ValueList names = (BACnetValue.ValueList) read(p, PropertyIdentifier.PROPERTY_LIST);
            for (PropertyIdentifier id : TimeMasterSettings.PROPERTIES) {
                assertThat(names.values()).contains(new BACnetValue.Enumerated(id.value()));
            }
            write(p, LOCAL, list(f.recipient()));
            await(p.client.addListElement(DEVICE, SELF, PropertyReference.of(UTC), list(f.recipient())));
            write(p, ALIGN, new BACnetValue.Bool(true));
            write(p, OFFSET, unsigned(61));
            write(p, INTERVAL, unsigned(60));
            assertThat(read(p, UTC)).isEqualTo(list(f.recipient()));
            times(p).run();
            f.nothing();
            pass(p, Duration.ofSeconds(19));
            f.nothing();
            pass(p, Duration.ofSeconds(1));
            assertThat(f.next().time()).as("one minute after the hour").isEqualTo(new BACnetValue.Time(10, 1, 0, 0));
            assertThat(f.next().utc()).isTrue();
            await(p.client.removeListElement(DEVICE, SELF, PropertyReference.of(UTC), list(f.recipient())));
            pass(p, Duration.ofMinutes(60));
            assertThat(f.next().utc()).isFalse();
            f.nothing();
            write(p, INTERVAL, unsigned(0));
            pass(p, Duration.ofDays(2));
            f.nothing();
        }
    }

    @Test
    @Requirement({"REQ-TS-002", "SEC-SRV-001", "SEC-SRV-002"})
    void wrongValuesAndRecipientsAreRefused() throws Exception {
        try (LoopbackPair p = start(TimeMaster.builder().recipients(List.of(TimeMaster.LOCAL_BROADCAST)).build(),
                b -> b.limits(ServerLimits.builder().maxRecipientsPerClass(2).build()))) {
            Recipient other = ServerNotificationTest.address(p.clientAddress);
            assertThat(refused(p, INTERVAL, new BACnetValue.Real(1f))).isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            assertThat(refused(p, ALIGN, unsigned(1))).isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            assertThat(refused(p, LOCAL, unsigned(1))).isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            assertThat(errorOf(p.client.writeProperty(DEVICE, SELF, PropertyReference.of(LOCAL, 1), list(other))))
                    .isEqualTo(property(ErrorCode.PROPERTY_IS_NOT_AN_ARRAY));
            for (Recipient r : List.of(device(ServerLoopbackTest.INSTANCE), ServerNotificationTest.address(
                    (InetSocketAddress) p.server.localAddress()), ServerNotificationTest.address(0, 224, 0, 0, 1, 1, 1),
                    new Recipient.OfDevice(ServerNotificationTest.AV), ServerNotificationTest.address(0xFFFF))) {
                assertThat(refused(p, LOCAL, list(r))).as(r.toString()).isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            }
            assertThat(refused(p, UTC, list(TimeMaster.LOCAL_BROADCAST))).as("a broadcast that the list does not have")
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            await(p.client.addListElement(DEVICE, SELF, PropertyReference.of(LOCAL), list(other)));
            assertThat(read(p, LOCAL)).as("next to the broadcast of the application")
                    .isEqualTo(list(TimeMaster.LOCAL_BROADCAST, other));
            assertThat(refused(p, LOCAL, list(other, device(1), device(2))))
                    .isEqualTo(new BACnetError(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY));
            assertThat(refused(p, PropertyIdentifier.LOCAL_TIME, new BACnetValue.Time(1, 0, 0, 0)))
                    .isEqualTo(property(ErrorCode.WRITE_ACCESS_DENIED));
        }
        try (LoopbackPair p = LoopbackPair.start(b -> b.timeMaster(TimeMaster.builder().build()), s -> { })) {
            BACnetError denied = new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(refused(p, INTERVAL, unsigned(1))).as("the default policy").isEqualTo(denied);
            assertThat(errorOf(p.client.addListElement(DEVICE, SELF, PropertyReference.of(LOCAL), list(device(1)))))
                    .isEqualTo(denied);
        }
        try (LoopbackPair p = LoopbackPair.start(b -> b.writePolicy(w -> true), s -> { })) {
            assertThat(errorOf(p.client.readProperty(DEVICE, SELF, INTERVAL))).as("no time master")
                    .isEqualTo(property(ErrorCode.UNKNOWN_PROPERTY));
            assertThat(refused(p, INTERVAL, unsigned(1))).isEqualTo(property(ErrorCode.UNKNOWN_PROPERTY));
            assertThatThrownBy(p.server::sendTimeSynchronization).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void aDeviceIsFoundWithWhoIsAndGetsTheTimeOfThatMoment() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder()
                .recipients(List.of(device(FOLLOWER), device(4_000_000))).build(),
                b -> b.broadcastPort(f.address.getPort()))) {
            f.nothing();
            p.server.sendTimeSynchronization();
            assertThat(f.next().utc()).isFalse();
            assertThat(times(p).pending()).as("the other device has no address").isEqualTo(1);
            nanos.addAndGet(TimeSynchronizer.WAIT_NANOS);
            times(p).run();
            assertThat(undelivered(p, 1)).singleElement().satisfies(e -> assertThat(e.detail())
                    .contains("time-synchronization to ", "4000000", "no address found"));
            p.server.sendTimeSynchronization();
            f.next();
            nanos.addAndGet(TimeSynchronizer.WAIT_NANOS);
            times(p).run();
            assertThat(p.server.statistics().timeSynchronizationsFailed()).isEqualTo(2);
            Thread.sleep(100);
            assertThat(undelivered(p, 1)).as("the same failure is reported once").hasSize(1);
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void aBroadcastReachesTheLocalNetwork() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder()
                .utcRecipients(List.of(TimeMaster.LOCAL_BROADCAST)).build(),
                b -> b.broadcastPort(f.address.getPort()))) {
            p.server.sendTimeSynchronization();
            assertThat(f.next().utc()).isTrue();
        }
    }

    @Test
    @Requirement({"REQ-TS-002", "REQ-DCC-002"})
    void disabledCommunicationHoldsTheTime() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder().recipients(List.of(f.recipient()))
                .interval(Duration.ofMinutes(1)).build(),
                b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()))) {
            f.next();
            await(p.client.deviceCommunicationControl(DEVICE, CommunicationState.INITIATION_DISABLED, null, null));
            pass(p, Duration.ofMinutes(1));
            f.nothing();
            assertThat(undelivered(p, 1)).singleElement()
                    .satisfies(e -> assertThat(e.detail()).contains("communication is disabled"));
            p.server.enableCommunication();
            times(p).run();
            f.nothing();
            pass(p, Duration.ofMinutes(1));
            f.next();
            p.server.close();
            p.server.sendTimeSynchronization();
            f.nothing();
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void theApplicationReadsAndChangesTheSettings() throws Exception {
        try (Follower f = new Follower(); LoopbackPair p = start(TimeMaster.builder())) {
            p.server.setProperty(SELF, LOCAL, list(TimeMaster.LOCAL_BROADCAST, f.recipient()));
            p.server.setProperty(SELF, INTERVAL, unsigned(1));
            assertThat(p.server.property(SELF, LOCAL)).isEqualTo(list(TimeMaster.LOCAL_BROADCAST, f.recipient()));
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(1));
            times(p).run();
            pass(p, Duration.ofMinutes(1));
            f.next();
            assertThatThrownBy(() -> p.server.setProperty(SELF, INTERVAL, new BACnetValue.Bool(true)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.setProperty(SELF, UTC, list(device(ServerLoopbackTest.INSTANCE))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void theStateStoreKeepsWhatAClientChanged() throws Exception {
        FaultStore store = new FaultStore();
        TimeMaster master = TimeMaster.builder().interval(Duration.ofMinutes(5)).build();
        Recipient r = ServerNotificationTest.address(0, 127, 0, 0, 1, 1, 2);
        try (LoopbackPair p = start(master, b -> b.stateStore(store))) {
            await(p.client.writePropertyMultiple(DEVICE, List.of(WriteAccessSpecification.of(SELF,
                    PropertyValue.of(PropertyReference.of(INTERVAL), unsigned(30)),
                    PropertyValue.of(PropertyReference.of(ALIGN), new BACnetValue.Bool(true))))));
            await(p.client.addListElement(DEVICE, SELF, PropertyReference.of(LOCAL), list(r)));
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(30));
            store.fail = true;
            assertThat(errorOf(p.client.writeProperty(DEVICE, SELF, PropertyReference.of(OFFSET), unsigned(9))).errorClass())
                    .isEqualTo(ErrorClass.DEVICE);
            assertThat(read(p, OFFSET)).as("a failed commit changes nothing").isEqualTo(unsigned(0));
            store.fail = false;
            p.server.setProperty(SELF, UTC, list(device(77)));
        }
        long revision;
        try (LoopbackPair p = start(master, b -> b.stateStore(store))) {
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(30));
            assertThat(read(p, ALIGN)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, LOCAL)).isEqualTo(list(r));
            assertThat(read(p, UTC)).as("a change of the application").isEqualTo(list(device(77)));
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            revision = ((BACnetValue.Unsigned) read(p, PropertyIdentifier.DATABASE_REVISION)).value();
        }
        // The function is off, then on again: its fields went, the revision stays.
        try (LoopbackPair p = LoopbackPair.start(b -> b.stateStore(store), s -> { })) {
            assertThat(read(p, PropertyIdentifier.DATABASE_REVISION)).isEqualTo(unsigned(revision));
        }
        try (LoopbackPair p = start(master, b -> b.stateStore(store))) {
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(5));
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void createdObjectsAndTheSettingsAreStoredTogether() throws Exception {
        FaultStore store = new FaultStore();
        TimeMaster master = TimeMaster.builder().build();
        Consumer<BACnetServer.Builder> options = b -> b.stateStore(store).objectManagementPolicy(o -> true);
        try (LoopbackPair p = start(master, options)) {
            write(p, INTERVAL, unsigned(30));
            await(p.client.createObject(DEVICE, ObjectType.ANALOG_VALUE, List.of()));
        }
        try (LoopbackPair p = start(master, options)) {
            assertThat(read(p, INTERVAL)).as("the revision of a new object keeps the settings").isEqualTo(unsigned(30));
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void theWriteHandlerDecidesAboutAWrite() throws Exception {
        List<RemoteWrite> asked = new CopyOnWriteArrayList<>();
        try (LoopbackPair p = start(TimeMaster.builder().build(), b -> b.writeHandler(w -> {
            asked.add(w);
            return CompletableFuture.completedFuture(w.value().equals(unsigned(7))
                    ? Optional.of(property(ErrorCode.VALUE_OUT_OF_RANGE)) : Optional.empty());
        }))) {
            assertThat(refused(p, INTERVAL, unsigned(7))).isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(0));
            write(p, INTERVAL, unsigned(8));
            assertThat(read(p, INTERVAL)).isEqualTo(unsigned(8));
            assertThat(asked).hasSize(2);
        }
    }

    @Test
    @Requirement("REQ-TS-002")
    void aVirtualDeviceSendsTheTimeThroughItsGateway() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (Follower f = new Follower(); VirtualNetwork network = VirtualNetwork.builder(200).build();
             BACnetNode gateway = BACnetNode.builder().bindAddress(loopback).broadcastAddress(loopback)
                     .port(TestPorts.udp()).broadcastPort(f.address.getPort()).networkNumber(100).routeTo(network)
                     .device(4300, "gateway").vendor(999, "bacnet-server tests").build();
             BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(4301, "virtual")
                     .vendor(999, "bacnet-server tests").build();
             BACnetServer first = BACnetServer.builder().node(gateway).build();
             BACnetServer server = BACnetServer.builder().node(node).clock(clock).timeMaster(TimeMaster.builder()
                     .recipients(List.of(device(FOLLOWER))).utcRecipients(List.of(ServerNotificationTest.address(100)))
                     .build()).build()) {
            first.start();
            server.start();
            server.sendTimeSynchronization();
            List<Boolean> utc = new ArrayList<>();
            utc.add(f.next().utc());
            utc.add(f.next().utc());
            assertThat(utc).as("one device found with Who-Is, and a broadcast on network 100")
                    .containsExactlyInAnyOrder(false, true);
        }
    }

    @Test
    void theSettingsAreChecked() {
        TimeMaster.Builder b = TimeMaster.builder();
        assertThatThrownBy(() -> b.interval(Duration.ofSeconds(90))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.interval(Duration.ofMinutes(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.alignIntervals(Duration.ofMinutes(0x1_0000_0000L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TimeMaster.builder().interval(Duration.ofMinutes(7)).alignIntervals(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class);
        TimeMaster t = TimeMaster.builder().interval(Duration.ofHours(6)).alignIntervals(Duration.ofMinutes(5)).build();
        assertThat(t.interval()).isEqualTo(Duration.ofHours(6));
        assertThat(t.alignedOffset()).contains(Duration.ofMinutes(5));
        assertThat(t.recipients()).isEmpty();
        assertThat(t.utcRecipients()).isEmpty();
        BACnetServer.Builder server = BACnetServer.builder().device(1, "d").vendor(999, "v")
                .bindAddress(InetAddress.getLoopbackAddress()).port(0);
        assertThatThrownBy(() -> server.timeMaster(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> server.timeMaster(TimeMaster.builder().recipients(List.of(device(1))).build()).build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("the server itself");
        assertThatThrownBy(() -> server.timeMaster(TimeMaster.builder().utcRecipients(List.of(device(2), device(3)))
                .build()).limits(ServerLimits.builder().maxRecipientsPerClass(1).build()).build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("more than 1");
    }
}
