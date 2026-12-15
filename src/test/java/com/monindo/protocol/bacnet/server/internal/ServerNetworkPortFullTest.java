package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ScDirectAccept;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.server.ScPortStore;
import com.monindo.protocol.bacnet.server.WritePolicy;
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

/** A fully configured SC node (hub function, direct connections, failover hub, store): every port property. */
@Timeout(90)
class ServerNetworkPortFullTest {

    private static final TestPki PKI = TestPki.shared();
    private static final ObjectIdentifier PORT = ObjectIdentifier.of(ObjectType.NETWORK_PORT, 4_000_000);
    private static final List<PropertyIdentifier> ALL = List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
            PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.DESCRIPTION, PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.RELIABILITY,
            PropertyIdentifier.OUT_OF_SERVICE, PropertyIdentifier.NETWORK_TYPE, PropertyIdentifier.PROTOCOL_LEVEL,
            PropertyIdentifier.CHANGES_PENDING, PropertyIdentifier.COMMAND,
            PropertyIdentifier.COMMAND_VALIDATION_RESULT, PropertyIdentifier.CURRENT_HEALTH,
            PropertyIdentifier.NETWORK_NUMBER, PropertyIdentifier.NETWORK_NUMBER_QUALITY,
            PropertyIdentifier.APDU_LENGTH, PropertyIdentifier.MAC_ADDRESS,
            PropertyIdentifier.MAX_BVLC_LENGTH_ACCEPTED, PropertyIdentifier.MAX_NPDU_LENGTH_ACCEPTED,
            PropertyIdentifier.SC_PRIMARY_HUB_URI, PropertyIdentifier.SC_FAILOVER_HUB_URI,
            PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME, PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME,
            PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT, PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT,
            PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, PropertyIdentifier.SC_HUB_CONNECTOR_STATE,
            PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE, PropertyIdentifier.ISSUER_CERTIFICATE_FILES,
            PropertyIdentifier.CERTIFICATE_SIGNING_REQUEST_FILE, PropertyIdentifier.SC_PRIMARY_HUB_CONNECTION_STATUS,
            PropertyIdentifier.SC_FAILOVER_HUB_CONNECTION_STATUS, PropertyIdentifier.SC_HUB_FUNCTION_ENABLE,
            PropertyIdentifier.SC_HUB_FUNCTION_ACCEPT_URIS, PropertyIdentifier.SC_HUB_FUNCTION_BINDING,
            PropertyIdentifier.SC_HUB_FUNCTION_CONNECTION_STATUS, PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE,
            PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE, PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_URIS,
            PropertyIdentifier.SC_DIRECT_CONNECT_BINDING, PropertyIdentifier.SC_DIRECT_CONNECT_CONNECTION_STATUS,
            PropertyIdentifier.SC_FAILED_CONNECTION_REQUESTS);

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

    private static SecureConnect.Builder node(int port, String cert) {
        TestPki.Identity i = PKI.valid(cert);
        return SecureConnect.builder(URI.create("wss://127.0.0.1:" + port), UUID.randomUUID())
                .credentials(i.cert(), i.key(), List.of(PKI.ca()));
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private int hubPort;

    private void start() throws Exception {
        hubPort = freeTcpPort();
        int directPort = freeTcpPort();
        int deadPort = freeTcpPort();
        TestPki.Identity hubId = PKI.valid("hub");
        ScPortStore store = new ScPortStore() {
            @Override
            public void activate(com.monindo.protocol.bacnet.server.ScPortChanges changes) {
                // not needed here
            }

            @Override
            public void erase() {
                // not needed here
            }
        };
        server = BACnetServer.builder().device(ServerLoopbackTest.INSTANCE, "SC server").vendor(999, "tests")
                .secureConnect(node(hubPort, "device").failoverHub(URI.create("wss://127.0.0.1:" + deadPort))
                        .build())
                .networkPort(ScNetworkPort.builder(4_000_000, "SC port").description("the SC port")
                        .certificateFiles(4_000_001).certificateFileSize(4096).store(store).build())
                .hub(ScHub.builder(InetAddress.getLoopbackAddress(), hubPort, hubId.cert(), hubId.key(),
                        List.of(PKI.ca())).build())
                .directConnect(ScDirectAccept.builder(InetAddress.getLoopbackAddress(), directPort)
                        .advertisedUris(List.of(URI.create("wss://127.0.0.1:" + directPort))).build())
                .writePolicy(WritePolicy.allowAll()).fileWritePolicy(FileWritePolicy.allowAll())
                .deviceControlPolicy(DeviceControlPolicy.allowAll()).announceOnStart(false).build();
        ServerLoopbackTest.populate(server);
        server.start();
        client = BACnetClient.builder().secureConnect(node(hubPort, "client").build())
                .apduTimeout(Duration.ofMillis(1500)).retries(1).build();
        client.connect();
        await(client.discover(Duration.ofMillis(800)));
    }

    private BACnetValue read(PropertyIdentifier p) throws Exception {
        return await(client.readProperty(ServerLoopbackTest.DEVICE, PORT, p));
    }

    private void write(PropertyIdentifier p, BACnetValue v) throws Exception {
        await(client.writeProperty(ServerLoopbackTest.DEVICE, PORT, PropertyReference.of(p), v));
    }

    @Test
    @Requirement({"REQ-SC-037", "REQ-SC-041"})
    void everyPropertyOfTheModelIsReadable() throws Exception {
        start();
        for (PropertyIdentifier p : ALL) {
            assertThat(read(p)).as(p.toString()).isNotNull();
        }
        assertThat(read(PropertyIdentifier.SC_HUB_CONNECTOR_STATE)).isEqualTo(new BACnetValue.Enumerated(1));
        assertThat(read(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_URIS).toString()).contains("wss://127.0.0.1:");
        assertThat(read(PropertyIdentifier.SC_HUB_FUNCTION_ACCEPT_URIS).toString()).contains("wss://127.0.0.1:");
        assertThat(read(PropertyIdentifier.SC_HUB_FUNCTION_BINDING).toString()).contains("127.0.0.1:" + hubPort);
        assertThat(read(PropertyIdentifier.DESCRIPTION)).isEqualTo(BACnetValue.CharacterString.of("the SC port"));
        assertThat(await(client.readProperty(ServerLoopbackTest.DEVICE,
                ObjectIdentifier.of(ObjectType.FILE, 4_000_001), PropertyIdentifier.FILE_TYPE)))
                .isEqualTo(BACnetValue.CharacterString.of("pem"));
    }

    @Test
    @Requirement("REQ-SC-041")
    void aPeerTheHubDoesNotTrustLeavesAFailedConnectionRequest() throws Exception {
        start();
        TestPki.Identity foreign = PKI.signedByOtherCa(); // trusted by nobody here: the hub refuses the handshake
        BACnetClient bad = BACnetClient.builder().secureConnect(SecureConnect
                .builder(URI.create("wss://127.0.0.1:" + hubPort), UUID.randomUUID())
                .credentials(foreign.cert(), foreign.key(), List.of(PKI.ca(), PKI.otherCa())).build()).build();
        try {
            try {
                bad.connect();
            } catch (Exception e) {
                // the connection is refused: that is the point
            }
        } finally {
            bad.close();
        }
        BACnetValue failed = null;
        for (int i = 0; i < 40; i++) {
            failed = read(PropertyIdentifier.SC_FAILED_CONNECTION_REQUESTS);
            if (!failed.toString().contains("[]") && failed instanceof BACnetValue.ValueList l && !l.values().isEmpty()) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(failed).isInstanceOf(BACnetValue.ValueList.class);
        assertThat(((BACnetValue.ValueList) failed).values()).isNotEmpty();
    }

    @Test
    @Requirement("REQ-SC-038")
    void everyConfigurablePropertyAcceptsAValidValueAndRefusesAnInvalidOne() throws Exception {
        start();
        write(PropertyIdentifier.SC_PRIMARY_HUB_URI, BACnetValue.CharacterString.of("wss://hub.example:443"));
        write(PropertyIdentifier.SC_FAILOVER_HUB_URI, BACnetValue.CharacterString.of("wss://hub2.example:443"));
        write(PropertyIdentifier.SC_FAILOVER_HUB_URI, BACnetValue.CharacterString.of(""));
        write(PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME, new BACnetValue.Unsigned(5));
        write(PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME, new BACnetValue.Unsigned(100));
        write(PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT, new BACnetValue.Unsigned(20));
        write(PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT, new BACnetValue.Unsigned(20));
        write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, new BACnetValue.Unsigned(60));
        write(PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE, new BACnetValue.Bool(true));
        write(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE, new BACnetValue.Bool(false));
        write(PropertyIdentifier.SC_HUB_FUNCTION_ENABLE, new BACnetValue.Bool(false));
        assertThat(read(PropertyIdentifier.SC_PRIMARY_HUB_URI))
                .isEqualTo(BACnetValue.CharacterString.of("wss://hub.example:443"));
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(true));
        // the minimum reconnect time above the maximum is caught by VALIDATE_CHANGES
        write(PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME, new BACnetValue.Unsigned(200));
        write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(9));
        assertThat(read(PropertyIdentifier.COMMAND_VALIDATION_RESULT).toString()).isNotEmpty();
        for (PropertyIdentifier p : List.of(PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME,
                PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT, PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT,
                PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME)) {
            assertThatThrownBy(() -> write(p, new BACnetValue.Unsigned(100_000)))
                    .isInstanceOf(BACnetErrorException.class);
        }
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_PRIMARY_HUB_URI, new BACnetValue.Unsigned(1)))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE,
                new BACnetValue.Unsigned(1))).isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.COMMAND, new BACnetValue.Unsigned(1)))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(0)))
                .isInstanceOf(BACnetErrorException.class);
    }
}
