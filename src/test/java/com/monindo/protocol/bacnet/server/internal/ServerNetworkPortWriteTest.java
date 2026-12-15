package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ScCsrSigner;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.server.ScPortChanges;
import com.monindo.protocol.bacnet.server.ScPortStore;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Network Port configuration over BACnet/SC: pending changes, commands, activation and factory defaults. */
@Timeout(90)
class ServerNetworkPortWriteTest {

    private static final TestPki PKI = TestPki.shared();
    private static final ObjectIdentifier PORT = ObjectIdentifier.of(ObjectType.NETWORK_PORT, 4_000_000);
    private static final ObjectIdentifier CSR_FILE = ObjectIdentifier.of(ObjectType.FILE, 4_000_004);

    /** A store that records what it is given and hands out signers over fresh P-256 pairs. */
    private static final class Store implements ScPortStore {
        final AtomicReference<ScPortChanges> activated = new AtomicReference<>();
        final AtomicInteger erased = new AtomicInteger();
        final AtomicInteger signers = new AtomicInteger();

        @Override
        public void activate(ScPortChanges changes) {
            activated.set(changes);
        }

        @Override
        public void erase() {
            erased.incrementAndGet();
        }

        @Override
        public boolean supportsCsr() {
            return true;
        }

        @Override
        public ScCsrSigner newCsrSigner() throws IOException {
            signers.incrementAndGet();
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair kp = g.generateKeyPair();
                return new ScCsrSigner() {
                    @Override
                    public PublicKey publicKey() {
                        return kp.getPublic();
                    }

                    @Override
                    public String signatureAlgorithm() {
                        return "SHA256withECDSA";
                    }

                    @Override
                    public byte[] sign(byte[] data) throws IOException {
                        try {
                            Signature s = Signature.getInstance("SHA256withECDSA");
                            s.initSign(kp.getPrivate());
                            s.update(data);
                            return s.sign();
                        } catch (java.security.GeneralSecurityException e) {
                            throw new IOException(e);
                        }
                    }
                };
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }
    }

    private final Store store = new Store();
    private final CountDownLatch restarted = new CountDownLatch(1);
    private BACnetServer server;
    private BACnetClient client;
    /** Non-null: the server also keeps object state. */
    private FaultStore states;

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

