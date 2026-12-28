package com.monindo.protocol.bacnet.extension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyResult;
import com.monindo.protocol.bacnet.ReadAccessSpecification;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.link.DataLink;
import com.monindo.protocol.bacnet.link.InMemoryNetwork;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The extension points as an application uses them: a transport of its own, the in-memory network, proprietary
 * properties and a proprietary object. This class imports exported packages only.
 */
class ExtensionPointsTest {

    private static final DeviceIdentifier DEVICE = DeviceIdentifier.of(2000);
    private static final ObjectIdentifier DEVICE_OBJECT = ObjectIdentifier.of(ObjectType.DEVICE, 2000);
    private static final ObjectIdentifier SETPOINT = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
    private static final ObjectType BOILER_TYPE = ObjectType.of(300);
    private static final ObjectIdentifier BOILER = ObjectIdentifier.of(BOILER_TYPE, 1);
    private static final PropertyIdentifier SERIAL = PropertyIdentifier.of(1000);
    private static final PropertyIdentifier CURVE = PropertyIdentifier.of(1001);
    private static final PropertyIdentifier LIMITS = PropertyIdentifier.of(1002);
    private static final PropertyIdentifier SITE = PropertyIdentifier.of(1003);

    private BACnetNode serverNode;
    private BACnetNode clientNode;
    private BACnetServer server;
    private BACnetClient client;

