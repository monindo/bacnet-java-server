package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.DiscoveredDevice;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ScHub;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The server as a BACnet/SC node with its own hub function, served to the library's client over BACnet/SC. */
@Timeout(60)
class ServerSecureConnectTest {

    private static final TestPki PKI = TestPki.shared();
    private BACnetServer server;
    private BACnetClient client;
    private final List<AutoCloseable> extras = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (int i = extras.size() - 1; i >= 0; i--) {
            try {
                extras.get(i).close();
            } catch (Exception e) {
                // best effort
            }
        }
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    private static int freeTcpPort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static SecureConnect.Builder node(int port, String cert) {
        TestPki.Identity id = PKI.valid(cert);
        return SecureConnect.builder(URI.create("wss://127.0.0.1:" + port), UUID.randomUUID())
                .credentials(id.cert(), id.key(), List.of(PKI.ca()));
    }

    private BACnetServer startServer(int port, java.util.function.Consumer<BACnetServer.Builder> custom)
            throws Exception {
        TestPki.Identity hubId = PKI.valid("hub");
        BACnetServer.Builder b = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "SC server")
                .vendor(999, "bacnet-server tests")
                .secureConnect(node(port, "device").build())
                .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build())
                .hub(ScHub.builder(InetAddress.getLoopbackAddress(), port, hubId.cert(), hubId.key(),
                        List.of(PKI.ca())).build())
                .announceOnStart(false);
        custom.accept(b);
        BACnetServer s = b.build();
        ServerLoopbackTest.populate(s);
        s.start();
        return s;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    @Test
    @Requirement({"REQ-SC-022", "REQ-SC-023", "REQ-SC-024"})
    void aClientOnBacnetScReadsTheServerThroughItsOwnHub() throws Exception {
        int port = freeTcpPort();
        server = startServer(port, b -> { });
        assertThat(server.localAddress().getPort()).isEqualTo(port);
        client = BACnetClient.builder().secureConnect(node(port, "client").build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        client.connect();

        List<DiscoveredDevice> found = await(client.discover(Duration.ofMillis(800)));
        assertThat(found).hasSize(1);
        assertThat(found.get(0).device()).isEqualTo(ServerLoopbackTest.DEVICE);
        assertThat(found.get(0).address().isSecureConnect()).isTrue();

        assertThat(await(client.readProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.DEVICE_OID,
                PropertyIdentifier.OBJECT_NAME))).isEqualTo(BACnetValue.CharacterString.of("SC server"));
        assertThat(await(client.readProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AV1,
                PropertyIdentifier.PRESENT_VALUE))).isNotNull();
    }

    @Test
    void remoteWritesStayDeniedByDefaultOverBacnetSc() throws Exception {
        int port = freeTcpPort();
        server = startServer(port, b -> { });
        client = BACnetClient.builder().secureConnect(node(port, "client").build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        client.connect();
        await(client.discover(Duration.ofMillis(800)));
        assertThatThrownBy(() -> await(client.writeProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AV1,
                PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(5f))))
                .isInstanceOf(BACnetErrorException.class);
    }

    @Test
    @Requirement("REQ-SC-022")
    void thePeerFilterRefusesHubConnectionsFromOtherPeers() throws Exception {
        int port = freeTcpPort();
        java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger();
        // the server's own node is the first connection and passes; every other peer is refused
        server = startServer(port, b -> b.peerFilter(peer -> seen.incrementAndGet() == 1));
        client = BACnetClient.builder().secureConnect(node(port, "client").build()).build();
        assertThatThrownBy(client::connect).isInstanceOf(BACnetTransportException.class);
        assertThat(seen.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void startFailsClosedWithoutUsableCredentials() throws Exception {
        int port = freeTcpPort();
        TestPki.Identity expired = PKI.expired();
        BACnetServer s = BACnetServer.builder().device(5, "x").vendor(1, "v")
                .secureConnect(SecureConnect.builder(URI.create("wss://127.0.0.1:" + port), UUID.randomUUID())
                        .credentials(expired.cert(), expired.key(), List.of(PKI.ca())).build())
                .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port")
                        .certificateFiles(4_000_001).build())
                .build();
        assertThatThrownBy(s::start).isInstanceOf(BACnetTransportException.class);
        s.close();
        BACnetServer noHub = BACnetServer.builder().device(5, "x").vendor(1, "v")
                .secureConnect(node(port, "device").build())
                .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build()).build();
        assertThatThrownBy(noHub::start).isInstanceOf(BACnetTransportException.class)
                .hasMessageContaining("no BACnet/SC hub connection");
        noHub.close();
    }

    @Test
    void theBuilderChecksTheCombination() {
        SecureConnect sc = node(1, "device").build();
        TestPki.Identity h = PKI.valid("hub");
        ScHub hub = ScHub.builder(InetAddress.getLoopbackAddress(), 1, h.cert(), h.key(), List.of(PKI.ca())).build();
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "x").vendor(1, "v").hub(hub).build())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "x").vendor(1, "v").secureConnect(sc)
                .bindAllInterfaces().build()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ScHub.builder(InetAddress.getLoopbackAddress(), 1, h.cert(), h.key(), List.of())
                .build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScHub.builder(InetAddress.getLoopbackAddress(), 1, h.cert(), h.key(),
                List.of(PKI.ca())).idleClose(Duration.ofSeconds(60)).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScHub.builder(InetAddress.getLoopbackAddress(), 1, h.cert(), h.key(),
                List.of(PKI.ca())).maxConnections(0).build()).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- failover split horizon (REQ-SC-027) --------------------------------------------------------------------

    private BACnetServer startDevice(int instance, int hubPort, SecureConnect node) throws Exception {
        TestPki.Identity hubId = PKI.valid("hub");
        BACnetServer s = BACnetServer.builder()
                .device(instance, "SC server " + instance)
                .vendor(999, "bacnet-server tests")
                .secureConnect(node)
                .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build())
                .hub(ScHub.builder(InetAddress.getLoopbackAddress(), hubPort, hubId.cert(), hubId.key(),
                        List.of(PKI.ca())).build())
                .announceOnStart(false)
                .build();
        ServerLoopbackTest.populate(s);
        s.start();
        extras.add(s);
        return s;
    }

    private BACnetClient clientOn(int hubPort) throws Exception {
        BACnetClient c = BACnetClient.builder().secureConnect(node(hubPort, "client").build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        c.connect();
        extras.add(c);
        return c;
    }

    private static List<DeviceIdentifier> discovered(BACnetClient c) throws Exception {
        return await(c.discover(Duration.ofMillis(800))).stream().map(DiscoveredDevice::device).toList();
    }

    /** Discovers until the set of devices seen is the expected one, or fails after {@code seconds}. */
    private static void awaitDiscovered(BACnetClient c, List<DeviceIdentifier> expected, int seconds)
            throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        List<DeviceIdentifier> seen = discovered(c);
        while (!(seen.size() == expected.size() && seen.containsAll(expected)) && System.nanoTime() < end) {
            seen = discovered(c);
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @Timeout(120)
    @Requirement("REQ-SC-027")
    void aFailoverHubWhoseOwnNodeIsOnThePrimaryHubDoesNotBridgeTheTwoNetworks() throws Exception {
        DeviceIdentifier devP = DeviceIdentifier.of(2001);
        DeviceIdentifier devF = DeviceIdentifier.of(2002);
        int primaryPort = freeTcpPort();
        int failoverPort = freeTcpPort();
        BACnetServer primary = startDevice(2001, primaryPort, node(primaryPort, "device").build());
        // F is the failover hub of its own node as well: the node's primary hub is P's hub, its failover hub is F's own
        startDevice(2002, failoverPort, node(primaryPort, "device")
                .failoverHub(URI.create("wss://127.0.0.1:" + failoverPort))
                .minimumReconnect(Duration.ofSeconds(2)).maximumReconnect(Duration.ofSeconds(2)).build());

        // the primary network sees both devices: F's node is a node of P's hub
        BACnetClient onPrimary = clientOn(primaryPort);
        awaitDiscovered(onPrimary, List.of(devP, devF), 20);

        // the failover hub serves its own connections only: its node is not one of them, so the client on F's hub
        // gets no answer, neither from F's device nor, across the bridge, from P's
        BACnetClient onFailover = clientOn(failoverPort);
        assertThat(discovered(onFailover)).as("no bridge while F's node is on the primary hub").isEmpty();
        assertThat(discovered(onFailover)).isEmpty();

        // the primary hub goes away: F's node moves to F's own hub and is served there; still no bridge to P
        primary.close();
        awaitDiscovered(onFailover, List.of(devF), 30);

        // the primary hub returns: F's node goes back to it and the failover network is cut off again
        startDevice(2001, primaryPort, node(primaryPort, "device").build());
        awaitDiscovered(onFailover, List.of(), 30);
        assertThat(discovered(onFailover)).isEmpty();
        awaitDiscovered(clientOn(primaryPort), List.of(devP, devF), 30);
    }
}
