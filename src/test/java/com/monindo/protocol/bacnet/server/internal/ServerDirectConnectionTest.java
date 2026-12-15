package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.DiscoveredDevice;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.sctest.TestScHub;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ScDirectAccept;
import com.monindo.protocol.bacnet.transport.sc.ScMessage;
import com.monindo.protocol.bacnet.transport.sc.ScTls;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.BufferedInputStream;
import java.io.IOException;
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
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The server as the accepting side of BACnet/SC direct connections (Annex AB.4), with the library's client as the
 * initiating side and a plain test hub in between: Address-Resolution answered by the node, the direct path, the hub as
 * fallback, and the listener's own checks.
 */
@Timeout(90)
class ServerDirectConnectionTest {

    private static final TestPki PKI = TestPki.shared();
    private BACnetServer server;
    private BACnetClient client;
    private final List<AutoCloseable> extras = new ArrayList<>();

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
        for (int i = extras.size() - 1; i >= 0; i--) {
            try {
                extras.get(i).close();
            } catch (Exception e) {
                // best effort
            }
        }
    }

    private <T extends AutoCloseable> T track(T t) {
        extras.add(t);
        return t;
    }

    private static int freeTcpPort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static SecureConnect.Builder node(int hubPort, String cert) {
        TestPki.Identity id = PKI.valid(cert);
        return SecureConnect.builder(URI.create("wss://127.0.0.1:" + hubPort), UUID.randomUUID())
                .credentials(id.cert(), id.key(), List.of(PKI.ca()));
    }

    private TestScHub hub() throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        return track(new TestScHub(ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null)));
    }

    private static ScDirectAccept accept(int port) {
        return ScDirectAccept.builder(InetAddress.getLoopbackAddress(), port)
                .advertisedUris(List.of(URI.create("wss://127.0.0.1:" + port))).build();
    }

    private BACnetServer startServer(int hubPort, ScDirectAccept direct,
                                     java.util.function.Consumer<BACnetServer.Builder> custom) throws Exception {
        BACnetServer.Builder b = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "SC server")
                .vendor(999, "bacnet-server tests")
                .secureConnect(node(hubPort, "device").build())
                .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build())
                .announceOnStart(false);
        if (direct != null) {
            b.directConnect(direct);
        }
        custom.accept(b);
        BACnetServer s = b.build();
        ServerLoopbackTest.populate(s);
        s.start();
        return s;
    }

    private BACnetClient startClient(int hubPort) throws Exception {
        BACnetClient c = BACnetClient.builder()
                .secureConnect(node(hubPort, "client").directConnectInitiate(true).build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        c.connect();
        return c;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private static BACnetValue readName(BACnetClient c) throws Exception {
        return await(c.readProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.DEVICE_OID,
                PropertyIdentifier.OBJECT_NAME));
    }

    // ---- the direct path ----------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-SC-028", "REQ-SC-029", "REQ-SC-030", "REQ-SC-032"})
    void aClientIsResolvedThroughTheHubThenReadsTheServerDirectlyEvenWithTheHubGone() throws Exception {
        TestScHub hub = hub();
        int directPort = freeTcpPort();
        server = startServer(hub.port(), accept(directPort), b -> { });
        client = startClient(hub.port());
        List<DiscoveredDevice> found = await(client.discover(Duration.ofMillis(800)));
        assertThat(found).hasSize(1);

        // reads go by the hub until the resolution and the dial are done, then no NPDU passes the hub any more
        boolean direct = false;
        for (int i = 0; i < 40 && !direct; i++) {
            int before = hub.forwarded(ScMessage.ENCAPSULATED_NPDU);
            assertThat(readName(client)).isEqualTo(BACnetValue.CharacterString.of("SC server"));
            direct = hub.forwarded(ScMessage.ENCAPSULATED_NPDU) == before;
            if (!direct) {
                Thread.sleep(100);
            }
        }
        assertThat(direct).as("reads reached the server without the hub").isTrue();
        assertThat(hub.forwarded(ScMessage.ADDRESS_RESOLUTION)).isEqualTo(1);
        assertThat(hub.forwarded(ScMessage.ADDRESS_RESOLUTION_ACK)).isEqualTo(1);

        // the hub is gone: the direct connection carries on
        hub.close();
        assertThat(readName(client)).isEqualTo(BACnetValue.CharacterString.of("SC server"));
        assertThat(await(client.readProperty(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AV1,
                PropertyIdentifier.PRESENT_VALUE))).isNotNull();
    }

    @Test
    @Requirement({"REQ-SC-030", "REQ-SC-032"})
    void aServerWithoutDirectConnectSettingsRefusesAddressResolutionAndStaysOnTheHub() throws Exception {
        TestScHub hub = hub();
        server = startServer(hub.port(), null, b -> { });
        client = startClient(hub.port());
        await(client.discover(Duration.ofMillis(800)));

        for (int i = 0; i < 3; i++) {
            assertThat(readName(client)).isEqualTo(BACnetValue.CharacterString.of("SC server"));
        }
        assertThat(hub.forwarded(ScMessage.ADDRESS_RESOLUTION)).as("asked once, then a negative entry").isEqualTo(1);
        assertThat(hub.forwarded(ScMessage.ADDRESS_RESOLUTION_ACK)).isZero();
        assertThat(hub.forwarded(ScMessage.BVLC_RESULT)).as("the NAK").isEqualTo(1);
    }

    // ---- the listener -------------------------------------------------------------------------------------------

    private SSLSocket connectTls(int port) throws Exception {
        TestPki.Identity id = PKI.valid("client");
        SSLContext tls = ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null);
        SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port);
        track(s);
        s.setSoTimeout(5_000);
        s.setSSLParameters(ScTls.parameters("127.0.0.1", true));
        s.startHandshake();
        return s;
    }

    @Test
    @Requirement("REQ-SC-028")
    void theDirectListenerAcceptsTheDirectSubprotocolOnlyAndTheHubOneIsRefused() throws Exception {
        TestScHub hub = hub();
        int directPort = freeTcpPort();
        server = startServer(hub.port(), accept(directPort), b -> { });

        SSLSocket wrong = connectTls(directPort);
        BufferedInputStream wrongIn = new BufferedInputStream(wrong.getInputStream());
        assertThatThrownBy(() -> WsHandshake.client(wrongIn, wrong.getOutputStream(), "127.0.0.1:" + directPort, "/",
                WsHandshake.HUB_SUBPROTOCOL)).isInstanceOf(IOException.class);

        SSLSocket right = connectTls(directPort);
        BufferedInputStream rightIn = new BufferedInputStream(right.getInputStream());
        WsHandshake.client(rightIn, right.getOutputStream(), "127.0.0.1:" + directPort, "/",
                WsHandshake.DIRECT_SUBPROTOCOL);
    }

    @Test
    @Requirement("REQ-SC-028")
    void thePeerFilterAppliesToDirectConnectionsBeforeTheTlsHandshake() throws Exception {
        TestScHub hub = hub();
        int directPort = freeTcpPort();
        server = startServer(hub.port(), accept(directPort), b -> b.peerFilter(peer -> false));
        assertThatThrownBy(() -> connectTls(directPort)).isInstanceOf(IOException.class);
    }

    @Test
    @Requirement("REQ-SC-028")
    void startFailsClosedWhenTheDirectListenerCannotBind() throws Exception {
        TestScHub hub = hub();
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            BACnetServer s = BACnetServer.builder().device(5, "x").vendor(1, "v")
                    .secureConnect(node(hub.port(), "device").build())
                    .networkPort(com.monindo.protocol.bacnet.server.ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).build())
                    .directConnect(accept(taken.getLocalPort())).build();
            assertThatThrownBy(s::start).isInstanceOf(BACnetTransportException.class)
                    .hasMessageContaining("direct-connection listener");
        }
    }

    @Test
    void directConnectNeedsSecureConnectAndItsSettingsAreChecked() {
        assertThatThrownBy(() -> BACnetServer.builder().device(5, "x").vendor(1, "v")
                .bindAddress(InetAddress.getLoopbackAddress()).directConnect(accept(47808)).build())
                .isInstanceOf(IllegalStateException.class);
        InetAddress lo = InetAddress.getLoopbackAddress();
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 4443)
                .advertisedUris(List.of(URI.create("ws://x.example:4443"))).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 4443).maxConnections(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 4443).maxConnections(257).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 4443).connectWait(Duration.ofSeconds(4)).build())
                .isInstanceOf(IllegalArgumentException.class);
        List<URI> nine = java.util.Collections.nCopies(9, URI.create("wss://x.example"));
        assertThatThrownBy(() -> ScDirectAccept.builder(lo, 4443).advertisedUris(nine).build())
                .isInstanceOf(IllegalArgumentException.class);
        ScDirectAccept ok = ScDirectAccept.builder(lo, 4443).build();
        assertThat(ok.maxConnections()).isEqualTo(16);
        assertThat(ok.connectWait()).isEqualTo(Duration.ofSeconds(10));
        assertThat(ok.advertisedUris()).isEmpty();
    }
}
