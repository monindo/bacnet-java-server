package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.client.DiscoveredDevice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.PortPermission;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A client on network 100 and a gateway (device 4100) that routes to virtual network 2001 with three virtual devices,
 * over the loopback. Device 5001 permits writes from the loopback address; 5002 keeps the default (deny all) and
 * accepts DeviceCommunicationControl; 5003 permits writes from another address only.
 */
class VirtualGatewayTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final ObjectIdentifier AV1 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
    private static final DeviceIdentifier VD1 = DeviceIdentifier.of(5001);
    private static final DeviceIdentifier VD2 = DeviceIdentifier.of(5002);
    private static final DeviceIdentifier VD3 = DeviceIdentifier.of(5003);
    private static final DeviceIdentifier GATEWAY = DeviceIdentifier.of(4100);

    private VirtualNetwork network;
    private BACnetNode gatewayNode;
    private BACnetServer gateway;
    private final List<BACnetNode> nodes = new ArrayList<>();
    private final List<BACnetServer> servers = new ArrayList<>();
    private final List<RemoteWrite> writes = new CopyOnWriteArrayList<>();
    private BACnetNode clientNode;
    private BACnetClient client;

    @BeforeEach
    void setUp() throws Exception {
        int clientPort = TestPorts.udp();
        int gatewayPort = TestPorts.udp();
        network = VirtualNetwork.builder(2001).build();
        gatewayNode = BACnetNode.builder().bindAddress(LOOPBACK).port(gatewayPort).broadcastAddress(LOOPBACK)
                .broadcastPort(clientPort).networkNumber(100).routeTo(network)
                .device(4100, "gateway").vendor(999, "bacnet-server tests").build();
        gateway = BACnetServer.builder().node(gatewayNode).announceOnStart(false).build();
        gateway.start();
        virtualDevice(5001, WritePolicy.fromAddresses(List.of(LOOPBACK)), DeviceControlPolicy.denyAll(), 0);
        virtualDevice(5002, WritePolicy.denyAll(), DeviceControlPolicy.allowAll(), 0);
        virtualDevice(5003, WritePolicy.fromAddresses(List.of(InetAddress.getByName("192.0.2.7"))),
                DeviceControlPolicy.denyAll(), 300);
        clientNode = BACnetNode.builder().bindAddress(LOOPBACK).port(clientPort).broadcastAddress(LOOPBACK)
                .broadcastPort(gatewayPort).apduTimeout(Duration.ofMillis(800)).retries(1).build();
        client = BACnetClient.builder().node(clientNode).build();
        client.connect();
        InetSocketAddress at = gatewayNode.localAddress().orElseThrow();
        for (int i : new int[] {5001, 5002, 5003}) {
            client.registerDevice(DeviceIdentifier.of(i), BACnetAddress.remote(at, 2001,
                    new byte[] {(byte) (i >> 16), (byte) (i >> 8), (byte) i}));
        }
        client.registerDevice(GATEWAY, BACnetAddress.ip(at));
    }

    private void virtualDevice(int instance, WritePolicy writes, DeviceControlPolicy control, int extraObjects)
            throws Exception {
        BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(instance, "device " + instance)
                .vendor(999, "bacnet-server tests").build();
        BACnetServer server = BACnetServer.builder().node(node).writePolicy(writes).deviceControlPolicy(control)
                .writeListener(this.writes::add).announceOnStart(false).build();
        server.addObject(LocalObject.analogValue(1, "value of " + instance).presentValue((float) instance)
                .writable().build());
        for (int i = 0; i < extraObjects; i++) {
            server.addObject(LocalObject.analogValue(100 + i, "point " + i + " of device " + instance).build());
        }
        nodes.add(node);
        servers.add(server);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
        if (clientNode != null) {
            clientNode.close();
        }
        servers.forEach(BACnetServer::close);
        nodes.forEach(BACnetNode::close);
        if (gateway != null) {
            gateway.close();
        }
        if (gatewayNode != null) {
            gatewayNode.close();
        }
        network.close();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static ErrorCode errorOf(CompletionStage<?> stage) {
        try {
            stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BACnetErrorException b) {
                return b.error().errorCode();
            }
            throw new AssertionError("not a BACnet error", e.getCause());
        } catch (InterruptedException | TimeoutException e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("no error");
    }

    @Test
    @Requirement({"REQ-VDEV-002", "REQ-VDEV-004", "REQ-VDEV-005", "REQ-VDEV-007"})
    void aGlobalWhoIsFindsTheGatewayAndEveryVirtualDevice() throws Exception {
        List<DiscoveredDevice> found = await(client.discover(Duration.ofMillis(1500)));
        assertThat(found).extracting(d -> d.device().instance()).containsExactlyInAnyOrder(4100, 5001, 5002, 5003);
        DiscoveredDevice vd = found.stream().filter(d -> d.device().equals(VD2)).findFirst().orElseThrow();
        assertThat(vd.address().network()).isEqualTo(2001);
        assertThat(vd.address().mac()).containsExactly(0x00, 0x13, 0x8a);
        assertThat(vd.maxApduLength()).isEqualTo(1476);
        DiscoveredDevice gw = found.stream().filter(d -> d.device().equals(GATEWAY)).findFirst().orElseThrow();
        assertThat(gw.address().isRemote()).isFalse();
    }

    @Test
    @Requirement("REQ-VDEV-002")
    void aWhoIsForTheVirtualNetworkFindsItsDevicesOnly() throws Exception {
        List<DiscoveredDevice> found = await(client.discoverNetwork(2001, Duration.ofMillis(1500)));
        assertThat(found).extracting(d -> d.device().instance()).containsExactlyInAnyOrder(5001, 5002, 5003);
    }

    @Test
    @Requirement({"REQ-VDEV-001", "REQ-VDEV-003"})
    void eachVirtualDeviceAnswersForItself() throws Exception {
        for (DeviceIdentifier d : List.of(VD1, VD2, VD3)) {
            assertThat(await(client.readProperty(d, d.objectIdentifier(), PropertyIdentifier.OBJECT_NAME)))
                    .isEqualTo(BACnetValue.CharacterString.of("device " + d.instance()));
            assertThat(await(client.readProperty(d, AV1, PropertyIdentifier.PRESENT_VALUE)))
                    .isEqualTo(new BACnetValue.Real(d.instance()));
        }
    }

    @Test
    @Requirement("REQ-VDEV-007")
    void aLongAnswerIsSegmentedThroughTheRouter() throws Exception {
        List<ObjectIdentifier> objects = await(client.readObjectList(VD3));
        assertThat(objects).hasSize(1 + 1 + 1 + 300); // Device, Network Port, AV1 and the points
    }

    @Test
    @Requirement("REQ-VDEV-010")
    void aVirtualDevicesPeerFilterNamesTheRequesterThatItRefuses() throws Exception {
        LinkedBlockingQueue<DiagnosticEvent> events = new LinkedBlockingQueue<>();
        BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(5004, "filtered")
                .vendor(999, "bacnet-server tests").build();
        BACnetServer server = BACnetServer.builder().node(node).peerFilter(a -> !a.getAddress().isLoopbackAddress())
                .diagnosticListener(events::add).announceOnStart(false).build();
        nodes.add(node);
        servers.add(server);
        server.start();
        DeviceIdentifier vd4 = DeviceIdentifier.of(5004);
        client.registerDevice(vd4, BACnetAddress.remote(gatewayNode.localAddress().orElseThrow(), 2001,
                new byte[] {0x00, 0x13, (byte) 0x8c}));
        assertThatThrownBy(() -> await(client.readProperty(vd4, AV1, PropertyIdentifier.PRESENT_VALUE)))
                .isInstanceOf(ExecutionException.class);
        DiagnosticEvent e = events.poll(2, TimeUnit.SECONDS);
        while (e != null && e.kind() != DiagnosticEvent.Kind.PEER_REFUSED) {
            e = events.poll(2, TimeUnit.SECONDS);
        }
        assertThat(e).isNotNull();
        InetSocketAddress requester = clientNode.localAddress().orElseThrow();
        assertThat(e.detail()).isEqualTo("requester " + requester.getAddress().getHostAddress() + ":"
                + requester.getPort() + " not allowed by the peer filter");
        assertThat(e.peer().network()).isEqualTo(100);
    }

    @Test
    @Requirement({"REQ-VDEV-009", "REQ-VDEV-010"})
    void writesAreDeniedByDefaultAndDecidedOnTheOriginalRequester() throws Exception {
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        assertThat(errorOf(client.writeProperty(VD2, AV1, pv, new BACnetValue.Real(1f))))
                .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        assertThat(errorOf(client.writeProperty(VD3, AV1, pv, new BACnetValue.Real(1f))))
                .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        await(client.writeProperty(VD1, AV1, pv, new BACnetValue.Real(42f)));
        assertThat(await(client.readProperty(VD1, AV1, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(42f));
        RemoteWrite w = writes.stream().filter(x -> x.object().equals(AV1)).findFirst().orElseThrow();
        assertThat(w.peer().isRemote()).isTrue();
        assertThat(w.peer().network()).isEqualTo(100);
        assertThat(w.optionalRequester()).contains(clientNode.localAddress().orElseThrow());
    }

    @Test
    @Requirement("REQ-VDEV-008")
    void communicationControlActsOnTheAddressedDeviceOnly() throws Exception {
        await(client.deviceCommunicationControl(VD2, CommunicationState.DISABLED, Duration.ofMinutes(1), null));
        assertThatThrownBy(() -> await(client.readProperty(VD2, AV1, PropertyIdentifier.PRESENT_VALUE)))
                .isInstanceOf(ExecutionException.class);
        assertThat(await(client.readProperty(VD1, AV1, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(5001f));
        assertThat(await(client.readProperty(GATEWAY, GATEWAY.objectIdentifier(), PropertyIdentifier.OBJECT_NAME)))
                .isEqualTo(BACnetValue.CharacterString.of("gateway"));
    }

    @Test
    @Requirement("REQ-VDEV-001")
    void covNotificationsReachASubscriberOnTheRealNetwork() throws Exception {
        Collector got = new Collector();
        client.subscribeCov(VD1, AV1, CovOptions.defaults().confirmed(true)).subscribe(got);
        assertThat(got.next().object()).isEqualTo(AV1);
        servers.get(0).updatePresentValue(AV1, new BACnetValue.Real(7f));
        CovNotification n = got.next();
        assertThat(n.device()).isEqualTo(VD1);
        assertThat(servers.get(0).statistics().covNotificationsFailed()).isZero();
    }

    @Test
    @Requirement("REQ-VDEV-012")
    void theGatewayAndEachVirtualDeviceServeTheirNetworkPorts() throws Exception {
        ObjectIdentifier np1 = ObjectIdentifier.of(ObjectType.NETWORK_PORT, 1);
        ObjectIdentifier np2 = ObjectIdentifier.of(ObjectType.NETWORK_PORT, 2);
        assertThat(await(client.readProperty(GATEWAY, np1, PropertyIdentifier.NETWORK_TYPE)))
                .isEqualTo(new BACnetValue.Enumerated(5));
        assertThat(await(client.readProperty(GATEWAY, np1, PropertyIdentifier.NETWORK_NUMBER)))
                .isEqualTo(new BACnetValue.Unsigned(100));
        InetSocketAddress at = gatewayNode.localAddress().orElseThrow();
        assertThat(await(client.readProperty(GATEWAY, np1, PropertyIdentifier.BACNET_IP_UDP_PORT)))
                .isEqualTo(new BACnetValue.Unsigned(at.getPort()));
        assertThat(await(client.readProperty(GATEWAY, np2, PropertyIdentifier.NETWORK_TYPE)))
                .isEqualTo(new BACnetValue.Enumerated(7));
        assertThat(await(client.readProperty(GATEWAY, np2, PropertyIdentifier.NETWORK_NUMBER)))
                .isEqualTo(new BACnetValue.Unsigned(2001));
        assertThat(await(client.readProperty(GATEWAY, np1, PropertyIdentifier.ROUTING_TABLE)))
                .isEqualTo(new BACnetValue.ValueList(List.of()));
        assertThat(await(client.readProperty(VD1, np1, PropertyIdentifier.NETWORK_TYPE)))
                .isEqualTo(new BACnetValue.Enumerated(7));
        assertThat(await(client.readProperty(VD1, np1, PropertyIdentifier.MAC_ADDRESS)))
                .isEqualTo(new BACnetValue.OctetString(new byte[] {0x00, 0x13, (byte) 0x89}));
        assertThat(errorOf(client.writeProperty(GATEWAY, np1, PropertyReference.of(PropertyIdentifier.NETWORK_NUMBER),
                new BACnetValue.Unsigned(7)))).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
    }

    @Test
    @Requirement("REQ-VDEV-006")
    void aVirtualDeviceNeedsAMacOfItsOwn() {
        BACnetNode same = BACnetNode.builder().virtualNetwork(network, new byte[] {0x00, 0x13, (byte) 0x89})
                .device(5998, "same MAC").vendor(999, "t").build();
        try {
            BACnetServer s = BACnetServer.builder().node(same).build();
            assertThatThrownBy(s::start).isInstanceOf(BACnetTransportException.class);
            s.close();
        } finally {
            same.close();
        }
    }

    @Test
    void aVirtualDeviceRefusesAStateStore() {
        BACnetNode node = BACnetNode.builder().virtualNetwork(network).device(5999, "x").vendor(999, "t").build();
        try {
            assertThatThrownBy(() -> BACnetServer.builder().node(node).stateStore(new FaultStore()).build())
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            node.close();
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

    /** A virtual device has one recipient, the gateway, which passes its alarms on to the network of the client. */
    @Test
    void aForwarderOnTheGatewayPassesOnTheAlarmsOfTheVirtualDevices() throws Exception {
        ObjectIdentifier forwarder = ObjectIdentifier.of(ObjectType.NOTIFICATION_FORWARDER, 1);
        var received = ServerNotificationTest.listen(client);
        gateway.addObject(LocalObject.notificationForwarder(1, "Forwarder").recipients(List.of(
                ServerNotificationTest.to(ServerNotificationTest.address(clientNode.localAddress().orElseThrow()), false,
                        EventTransitions.ALL))).build());
        BACnetServer device = servers.getFirst();
        device.addObject(LocalObject.notificationClass(7, "Alarms").recipients(List.of(ServerNotificationTest.to(
                new Recipient.OfDevice(GATEWAY.objectIdentifier()), true,
                EventTransitions.ALL))).build());
        device.addObject(LocalObject.analogValue(40, "Supply temperature").presentValue(50f)
                .eventReporting(LocalObject.EventReporting.alarm(7,
                        EventType.OUT_OF_RANGE, 1))
                .outOfRange(new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0)).build());
        ObjectIdentifier point = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 40);

        device.updatePresentValue(point, new BACnetValue.Real(90f));
        var alarm = received.poll(8, TimeUnit.SECONDS);
        assertThat(alarm).isNotNull();
        assertThat(alarm.initiatingDevice()).isEqualTo(VD1);
        assertThat(alarm.confirmed()).isFalse();

        // Port 1 is the network of the client, port 2 the virtual network.
        BACnetValue ports = client.readProperty(GATEWAY, forwarder,
                PropertyIdentifier.PORT_FILTER).toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        assertThat(Datatypes.listOf(
                PortPermission.TYPE).decode(ports)).containsExactly(
                new PortPermission(1, true),
                new PortPermission(2, true));
        ((DefaultBACnetServer) gateway).database().write(forwarder, PropertyReference.of(
                PropertyIdentifier.PORT_FILTER, 2),
                PortPermission.TYPE.encode(
                        new PortPermission(2, false)), -1);
        device.updatePresentValue(point, new BACnetValue.Real(50f));
        assertThat(received.poll(1, TimeUnit.SECONDS)).as("the port is closed").isNull();
    }
}
