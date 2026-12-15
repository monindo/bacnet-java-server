package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ScDirectAccept;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.SecureConnect;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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

/** A BACnet/SC server and a client on one node: one hub connection, hub function, direct listener, Network Port. */
@Timeout(90)
class SharedSecureNodeTest {

    private static final TestPki PKI = TestPki.shared();
    private static final int SHARED = 7_001;
    private static final int REMOTE = 7_002;
    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = open.size() - 1; i >= 0; i--) {
            open.get(i).close();
        }
    }

    private <T extends AutoCloseable> T track(T t) {
        open.add(t);
        return t;
    }

    private static int freeTcpPort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static boolean listening(int port) {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static SecureConnect secure(int hubPort, String cert) {
        TestPki.Identity id = PKI.valid(cert);
        return SecureConnect.builder(URI.create("wss://127.0.0.1:" + hubPort), UUID.randomUUID())
                .credentials(id.cert(), id.key(), List.of(PKI.ca())).build();
    }

    private static ScHub hubFunction(int port) {
        TestPki.Identity id = PKI.valid("hub");
        return ScHub.builder(InetAddress.getLoopbackAddress(), port, id.cert(), id.key(), List.of(PKI.ca())).build();
    }

    private static ScNetworkPort port() {
        return ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build();
    }

    private BACnetNode node(int hubPort) {
        return track(BACnetNode.builder().secureConnect(secure(hubPort, "device")).device(SHARED, "gateway")
                .vendor(999, "bacnet-server tests").apduTimeout(Duration.ofMillis(1500)).retries(1).build());
    }

    private BACnetClient remoteClient(int hubPort) throws Exception {
        BACnetClient c = track(BACnetClient.builder().secureConnect(secure(hubPort, "client"))
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build());
        c.connect();
        return c;
    }

    private BACnetServer remoteServer(int hubPort) throws Exception {
        BACnetServer s = track(BACnetServer.builder().device(REMOTE, "remote").vendor(999, "bacnet-server tests")
                .secureConnect(secure(hubPort, "device")).networkPort(port()).announceOnStart(false).build());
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

    private static BACnetValue name(BACnetClient c, int instance) throws Exception {
        await(c.discover(Duration.ofMillis(800)));
        DeviceIdentifier device = DeviceIdentifier.of(instance);
        return await(c.readProperty(device, ObjectIdentifier.of(ObjectType.DEVICE, instance),
                PropertyIdentifier.OBJECT_NAME));
    }

    @Test
    @Requirement("REQ-NODE-001")
    void theClientStartsTheNodeAndTheServersHubFunctionThenBothRolesWork() throws Exception {
        int hubPort = freeTcpPort();
        BACnetNode node = node(hubPort);
        BACnetServer server = track(BACnetServer.builder().node(node).networkPort(port()).hub(hubFunction(hubPort))
                .announceOnStart(false).build());
        BACnetClient client = track(BACnetClient.builder().node(node).build());

        client.connect();
        assertThat(listening(hubPort)).as("the server's hub function opened with the node").isTrue();
        server.start();
        remoteServer(hubPort);

        assertThat(name(client, REMOTE)).isEqualTo(BACnetValue.CharacterString.of("remote"));
        BACnetClient remote = remoteClient(hubPort);
        assertThat(name(remote, SHARED)).isEqualTo(BACnetValue.CharacterString.of("gateway"));
        assertThat(await(remote.readProperty(DeviceIdentifier.of(SHARED),
                ObjectIdentifier.of(ObjectType.NETWORK_PORT, 4_000_000), PropertyIdentifier.OBJECT_NAME)))
                .isEqualTo(BACnetValue.CharacterString.of("SC port"));

        client.close();
        assertThat(name(remote, SHARED)).isEqualTo(BACnetValue.CharacterString.of("gateway"));
        node.close();
        assertThat(server.isRunning()).isFalse();
        assertThat(listening(hubPort)).isFalse();
    }

    @Test
    @Requirement("REQ-NODE-001")
    void closingTheServerClosesItsListenerAndTheClientKeepsTheHubConnection() throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        var hub = track(new com.monindo.protocol.bacnet.sctest.TestScHub(
                com.monindo.protocol.bacnet.transport.sc.ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null,
                        null)));
        int directPort = freeTcpPort();
        BACnetNode node = node(hub.port());
        BACnetServer server = track(BACnetServer.builder().node(node).networkPort(port())
                .directConnect(ScDirectAccept.builder(InetAddress.getLoopbackAddress(), directPort)
                        .advertisedUris(List.of(URI.create("wss://127.0.0.1:" + directPort))).build())
                .announceOnStart(false).build());
        BACnetClient client = track(BACnetClient.builder().node(node).build());
        server.start();
        client.connect();
        remoteServer(hub.port());
        assertThat(listening(directPort)).isTrue();

        server.close();

        assertThat(listening(directPort)).isFalse();
        assertThat(node.isRunning()).isTrue();
        assertThat(name(client, REMOTE)).isEqualTo(BACnetValue.CharacterString.of("remote"));
    }

    @Test
    void theBuilderRefusesWhatCannotWork() throws Exception {
        int hubPort = freeTcpPort();
        BACnetNode node = node(hubPort);
        assertThatThrownBy(() -> BACnetServer.builder().node(node).build())
                .hasMessageContaining("networkPort");
        assertThatThrownBy(() -> BACnetServer.builder().node(node).secureConnect(secure(hubPort, "device")).build())
                .hasMessageContaining("secureConnect");
        BACnetServer first = track(BACnetServer.builder().node(node).networkPort(port()).build());
        assertThatThrownBy(() -> BACnetServer.builder().node(node).networkPort(port()).build())
                .hasMessageContaining("already has a server");
        first.close();
        // a closed server gives the node back
        track(BACnetServer.builder().node(node).networkPort(port()).hub(hubFunction(hubPort)).build()).start();
        assertThatThrownBy(() -> BACnetServer.builder().node(node).networkPort(port()).build())
                .hasMessageContaining("already started");

        BACnetNode ip = track(BACnetNode.builder().bindAddress(InetAddress.getLoopbackAddress()).port(0)
                .device(SHARED, "gateway").vendor(999, "bacnet-server tests").build());
        assertThatThrownBy(() -> BACnetServer.builder().node(ip).hub(hubFunction(hubPort)).build())
                .hasMessageContaining("BACnet/SC");
    }
}
