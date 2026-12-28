package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.client.DiscoveredDevice;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two applications, each with a client and a server on one node: every exchange between them goes through one UDP
 * port on each side.
 */
class SharedNodeTest {

    private static final ObjectIdentifier AV1 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);

    private Application a;
    private Application b;

    /** One node with both roles. */
    private static final class Application {
        final DeviceIdentifier device;
        final BACnetNode node;
        final BACnetServer server;
        final BACnetClient client;

        Application(int instance, int port, int otherPort) throws Exception {
            device = DeviceIdentifier.of(instance);
            node = BACnetNode.builder()
                    .bindAddress(InetAddress.getLoopbackAddress())
                    .port(port)
                    .broadcastAddress(InetAddress.getLoopbackAddress())
                    .broadcastPort(otherPort)
                    .device(instance, "application " + instance)
                    .vendor(999, "bacnet-server tests")
                    .apduTimeout(Duration.ofMillis(500))
                    .retries(1)
                    .build();
            server = BACnetServer.builder().node(node)
                    .deviceControlPolicy(DeviceControlPolicy.allowAll())
                    .announceOnStart(false)
                    .build();
            server.addObject(LocalObject.analogValue(1, "value of " + instance).presentValue((float) instance).build());
            client = BACnetClient.builder().node(node).build();
        }

        void start() throws Exception {
            server.start();
            client.connect();
        }

        BACnetValue read(Application other) throws Exception {
            return await(client.readProperty(other.device, AV1, PropertyIdentifier.PRESENT_VALUE));
        }

        void close() {
            client.close();
            server.close();
            node.close();
        }
    }

    @BeforeEach
    void startBoth() throws Exception {
        int portA = TestPorts.udp();
        int portB = TestPorts.udp();
        a = new Application(1001, portA, portB);
        b = new Application(1002, portB, portA);
        a.start();
        b.start();
        a.client.registerDevice(b.device, BACnetAddress.ip(b.node.localAddress().orElseThrow()));
        b.client.registerDevice(a.device, BACnetAddress.ip(a.node.localAddress().orElseThrow()));
    }

    @AfterEach
    void closeBoth() {
        a.close();
        b.close();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    @Requirement("REQ-NODE-001")
    void clientAndServerUseTheOnePortOfTheNode() {
        InetSocketAddress bound = a.node.localAddress().orElseThrow();
        assertThat(a.server.localAddress()).isEqualTo(bound);
        assertThat(a.node.device()).contains(a.device);
    }

    @Test
    @Requirement("REQ-NODE-001")
    void bothSidesPollServeDiscoverAndSubscribe() throws Exception {
        assertThat(a.read(b)).isEqualTo(new BACnetValue.Real(1002f));
        assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f));

        List<DiscoveredDevice> found = await(a.client.discover(Duration.ofMillis(500)));
        assertThat(found).extracting(DiscoveredDevice::device).containsExactly(b.device);

        // Confirmed notifications from B's server share B's transactions with B's own requests to A.
        Collector onA = new Collector();
        a.client.subscribeCov(b.device, AV1, CovOptions.defaults().confirmed(true)).subscribe(onA);
        Collector onB = new Collector();
        b.client.subscribeCov(a.device, AV1, CovOptions.defaults()).subscribe(onB);
        assertThat(onA.next().confirmed()).isTrue();
        assertThat(onB.next().confirmed()).isFalse();

        for (int i = 0; i < 5; i++) {
            b.server.updatePresentValue(AV1, new BACnetValue.Real(i));
            assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f));
            assertThat(onA.next().object()).isEqualTo(AV1);
        }
        a.server.updatePresentValue(AV1, new BACnetValue.Real(7f));
        assertThat(onB.next().object()).isEqualTo(AV1);
        assertThat(b.server.statistics().covNotificationsFailed()).isZero();
    }

    @Test
    void theDeviceAlsoProcessesWhatItsClientProcesses() throws Exception {
        BACnetValue value = await(b.client.readProperty(a.device, a.device.objectIdentifier(),
                PropertyIdentifier.PROTOCOL_SERVICES_SUPPORTED));
        BACnetValue.BitString services = (BACnetValue.BitString) value;
        assertThat(services.get(12)).isTrue(); // read-property
        assertThat(services.get(26)).isTrue(); // i-am
        assertThat(services.get(2)).isTrue(); // unconfirmed cov notification, from the client
    }

    @Test
    @Requirement("REQ-NODE-003")
    void communicationControlAlsoStopsTheClient() throws Exception {
        await(b.client.deviceCommunicationControl(a.device, CommunicationState.INITIATION_DISABLED));
        assertThat(a.node.communicationState()).isEqualTo(CommunicationState.INITIATION_DISABLED);
        assertThatThrownBy(() -> a.read(b)).hasMessageContaining("DeviceCommunicationControl");
        assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f)); // still serves

        await(b.client.deviceCommunicationControl(a.device, CommunicationState.ENABLED));
        assertThat(a.read(b)).isEqualTo(new BACnetValue.Real(1002f));
    }

    @Test
    @Requirement("REQ-NODE-001")
    void closingOneRoleLeavesTheOtherWorking() throws Exception {
        a.client.close();
        assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f));
        assertThat(a.node.isRunning()).isTrue();

        b.server.close();
        assertThat(b.node.isRunning()).isTrue();
        assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f));
    }

    @Test
    void aNodeHasOneServerAndOneClient() throws Exception {
        BACnetServer second = BACnetServer.builder().node(a.node).build();
        assertThatThrownBy(second::start).isInstanceOf(IllegalStateException.class);
        BACnetClient another = BACnetClient.builder().node(a.node).build();
        assertThatThrownBy(another::connect).isInstanceOf(IllegalStateException.class);
        second.close();
        another.close();
        assertThat(b.read(a)).isEqualTo(new BACnetValue.Real(1001f));
    }

    @Test
    void theBuildersRefuseWhatTheNodeProvides() throws Exception {
        assertThatThrownBy(() -> BACnetServer.builder().node(a.node).port(47808).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("port");
        assertThatThrownBy(() -> BACnetClient.builder().node(a.node).retries(1).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retries");
        try (BACnetNode anonymous = BACnetNode.builder().bindAddress(InetAddress.getLoopbackAddress()).port(0)
                .build()) {
            assertThatThrownBy(() -> BACnetServer.builder().node(anonymous).build())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("device");
        }
    }

    private static final class Collector implements Flow.Subscriber<CovNotification> {
        private final LinkedBlockingQueue<CovNotification> received = new LinkedBlockingQueue<>();

        @Override
        public void onSubscribe(Flow.Subscription s) {
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(CovNotification item) {
            received.add(item);
        }

        @Override
        public void onError(Throwable t) {
        }

        @Override
        public void onComplete() {
        }

        CovNotification next() throws InterruptedException {
            CovNotification n = received.poll(5, TimeUnit.SECONDS);
            assertThat(n).as("COV notification").isNotNull();
            return n;
        }
    }

    /** The server answers a notification and logs it; the client of the same node gets it too, once. */
    @Test
    void theEventsOfAnotherDeviceReachBothRoles() throws Exception {
        ObjectIdentifier log = ObjectIdentifier.of(
                ObjectType.EVENT_LOG, 1);
        ObjectIdentifier point = ObjectIdentifier.of(
                ObjectType.ANALOG_VALUE, 40);
        a.server.addObject(LocalObject.eventLog(1, "Events").build());
        var received = ServerNotificationTest.listen(a.client);
        b.server.addObject(LocalObject.notificationClass(7, "Alarms")
                .recipients(List.of(ServerNotificationTest.to(ServerNotificationTest.address(
                        a.node.localAddress().orElseThrow()), true,
                        EventTransitions.ALL))).build());
        b.server.addObject(LocalObject.analogValue(40, "Pressure").presentValue(50f)
                .eventReporting(LocalObject.EventReporting.alarm(7,
                        EventType.OUT_OF_RANGE, 1))
                .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0))
                .build());
        b.server.updatePresentValue(point, new BACnetValue.Real(90f));
        assertThat(ServerNotificationTest.next(received).eventObject()).isEqualTo(point);
        ServerNotificationTest.none(received);
        assertThat(LoopbackPair.await(b.client.readProperty(a.device, log,
                PropertyIdentifier.TOTAL_RECORD_COUNT)))
                .isEqualTo(new BACnetValue.Unsigned(1));
        assertThat(b.server.statistics().eventNotificationsFailed()).isZero();
    }
}
