package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The Network Port and Device_UUID of the server as a BACnet/SC node, read over BACnet/SC. */
@Timeout(60)
class ServerNetworkPortTest {

    private static final TestPki PKI = TestPki.shared();
    private static final ObjectIdentifier PORT = ObjectIdentifier.of(ObjectType.NETWORK_PORT, 4_000_000);
    private final UUID uuid = UUID.randomUUID();
    private BACnetServer server;
    private BACnetClient client;

    @AfterEach
    void tearDown() {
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

    private static SecureConnect.Builder node(int port, UUID id, String cert) {
        TestPki.Identity i = PKI.valid(cert);
        return SecureConnect.builder(URI.create("wss://127.0.0.1:" + port), id)
                .credentials(i.cert(), i.key(), List.of(PKI.ca()));
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private void start() throws Exception {
        int port = freeTcpPort();
        TestPki.Identity hubId = PKI.valid("hub");
        server = BACnetServer.builder().device(ServerLoopbackTest.INSTANCE, "SC server").vendor(999, "tests")
                .secureConnect(node(port, uuid, "device").build())
                .networkPort(ScNetworkPort.builder(4_000_000, "SC port").networkNumber(2001)
                        .certificateFiles(4_000_001).build())
                .hub(ScHub.builder(InetAddress.getLoopbackAddress(), port, hubId.cert(), hubId.key(),
                        List.of(PKI.ca())).build())
                .announceOnStart(false).build();
        ServerLoopbackTest.populate(server);
        server.start();
        client = BACnetClient.builder().secureConnect(node(port, UUID.randomUUID(), "client").build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        client.connect();
        await(client.discover(Duration.ofMillis(800)));
    }

    private BACnetValue read(ObjectIdentifier o, PropertyIdentifier p) throws Exception {
        return await(client.readProperty(ServerLoopbackTest.DEVICE, o, p));
    }

    @Test
    @Requirement({"REQ-SC-037", "REQ-SC-040", "REQ-SC-041"})
    void thePortAndDeviceUuidAreReadOverBacnetSc() throws Exception {
        start();
        BACnetValue.OctetString id = (BACnetValue.OctetString) read(ServerLoopbackTest.DEVICE_OID,
                PropertyIdentifier.DEVICE_UUID);
        assertThat(id.octets()).hasSize(16);
        assertThat(java.nio.ByteBuffer.wrap(id.octets()).getLong()).isEqualTo(uuid.getMostSignificantBits());

        assertThat(read(PORT, PropertyIdentifier.NETWORK_TYPE)).isEqualTo(new BACnetValue.Enumerated(11));
        assertThat(read(PORT, PropertyIdentifier.NETWORK_NUMBER)).isEqualTo(new BACnetValue.Unsigned(2001));
        assertThat(((BACnetValue.OctetString) read(PORT, PropertyIdentifier.MAC_ADDRESS)).octets()).hasSize(6);
        assertThat(read(PORT, PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(false));
        assertThat(read(PORT, PropertyIdentifier.SC_HUB_CONNECTOR_STATE)).isEqualTo(new BACnetValue.Enumerated(1));
        assertThat(read(PORT, PropertyIdentifier.SC_PRIMARY_HUB_CONNECTION_STATUS)).isNotNull();
        assertThat(read(PORT, PropertyIdentifier.SC_HUB_FUNCTION_CONNECTION_STATUS)).isNotNull();
        assertThat(read(PORT, PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE))
                .isEqualTo(new BACnetValue.ObjectId(ObjectIdentifier.of(ObjectType.FILE, 4_000_001)));
        // with no store and the deny-all default, every write is refused
        assertThatThrownBy(() -> await(client.writeProperty(ServerLoopbackTest.DEVICE, PORT,
                com.monindo.protocol.bacnet.PropertyReference.of(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT), new BACnetValue.Unsigned(30))))
                .isInstanceOf(BACnetErrorException.class);
    }

    @Test
    @Requirement("REQ-SC-037")
    void thePortAndItsFilesAreListedAndProtected() throws Exception {
        start();
        BACnetValue list = read(ServerLoopbackTest.DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        assertThat(list.toString()).contains("network-port").contains("4000000");
        assertThatThrownBy(() -> await(client.deleteObject(ServerLoopbackTest.DEVICE, PORT)))
                .isInstanceOf(BACnetErrorException.class);
    }
}