    @AfterEach
    void close() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
        if (clientNode != null) {
            clientNode.close();
        }
        if (serverNode != null) {
            serverNode.close();
        }
    }

    /** A transport an application might write: two ends of a wire, each with a delivery thread. */
    private static final class Wire implements DataLink {
        private final byte mac;
        private final BlockingQueue<byte[]> inbox = new LinkedBlockingQueue<>(100);
        private Wire other;
        private Thread reader;

        private Wire(int mac) {
            this.mac = (byte) mac;
        }

        static Wire[] pair() {
            Wire a = new Wire(1);
            Wire b = new Wire(2);
            a.other = b;
            b.other = a;
            return new Wire[] {a, b};
        }

        @Override
        public void start(Receiver receiver) {
            reader = new Thread(() -> {
                try {
                    while (true) {
                        receiver.receive(inbox.take(), BACnetAddress.link(new byte[] {other.mac}));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "wire-" + mac);
            reader.setDaemon(true);
            reader.start();
        }

        @Override
        public void send(byte[] npdu, BACnetAddress destination) throws IOException {
            if (!Arrays.equals(destination.linkMac(), new byte[] {other.mac})) {
                throw new IOException("nobody at " + destination);
            }
            broadcast(npdu);
        }

        @Override
        public void broadcast(byte[] npdu) {
            other.inbox.offer(npdu.clone());
        }

        @Override
        public void close() {
            reader.interrupt();
        }
    }

    private void start(DataLink serverLink, DataLink clientLink, WritePolicy policy) throws Exception {
        startWith(serverLink, clientLink, BACnetServer.builder().writePolicy(policy));
    }

    private void startWith(DataLink serverLink, DataLink clientLink, BACnetServer.Builder builder) throws Exception {
        serverNode = BACnetNode.builder().dataLink(serverLink).device(2000, "plant").vendor(999, "test").build();
        server = builder.node(serverNode)
                .deviceProperty(SITE, BACnetValue.CharacterString.of("north")).build();
        server.addObject(LocalObject.analogValue(1, "setpoint").presentValue(20f)
                .writableProperty(SERIAL, new BACnetValue.Unsigned(7))
                .build());
        server.addObject(LocalObject.proprietary(BOILER_TYPE, 1, "boiler")
                .property(SERIAL, BACnetValue.CharacterString.of("B-1"))
                .writableArrayProperty(CURVE, List.of(new BACnetValue.Real(1f), new BACnetValue.Real(2f)))
                .writableProperty(LIMITS, new BACnetValue.Constructed(0, List.of(new BACnetValue.Context(0,
                        new byte[] {5}))))
                .build());
        server.start();
        clientNode = BACnetNode.builder().dataLink(clientLink).build();
        client = BACnetClient.builder().node(clientNode).build();
        client.connect();
    }

    private <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private BACnetValue read(ObjectIdentifier object, PropertyReference property) throws Exception {
        return await(client.readProperty(DEVICE, object, property));
    }

    private BACnetValue read(ObjectIdentifier object, PropertyIdentifier property) throws Exception {
        return read(object, PropertyReference.of(property));
    }

    private void write(ObjectIdentifier object, PropertyReference property, BACnetValue value) throws Exception {
        await(client.writeProperty(DEVICE, object, property, value));
    }

    private ErrorCode refused(ObjectIdentifier object, PropertyReference property, BACnetValue value) {
        try {
            write(object, property, value);
        } catch (ExecutionException e) {
            return ((BACnetErrorException) e.getCause()).error().errorCode();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("the write was accepted");
    }

    @Test
    @Requirement({"REQ-EXT-001", "REQ-EXT-002", "REQ-EXT-003"})
    void aTransportAndAProprietaryPropertyNeedOnlyTheExportedApi() throws Exception {
        Wire[] wire = Wire.pair();
        start(wire[0], wire[1], w -> true);

        assertThat(read(SETPOINT, SERIAL)).isEqualTo(new BACnetValue.Unsigned(7));
        write(SETPOINT, PropertyReference.of(SERIAL), new BACnetValue.Unsigned(8));
        assertThat(server.property(SETPOINT, SERIAL)).isEqualTo(new BACnetValue.Unsigned(8));
        assertThat(refused(SETPOINT, PropertyReference.of(SERIAL), new BACnetValue.Real(1f)))
                .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
    }

    @Test
    void proprietaryObjectsArraysAndDatatypesAreReadAndWritten() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            start(network.link(new byte[] {1}), network.link(new byte[] {2}), w -> true);

            assertThat(read(BOILER, SERIAL)).isEqualTo(BACnetValue.CharacterString.of("B-1"));
            assertThat(read(BOILER, PropertyReference.of(CURVE, 0))).isEqualTo(new BACnetValue.Unsigned(2));
            write(BOILER, PropertyReference.of(CURVE, 2), new BACnetValue.Real(9f));
            assertThat(read(BOILER, CURVE)).isEqualTo(new BACnetValue.ValueList(List.of(new BACnetValue.Real(1f),
                    new BACnetValue.Real(9f))));
            BACnetValue limits = new BACnetValue.Constructed(0,
                    List.of(new BACnetValue.Context(0, new byte[] {6})));
            write(BOILER, PropertyReference.of(LIMITS), limits);
            assertThat(read(BOILER, LIMITS)).isEqualTo(limits);
            assertThat(read(DEVICE_OBJECT, SITE)).isEqualTo(BACnetValue.CharacterString.of("north"));
            assertThat(((BACnetValue.ValueList) read(DEVICE_OBJECT, PropertyIdentifier.PROPERTY_LIST)).values())
                    .as("Property_List names the added property").contains(new BACnetValue.Enumerated(SITE.value()));

            assertThat(refused(BOILER, PropertyReference.of(SERIAL), BACnetValue.CharacterString.of("x")))
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(refused(DEVICE_OBJECT, PropertyReference.of(SITE), BACnetValue.CharacterString.of("x")))
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(refused(BOILER, PropertyReference.of(CURVE, 0), new BACnetValue.Unsigned(3)))
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(refused(BOILER, PropertyReference.of(CURVE, 3), new BACnetValue.Real(1f)))
                    .isEqualTo(ErrorCode.INVALID_ARRAY_INDEX);
            assertThat(refused(BOILER, PropertyReference.of(CURVE, 1), new BACnetValue.Unsigned(3)))
                    .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
            assertThat(refused(BOILER, PropertyReference.of(CURVE), new BACnetValue.Real(1f)))
                    .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
            assertThat(refused(SETPOINT, PropertyReference.of(SERIAL, 1), new BACnetValue.Unsigned(3)))
                    .isEqualTo(ErrorCode.PROPERTY_IS_NOT_AN_ARRAY);

            List<PropertyResult> all = await(client.readPropertyMultiple(DEVICE,
                    List.of(ReadAccessSpecification.of(BOILER, PropertyIdentifier.ALL))));
            assertThat(all).extracting(r -> r.reference().property()).contains(SERIAL, CURVE, LIMITS,
                    PropertyIdentifier.OBJECT_NAME);
            List<PropertyResult> required = await(client.readPropertyMultiple(DEVICE,
                    List.of(ReadAccessSpecification.of(BOILER, PropertyIdentifier.REQUIRED))));
            assertThat(required).extracting(r -> r.reference().property()).doesNotContain(SERIAL, CURVE);
            assertThat(read(BOILER, PropertyIdentifier.PROPERTY_LIST).toString())
                    .contains("1000", "1001", "1002");
        }
    }

    @Test
    void writesStayDeniedByDefaultAndCustomAddressesAreNotInAnIpAllowList() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            start(network.link(new byte[] {1}), network.link(new byte[] {2}), WritePolicy.denyAll());
            assertThat(refused(SETPOINT, PropertyReference.of(SERIAL), new BACnetValue.Unsigned(1)))
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
        close();
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            start(network.link(new byte[] {1}), network.link(new byte[] {2}),
                    WritePolicy.fromAddresses(List.of(InetAddress.getLoopbackAddress())));
            assertThat(refused(SETPOINT, PropertyReference.of(SERIAL), new BACnetValue.Unsigned(1)))
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(server.property(SETPOINT, SERIAL)).isEqualTo(new BACnetValue.Unsigned(7));
        }
    }

    @Test
    void covReportsAProprietaryProperty() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            start(network.link(new byte[] {1}), network.link(new byte[] {2}), WritePolicy.denyAll());
            BlockingQueue<CovNotification> received = new LinkedBlockingQueue<>();
            client.subscribeCov(DEVICE, SETPOINT, CovOptions.defaults().property(PropertyReference.of(SERIAL)))
                    .subscribe(new Flow.Subscriber<>() {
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
                    });
            assertThat(received.poll(10, TimeUnit.SECONDS)).isNotNull();

            server.setProperty(SETPOINT, SERIAL, new BACnetValue.Unsigned(11));

            CovNotification changed = received.poll(10, TimeUnit.SECONDS);
            assertThat(changed.values()).anySatisfy(v -> assertThat(v.value())
                    .isEqualTo(new BACnetValue.Unsigned(11)));
        }
    }

    @Test
    void theLocalApiAndTheBuildersRefuseWhatCannotWork() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            start(network.link(new byte[] {1}), network.link(new byte[] {2}), WritePolicy.denyAll());
            assertThatThrownBy(() -> server.setProperty(SETPOINT, SERIAL, new BACnetValue.Real(1f)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> server.property(SETPOINT, CURVE)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> server.property(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 99), SERIAL))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> server.setProperty(DEVICE_OBJECT, SERIAL, new BACnetValue.Real(1f)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        BACnetValue one = new BACnetValue.Unsigned(1);
        assertThatThrownBy(() -> LocalObject.proprietary(ObjectType.ANALOG_VALUE, 1, "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.proprietary(ObjectType.of(1024), 1, "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(2, "x").property(PropertyIdentifier.PRESENT_VALUE, one))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.proprietary(BOILER_TYPE, 2, "x")
                .property(PropertyIdentifier.OBJECT_NAME, one)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.proprietary(BOILER_TYPE, 2, "x").property(SERIAL, one)
                .property(SERIAL, one)).isInstanceOf(IllegalArgumentException.class);
        LocalObject.Builder full = LocalObject.proprietary(BOILER_TYPE, 3, "x");
        for (int i = 0; i < LocalObject.MAX_ADDED_PROPERTIES; i++) {
            full.property(PropertyIdentifier.of(2000 + i), one);
        }
        assertThatThrownBy(() -> full.property(SERIAL, one)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BACnetServer.builder().deviceProperty(PropertyIdentifier.DESCRIPTION, one))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().deviceProperty(SITE, one).deviceProperty(SITE, one))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBlockedWritePolicyAndABlockedListenerDoNotStallOtherRequests() throws Exception {
        CountDownLatch policyEntered = new CountDownLatch(1);
        CountDownLatch listenerEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (InMemoryNetwork network = new InMemoryNetwork()) {
            AtomicInteger writes = new AtomicInteger();
            startWith(network.link(new byte[] {1}), network.link(new byte[] {2}), BACnetServer.builder()
                    .writePolicy(w -> {
                        if (writes.incrementAndGet() == 2) {
                            policyEntered.countDown();
                            waitFor(release);
                        }
                        return true;
                    })
                    .writeListener(w -> {
                        listenerEntered.countDown();
                        waitFor(release);
                    }));
            try {
                write(SETPOINT, PropertyReference.of(SERIAL), new BACnetValue.Unsigned(1));
                assertThat(listenerEntered.await(10, TimeUnit.SECONDS)).isTrue();

                // the listener is blocked: the client still gets its answers
                CompletionStage<Void> slow = client.writeProperty(DEVICE, SETPOINT, PropertyReference.of(SERIAL),
                        new BACnetValue.Unsigned(2));
                assertThat(policyEntered.await(10, TimeUnit.SECONDS)).isTrue();
                // and the policy is blocked: a read is answered all the same
                assertThat(read(SETPOINT, SERIAL)).isEqualTo(new BACnetValue.Unsigned(1));

                release.countDown();
                await(slow);
                assertThat(read(SETPOINT, SERIAL)).isEqualTo(new BACnetValue.Unsigned(2));
            } finally {
                release.countDown();
            }
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void thisClassImportsExportedPackagesOnly() throws Exception {
        List<String> exported = List.of("com.monindo.protocol.bacnet", "com.monindo.protocol.bacnet.client",
                "com.monindo.protocol.bacnet.link", "com.monindo.protocol.bacnet.node",
                "com.monindo.protocol.bacnet.server");
        Path source = Path.of("src/test/java/com/monindo/protocol/bacnet/extension/ExtensionPointsTest.java");
        assertThat(Files.readAllLines(source).stream()
                .filter(l -> l.startsWith("import com.monindo.") && !l.endsWith(".kb.Requirement;"))
                .map(l -> l.substring("import ".length(), l.length() - 1))
                .map(n -> n.substring(0, n.lastIndexOf('.')))
                // a nested type is imported from its outer class: cut back to the package
                .map(n -> n.substring(0, Character.isUpperCase(n.charAt(n.lastIndexOf('.') + 1))
                        ? n.lastIndexOf('.') : n.length())))
                .isNotEmpty().allMatch(exported::contains);
    }
}