    private void start(boolean permissive) throws Exception {
        int port = freeTcpPort();
        TestPki.Identity hubId = PKI.valid("hub");
        BACnetServer.Builder b = BACnetServer.builder().device(ServerLoopbackTest.INSTANCE, "SC server")
                .vendor(999, "tests").secureConnect(node(port, "device").build())
                .networkPort(ScNetworkPort.builder(4_000_000, "SC port").certificateFiles(4_000_001).store(store)
                        .build())
                .hub(ScHub.builder(InetAddress.getLoopbackAddress(), port, hubId.cert(), hubId.key(),
                        List.of(PKI.ca())).build())
                .reinitializeHandler(r -> restarted.countDown())
                .announceOnStart(false);
        if (permissive) {
            b.writePolicy(WritePolicy.allowAll()).fileWritePolicy(FileWritePolicy.allowAll())
                    .deviceControlPolicy(DeviceControlPolicy.allowAll());
        }
        if (states != null) {
            b.stateStore(states).limits(ServerLimits.builder().stateCommitTimeout(Duration.ofMillis(300)).build());
        }
        server = b.build();
        ServerLoopbackTest.populate(server);
        server.start();
        client = BACnetClient.builder().secureConnect(node(port, "client").build())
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

    private static BACnetValue unsigned(long n) {
        return new BACnetValue.Unsigned(n);
    }

    @Test
    @Requirement("REQ-SC-038")
    void writesAreRefusedByTheDefaultDenyAllPolicyEvenWithAStore() throws Exception {
        start(false);
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, unsigned(30)))
                .isInstanceOf(BACnetErrorException.class);
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(false));
    }

    @Test
    @Requirement("REQ-SC-038")
    void aWriteWaitsAsPendingUntilActivatedAndDiscardReverts() throws Exception {
        start(true);
        BACnetValue before = read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT);
        write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, unsigned(45));
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(true));
        assertThat(read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)).isEqualTo(unsigned(45));

        write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(1)); // DISCARD_CHANGES
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(false));
        assertThat(read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)).isEqualTo(before);
    }

    @Test
    @Requirement("REQ-SC-038")
    void invalidValuesAndUnsupportedCommandsAreRefused() throws Exception {
        start(true);
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, unsigned(1)))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, new BACnetValue.Bool(true)))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.SC_PRIMARY_HUB_URI,
                BACnetValue.CharacterString.of("ws://127.0.0.1:1")))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(5)))
                .isInstanceOf(BACnetErrorException.class);
        assertThatThrownBy(() -> write(PropertyIdentifier.NETWORK_NUMBER, unsigned(3)))
                .isInstanceOf(BACnetErrorException.class);
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(false));
        // while changes are pending only DISCARD and VALIDATE are accepted
        write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, unsigned(40));
        assertThatThrownBy(() -> write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(8)))
                .isInstanceOf(BACnetErrorException.class);
    }

    @Test
    @Requirement({"REQ-SC-038", "REQ-SC-039"})
    void activateChangesHandsTheSnapshotToTheStoreThenTheApplication() throws Exception {
        start(true);
        write(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT, unsigned(45));
        write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(9)); // VALIDATE_CHANGES
        await(client.reinitializeDevice(ServerLoopbackTest.DEVICE, ReinitializedState.ACTIVATE_CHANGES, null));
        assertThat(restarted.await(10, TimeUnit.SECONDS)).isTrue();
        ScPortChanges c = store.activated.get();
        assertThat(c).isNotNull();
        assertThat(c.heartbeat()).isEqualTo(Duration.ofSeconds(45));
        assertThat(c.toString()).doesNotContain("BEGIN CERTIFICATE");
        assertThat(read(PropertyIdentifier.CHANGES_PENDING)).isEqualTo(new BACnetValue.Bool(false));
    }

    @Test
    @Requirement("REQ-SC-039")
    void generateCsrFileWritesARequestWithAFreshKeyEachTime() throws Exception {
        start(true);
        write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(8));
        write(PropertyIdentifier.COMMAND, new BACnetValue.Enumerated(8));
        assertThat(store.signers.get()).isEqualTo(2);
        BACnetValue size = await(client.readProperty(ServerLoopbackTest.DEVICE, CSR_FILE,
                PropertyIdentifier.FILE_SIZE));
        assertThat(size).isInstanceOf(BACnetValue.Unsigned.class);
        assertThat(((BACnetValue.Unsigned) size).value()).isGreaterThan(200);
    }

    @Test
    @Requirement("REQ-SC-042")
    void factoryDefaultsWipeCloseAndEraseTheStore() throws Exception {
        start(true);
        server.resetToFactoryDefaults();
        assertThat(store.erased.get()).isEqualTo(1);
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
    }

    private CompletionStage<Void> mixed(float before, long heartbeat, float after) {
        return client.writePropertyMultiple(ServerLoopbackTest.DEVICE, List.of(
                new WriteAccessSpecification(ServerLoopbackTest.AV1, List.of(new PropertyValue(
                        PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(before), null))),
                new WriteAccessSpecification(PORT, List.of(new PropertyValue(
                        PropertyReference.of(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT), unsigned(heartbeat), null))),
                new WriteAccessSpecification(ServerLoopbackTest.AV1, List.of(new PropertyValue(
                        PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(after), null)))));
    }

    @Test
    @Requirement("SEC-SRV-011")
    void aPortWriteSplitsTheBatchAndTheStoresStayApart() throws Exception {
        states = new FaultStore();
        start(true);
        await(mixed(22f, 45, 23f));
        assertThat(read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)).isEqualTo(unsigned(45));
        assertThat(server.presentValue(ServerLoopbackTest.AV1)).isEqualTo(new BACnetValue.Real(23f));
        assertThat(states.holds(PORT)).isFalse();
        assertThat(states.holds(ServerLoopbackTest.AV1)).isTrue();
        // A failed commit before the port write: nothing of the request is applied.
        states.fail = true;
        assertThatThrownBy(() -> await(mixed(24f, 50, 25f))).isInstanceOf(BACnetErrorException.class);
        assertThat(read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)).isEqualTo(unsigned(45));
        assertThat(server.presentValue(ServerLoopbackTest.AV1)).isEqualTo(new BACnetValue.Real(23f));
        states.fail = false;

        server.resetToFactoryDefaults();
        assertThat(store.erased.get()).isEqualTo(1);
        assertThat(states.erased.get()).isEqualTo(1);
    }

    @Test
    @Requirement("SEC-SRV-011")
    void aLateCommitBeforeAPortWriteLeavesTheRestUndone() throws Exception {
        states = new FaultStore();
        start(true);
        BACnetValue before = read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT);
        states.hang();
        CompletionStage<Void> answer = mixed(26f, 50, 27f);
        states.awaitHeld();
        Thread.sleep(600);
        states.release();
        assertThatThrownBy(() -> await(answer)).isInstanceOfSatisfying(BACnetErrorException.class,
                e -> assertThat(e.error().errorCode()).isEqualTo(ErrorCode.DEVICE_BUSY));
        assertThat(server.presentValue(ServerLoopbackTest.AV1)).isEqualTo(new BACnetValue.Real(26f));
        assertThat(read(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)).isEqualTo(before);
    }
}
