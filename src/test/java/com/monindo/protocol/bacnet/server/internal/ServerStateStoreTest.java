package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ListElementPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StoredState;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A server with a state store: commit before acknowledgement, atomic batches, restore (SEC-SRV-011). */
@Timeout(60)
@Requirement("SEC-SRV-011")
class ServerStateStoreTest {

    private static final ObjectIdentifier AI1 = ServerLoopbackTest.AI1;
    private static final ObjectIdentifier AO1 = ServerLoopbackTest.AO1;
    private static final ObjectIdentifier AV1 = ServerLoopbackTest.AV1;
    private static final ObjectIdentifier DEVICE = ServerLoopbackTest.DEVICE_OID;
    private static final ObjectIdentifier EVENT_AV = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 2);
    private static final ObjectIdentifier FILE = ObjectIdentifier.of(ObjectType.FILE, 1);
    private static final ObjectIdentifier LOG = ObjectIdentifier.of(ObjectType.TREND_LOG, 1);
    private static final ObjectIdentifier CUSTOM = ObjectIdentifier.of(ObjectType.of(200), 1);
    private static final PropertyIdentifier SCALAR = PropertyIdentifier.of(1000);
    private static final PropertyIdentifier ARRAY = PropertyIdentifier.of(1001);
    private static final PropertyIdentifier NUMBERS = PropertyIdentifier.of(1002);
    private static final PropertyIdentifier READ_ONLY = PropertyIdentifier.of(1003);
    private static final PropertyReference PV = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
    private static final PropertyReference OOS = PropertyReference.of(PropertyIdentifier.OUT_OF_SERVICE);
    private static final BACnetError BUSY = new BACnetError(ErrorClass.DEVICE, ErrorCode.DEVICE_BUSY);
    private static final BACnetError FAILED = new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM);
    private static final Duration COMMIT_TIMEOUT = Duration.ofMillis(300);

    private final FaultStore store = new FaultStore();
    private final List<RemoteWrite> written = new CopyOnWriteArrayList<>();

    private static BACnetValue real(float f) {
        return new BACnetValue.Real(f);
    }

    private static BACnetValue unsigned(long n) {
        return new BACnetValue.Unsigned(n);
    }

    private static BACnetValue numbers(long... values) {
        return new BACnetValue.ValueList(Arrays.stream(values)
                .<BACnetValue>mapToObj(BACnetValue.Unsigned::new).toList());
    }

    private static void objects(BACnetServer s) {
        s.addObject(LocalObject.analogValue(2, "Evented").writable().presentValue(20f)
                .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100))
                .outOfRange(new LocalObject.OutOfRange(50f, 10f, 1f, true, true, 0)).build());
        s.addObject(LocalObject.file(1, "Config").fileType("text/plain").content(new byte[] {1, 2, 3})
                .maxFileSize(4096).build());
        s.addObject(LocalObject.trendLog(1, "Log").bufferSize(100)
                .logDeviceObjectProperty(AI1, PropertyIdentifier.PRESENT_VALUE).logInterval(Duration.ofMinutes(10)).build());
        s.addObject(LocalObject.proprietary(ObjectType.of(200), 1, "Custom")
                .writableProperty(SCALAR, unsigned(7))
                .writableArrayProperty(ARRAY, List.of(unsigned(1), unsigned(2)))
                .writableProperty(NUMBERS, numbers(1))
                .property(READ_ONLY, unsigned(3))
                .build());
    }

    private Consumer<BACnetServer.Builder> options(Consumer<BACnetServer.Builder> more) {
        return b -> {
            b.stateStore(store).writePolicy(WritePolicy.allowAll()).fileWritePolicy(FileWritePolicy.allowAll())
                    .objectManagementPolicy(ObjectManagementPolicy.allowAll())
                    .listElementPolicy(ListElementPolicy.allowAll()).writeListener(written::add)
                    .limits(ServerLimits.builder().stateCommitTimeout(COMMIT_TIMEOUT).build());
            more.accept(b);
        };
    }

    /** A running server with the store, once what it writes at start is stored. */
    private LoopbackPair start(Consumer<BACnetServer.Builder> more) throws Exception {
        LoopbackPair p = LoopbackPair.start(options(more), ServerStateStoreTest::objects);
        until(() -> store.holds(ServerLoopbackTest.DEVICE_OID));
        return p;
    }

    private LoopbackPair start() throws Exception {
        return start(b -> { });
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("condition not reached");
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier object, PropertyIdentifier property)
            throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, object, PropertyReference.of(property)));
    }

    private static CompletableFuture<Void> write(LoopbackPair p, ObjectIdentifier object, PropertyReference property,
                                                 BACnetValue value) {
        return p.client.writeProperty(ServerLoopbackTest.DEVICE, object, property, value).toCompletableFuture();
    }

    private static void send(ServerWireTest.Probe probe, LoopbackPair p, int invokeId, int service, byte[] params)
            throws Exception {
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, true, 0, LoopbackPair.MAX_APDU_1476,
                invokeId, 0, 0, service, params);
        probe.send(Frames.unicast(BACnetAddress.ip(p.server.localAddress()), true, c), p.server.localAddress());
    }

    private static byte[] writeAv1(float value) {
        return PropertyCodec.encodeWriteProperty(AV1, PV, real(value), null, 64);
    }

    private static PropertyValue value(PropertyIdentifier property, BACnetValue value) {
        return new PropertyValue(PropertyReference.of(property), value, null);
    }

    private static ErrorCodec.ErrorInfo error(Apdu apdu) throws Exception {
        assertThat(apdu).isInstanceOf(Apdu.Error.class);
        Apdu.Error e = (Apdu.Error) apdu;
        return ErrorCodec.decodeError(e.serviceChoice(), e.parameters(), DecodeLimits.DEFAULT);
    }

    // ---- commit before acknowledgement --------------------------------------------------------------------------

    @Test
    void nothingIsVisibleOrAcknowledgedBeforeTheCommit() throws Exception {
        try (LoopbackPair p = start(); ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            probe.assertSilent(Duration.ofMillis(100));
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(21f));
            assertThat(written).isEmpty();
            assertThat(p.server.statistics().writesAccepted()).isZero();
            store.release();
            assertThat(probe.next()).isInstanceOf(Apdu.SimpleAck.class);
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(25f));
            until(() -> written.size() == 1);
            assertThat(store.holds(AV1)).isTrue();
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
        }
    }

    @Test
    void aFailedCommitAppliesNothingOfAnyService() throws Exception {
        try (LoopbackPair p = start()) {
            ObjectIdentifier created = await(p.client.createObject(ServerLoopbackTest.DEVICE,
                    ObjectType.ANALOG_VALUE, List.of()));
            BACnetValue revision = read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION);
            written.clear();
            long accepted = p.server.statistics().writesAccepted();
            store.fail = true;

            assertThat(errorOf(write(p, AV1, PV, real(25f)))).isEqualTo(FAILED);
            assertThat(errorOf(p.client.writePropertyMultiple(ServerLoopbackTest.DEVICE, List.of(
                    new WriteAccessSpecification(AV1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(26f)))),
                    new WriteAccessSpecification(CUSTOM, List.of(value(SCALAR, unsigned(8))))))))
                    .isEqualTo(FAILED);
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, CUSTOM,
                    PropertyReference.of(NUMBERS), numbers(2)))).isEqualTo(FAILED);
            assertThat(errorOf(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.BINARY_VALUE,
                    List.of()))).isEqualTo(FAILED);
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, created))).isEqualTo(FAILED);
            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE, -1, new byte[] {4})))
                    .isEqualTo(FAILED);

            assertThat(p.server.presentValue(AV1)).isEqualTo(real(21f));
            assertThat(p.server.property(CUSTOM, SCALAR)).isEqualTo(unsigned(7));
            assertThat(p.server.property(CUSTOM, NUMBERS)).isEqualTo(numbers(1));
            assertThat(p.server.objects()).contains(created)
                    .doesNotContain(ObjectIdentifier.of(ObjectType.BINARY_VALUE, 0));
            assertThat(p.server.fileContent(FILE)).containsExactly(1, 2, 3);
            assertThat(read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION)).isEqualTo(revision);
            assertThat(written).isEmpty();
            assertThat(p.server.statistics().writesAccepted()).isEqualTo(accepted);
            assertThat(p.server.statistics().fileWritesAccepted()).isZero();
            assertThat(p.server.statistics().stateStoreFailures()).isGreaterThanOrEqualTo(6);

            // The store recovers: the live state is written again and requests are served.
            store.fail = false;
            await(write(p, AV1, PV, real(27f)));
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(27f));
        }
    }

    @Test
    void oneRequestIsOneBatchAndTheSuccessfulPrefixIsTheBatch() throws Exception {
        List<WriteAccessSpecification> specs = List.of(
                new WriteAccessSpecification(AV1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(25f)))),
                new WriteAccessSpecification(CUSTOM, List.of(value(SCALAR, unsigned(8)))),
                new WriteAccessSpecification(AI1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(1f)))),
                new WriteAccessSpecification(AO1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(2f)))));
        byte[] params = PropertyCodec.encodeWritePropertyMultiple(specs, null, 256);
        try (LoopbackPair p = start(); ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            int before = store.batches.size();
            store.fail = true;
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY_MULTIPLE, params);
            ErrorCodec.ErrorInfo info = error(probe.next());
            assertThat(info.error()).isEqualTo(FAILED);
            assertThat(info.firstFailedWrite().object()).isEqualTo(AV1); // nothing applied: the first element
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(21f));
            store.fail = false;
            until(() -> store.batches.size() > before + 1); // the live state is written again

            int again = store.batches.size();
            send(probe, p, 2, ServiceChoice.WRITE_PROPERTY_MULTIPLE, params);
            info = error(probe.next());
            assertThat(info.firstFailedWrite().object()).isEqualTo(AI1);
            assertThat(store.batches.get(again).saves()).extracting(StoredState::object)
                    .containsExactlyInAnyOrder(AV1, CUSTOM);
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(25f));
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(0f));
        }
    }

    @Test
    void aWriteRefusedByThePolicyEndsTheBatch() throws Exception {
        try (LoopbackPair p = start(b -> b.writePolicy(w -> !w.object().equals(AO1)))) {
            assertThat(errorOf(p.client.writePropertyMultiple(ServerLoopbackTest.DEVICE, List.of(
                    new WriteAccessSpecification(AV1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(25f)))),
                    new WriteAccessSpecification(AO1, List.of(value(PropertyIdentifier.PRESENT_VALUE, real(2f))))))))
                    .isEqualTo(new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED));
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(25f));
            assertThat(p.server.statistics().writesDenied()).isEqualTo(1);
            assertThat(p.server.statistics().writesAccepted()).isEqualTo(1);
        }
    }

    @Test
    @Requirement("SEC-SRV-001")
    void writesStayDeniedByDefaultWithAStore() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> b.stateStore(store), s -> { })) {
            assertThat(errorOf(write(p, AV1, PV, real(25f))))
                    .isEqualTo(new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED));
            assertThat(store.holds(AV1)).isFalse();
        }
    }

    @Test
    void covNotificationsFollowTheCommit() throws Exception {
        try (LoopbackPair p = start()) {
            p.client.subscribeCov(ServerLoopbackTest.DEVICE, AV1).subscribe(new Flow.Subscriber<Object>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(Object notification) {
                    // counted by the server
                }

                @Override
                public void onError(Throwable failure) {
                    throw new AssertionError(failure);
                }

                @Override
                public void onComplete() {
                    // the client closed
                }
            });
            until(() -> p.server.statistics().covNotificationsSent() == 1);
            store.fail = true;
            assertThat(errorOf(write(p, AV1, PV, real(25f)))).isEqualTo(FAILED);
            assertThat(p.server.statistics().covNotificationsSent()).isEqualTo(1);
            store.fail = false;
            store.hang();
            CompletableFuture<Void> pending = write(p, AV1, PV, real(26f));
            store.awaitHeld();
            assertThat(p.server.statistics().covNotificationsSent()).isEqualTo(1);
            store.release();
            await(pending);
            until(() -> p.server.statistics().covNotificationsSent() == 2);
        }
    }

    // ---- slow and hanging stores --------------------------------------------------------------------------------

    @Test
    void aLateSuccessIsPublishedAndAcknowledged() throws Exception {
        try (LoopbackPair p = start(b -> b.apduTimeout(Duration.ofSeconds(5)));
                ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            probe.assertSilent(COMMIT_TIMEOUT.multipliedBy(2));
            assertThat(p.server.statistics().stateStoreFailures()).isEqualTo(1);
            // Reads go on, later writes are refused at once, a retransmission is ignored.
            assertThat(read(p, AV1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(real(21f));
            long asked = System.nanoTime();
            assertThat(errorOf(write(p, AO1, PV, real(2f)))).isEqualTo(BUSY);
            assertThat(errorOf(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.BINARY_VALUE,
                    List.of()))).isEqualTo(BUSY);
            assertThat(errorOf(p.client.deleteObject(ServerLoopbackTest.DEVICE, AV1))).isEqualTo(BUSY);
            assertThat(errorOf(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE, -1, new byte[] {4})))
                    .isEqualTo(BUSY);
            assertThat(errorOf(p.client.addListElement(ServerLoopbackTest.DEVICE, CUSTOM,
                    PropertyReference.of(NUMBERS), numbers(2)))).isEqualTo(BUSY);
            assertThat(Duration.ofNanos(System.nanoTime() - asked)).isLessThan(Duration.ofSeconds(2));
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            probe.assertSilent(Duration.ofMillis(100));
            assertThat(p.server.statistics().duplicateRequests()).isEqualTo(1);

            store.release();
            assertThat(probe.next()).isInstanceOf(Apdu.SimpleAck.class);
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(25f));
            until(() -> written.size() == 1);
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            assertThat(probe.next()).isInstanceOf(Apdu.SimpleAck.class); // replayed from the cache
            await(write(p, AO1, PV, real(2f)));
        }
    }

    @Test
    void aLateFailureIsAnsweredWithTheError() throws Exception {
        try (LoopbackPair p = start(b -> b.apduTimeout(Duration.ofSeconds(5)));
                ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            probe.assertSilent(COMMIT_TIMEOUT.multipliedBy(2));
            store.fail = true;
            store.release();
            assertThat(error(probe.next()).error()).isEqualTo(FAILED);
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(21f));
            assertThat(written).isEmpty();
            assertThat(p.server.statistics().stateStoreFailures()).isEqualTo(1);
        }
    }

    @Test
    void noLateAnswerOnceTheInvokeIdServesAnotherRequest() throws Exception {
        try (LoopbackPair p = start(b -> b.apduTimeout(Duration.ofSeconds(5)));
                ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            probe.assertSilent(COMMIT_TIMEOUT.multipliedBy(2));
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(26f));
            assertThat(error(probe.next()).error()).isEqualTo(BUSY);
            store.release();
            until(() -> p.server.presentValue(AV1).equals(real(25f)));
            probe.assertSilent(Duration.ofMillis(300));
        }
    }

    @Test
    void closeReturnsWhileTheStoreHangsAndPublishesNothing() throws Exception {
        LoopbackPair p = start();
        try (ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.ignoreInterrupt = true;
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            p.server.updatePresentValue(AV1, real(22f));
            long asked = System.nanoTime();
            p.close();
            assertThat(Duration.ofNanos(System.nanoTime() - asked)).isLessThan(Duration.ofSeconds(5));
            store.release();
            until(() -> store.holds(AV1));
            Thread.sleep(100);
            assertThat(written).isEmpty();
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(22f));
        } finally {
            store.release();
            p.close();
        }
    }

    // ---- local changes ------------------------------------------------------------------------------------------

    @Test
    void localCallsDoNotWaitAndWinOverAPendingWrite() throws Exception {
        try (LoopbackPair p = start()) {
            store.hang();
            CompletableFuture<Void> pending = p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, real(40f),
                    Priority.of(8)).toCompletableFuture();
            store.awaitHeld();
            p.server.command(AO1, real(60f), Priority.of(8));
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(60f));
            store.release();
            await(pending); // the write is ordered before the local change, and still acknowledged
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(60f));
            until(() -> restored(AO1).equals(real(60f)));

            // a local change to another field does not hide the write
            store.hang();
            pending = p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, real(30f), Priority.of(4))
                    .toCompletableFuture();
            store.awaitHeld();
            p.server.command(AO1, real(70f), Priority.of(10));
            store.release();
            await(pending);
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(30f));
        }
    }

    /** What a new server would give as Present_Value of {@code id} from the store. */
    private BACnetValue restored(ObjectIdentifier id) {
        FaultStore copy = new FaultStore();
        synchronized (store) {
            copy.states.putAll(store.states);
        }
        try (LoopbackPair p = LoopbackPair.start(b -> b.stateStore(copy), ServerStateStoreTest::objects)) {
            return p.server.presentValue(id);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void localChangesWinOverPendingFileDeleteAndOutOfServiceRequests() throws Exception {
        try (LoopbackPair p = start()) {
            store.hang();
            CompletableFuture<Long> file = p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE, 0,
                    new byte[] {9}).toCompletableFuture();
            store.awaitHeld();
            p.server.setFileContent(FILE, new byte[] {5, 5});
            store.release();
            await(file);
            assertThat(p.server.fileContent(FILE)).containsExactly(5, 5);

            store.hang();
            CompletableFuture<Void> oos = write(p, AI1, OOS, new BACnetValue.Bool(true));
            store.awaitHeld();
            p.server.setOutOfService(AI1, false);
            store.release();
            await(oos);
            assertThat(p.server.outOfService(AI1)).isFalse();

            store.hang();
            CompletableFuture<Void> delete = p.client.deleteObject(ServerLoopbackTest.DEVICE, AV1)
                    .toCompletableFuture();
            store.awaitHeld();
            assertThat(p.server.objects()).contains(AV1); // readable until the commit
            assertThat(p.server.removeObject(AV1)).isTrue();
            p.server.addObject(LocalObject.analogValue(1, "Setpoint").writable().presentValue(11f).build());
            store.release();
            await(delete);
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(11f)); // added again: the delete came first
        }
    }

    @Test
    void aCreationBeingCommittedKeepsItsIdentifierNameAndSlot() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxObjects(11)
                .stateCommitTimeout(Duration.ofSeconds(2)).build()))) {
            store.hang();
            ObjectIdentifier wanted = ObjectIdentifier.of(ObjectType.BINARY_VALUE, 9);
            CompletableFuture<ObjectIdentifier> created = p.client.createObject(ServerLoopbackTest.DEVICE, wanted,
                    List.of(value(PropertyIdentifier.OBJECT_NAME, BACnetValue.CharacterString.of("reserved"))))
                    .toCompletableFuture();
            store.awaitHeld();
            assertThat(p.server.objects()).doesNotContain(wanted);
            assertThatThrownBy(() -> p.server.addObject(LocalObject.binaryValue(9, "other").build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.addObject(LocalObject.binaryValue(8, "reserved").build()))
                    .isInstanceOf(IllegalArgumentException.class);
            // 10 objects are held: the 11th is reserved, so the database is full.
            assertThatThrownBy(() -> p.server.addObject(LocalObject.binaryValue(8, "one more").build()))
                    .isInstanceOf(IllegalStateException.class);
            store.release();
            assertThat(await(created)).isEqualTo(wanted);
            assertThat(p.server.objects()).contains(wanted);
        }
    }

    @Test
    void localChangesAreWrittenBehindAndTriedAgainAfterAFailure() throws Exception {
        try (LoopbackPair p = start()) {
            store.fail = true;
            p.server.command(AO1, real(33f), Priority.of(8));
            until(() -> p.server.statistics().stateStoreFailures() >= 1);
            assertThat(store.holds(AO1)).isFalse();
            store.fail = false;
            until(() -> store.holds(AO1));
            assertThat(restored(AO1)).isEqualTo(real(33f));

            p.server.removeObject(AO1);
            until(() -> !store.holds(AO1));
            // Measured values and properties that are not writable are never stored.
            int before = store.commits.get();
            p.server.updatePresentValue(AI1, real(99f));
            p.server.setProperty(CUSTOM, READ_ONLY, unsigned(4));
            p.server.setReliability(AI1, 1);
            Thread.sleep(1_500);
            assertThat(store.commits.get()).isEqualTo(before);
        }
    }

    @Test
    void anObjectRemovedWhileItsStateIsWrittenDoesNotComeBack() throws Exception {
        try (LoopbackPair p = start()) {
            int before = store.commits.get();
            store.hang();
            p.server.command(AO1, real(33f), Priority.of(8));
            store.awaitHeld();
            p.server.removeObject(AO1); // the first state of AO1 is on its way to the store
            store.release();
            until(() -> store.commits.get() >= before + 2 && !store.holds(AO1));
        }
    }

    @Test
    void aStateTooLargeToBeLoadedAgainIsNotStored() throws Exception {
        try (LoopbackPair p = start()) {
            p.server.setProperty(CUSTOM, SCALAR, unsigned(5));
            until(() -> store.holds(CUSTOM));
            p.server.addObject(LocalObject.proprietary(ObjectType.of(200), 2, "Big")
                    .writableProperty(SCALAR, unsigned(1))
                    .writableProperty(NUMBERS, new BACnetValue.OctetString(new byte[0])).build());
            ObjectIdentifier big = ObjectIdentifier.of(ObjectType.of(200), 2);
            p.server.setProperty(big, NUMBERS, new BACnetValue.OctetString(new byte[(1 << 20) + (1 << 20)]));
            until(() -> p.server.statistics().stateStoreFailures() >= 1);
            assertThat(store.holds(big)).isFalse();
            assertThat(errorOf(write(p, big, PropertyReference.of(SCALAR), unsigned(2)))).isEqualTo(FAILED);
            assertThat(p.server.property(big, SCALAR)).isEqualTo(unsigned(1));
        }
    }

    // ---- restart ------------------------------------------------------------------------------------------------

    @Test
    void whatWasChangedSurvivesARestart() throws Exception {
        ObjectIdentifier analog;
        ObjectIdentifier multiState = ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 7);
        BACnetValue revision;
        BACnetValue modified;
        BACnetValue limits = new BACnetValue.BitString(false, true);
        byte[] large = new byte[1_200];
        Arrays.fill(large, (byte) 4);
        BACnetValue start = ServerValues.optionalDateTime(LocalDateTime.of(2026, 1, 1, 8, 0));
        try (LoopbackPair p = start()) {
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, real(40f), Priority.of(8)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, real(41f), Priority.of(16)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, BACnetValue.Null.INSTANCE,
                    Priority.of(16)));
            await(write(p, AV1, PV, real(25f)));
            await(write(p, AI1, OOS, new BACnetValue.Bool(true)));
            await(write(p, AI1, PV, real(99f))); // an input: not stored
            // High_Limit below the configured Low_Limit once Low_Limit moved: restored in any order.
            await(write(p, EVENT_AV, PropertyReference.of(PropertyIdentifier.LOW_LIMIT), real(1f)));
            await(write(p, EVENT_AV, PropertyReference.of(PropertyIdentifier.HIGH_LIMIT), real(5f)));
            await(write(p, EVENT_AV, PropertyReference.of(PropertyIdentifier.DEADBAND), real(2f)));
            await(write(p, EVENT_AV, PropertyReference.of(PropertyIdentifier.LIMIT_ENABLE), limits));
            await(write(p, EVENT_AV, PropertyReference.of(PropertyIdentifier.TIME_DELAY), unsigned(30)));
            await(write(p, CUSTOM, PropertyReference.of(SCALAR), unsigned(8)));
            await(write(p, CUSTOM, PropertyReference.of(ARRAY, 2), unsigned(9)));
            await(p.client.addListElement(ServerLoopbackTest.DEVICE, CUSTOM, PropertyReference.of(NUMBERS),
                    numbers(2, 3)));
            await(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE, -1, large));
            p.server.setProperty(CUSTOM, READ_ONLY, unsigned(4)); // not writable: not stored
            await(write(p, FILE, PropertyReference.of(PropertyIdentifier.ARCHIVE), new BACnetValue.Bool(false)));
            modified = read(p, FILE, PropertyIdentifier.MODIFICATION_DATE);
            await(write(p, LOG, PropertyReference.of(PropertyIdentifier.STOP_WHEN_FULL), new BACnetValue.Bool(true)));
            await(write(p, LOG, PropertyReference.of(PropertyIdentifier.BUFFER_SIZE), unsigned(50)));
            await(write(p, LOG, PropertyReference.of(PropertyIdentifier.LOG_INTERVAL), unsigned(6_000)));
            await(write(p, LOG, PropertyReference.of(PropertyIdentifier.START_TIME), start));
            await(write(p, LOG, PropertyReference.of(PropertyIdentifier.ENABLE), new BACnetValue.Bool(false)));
            analog = await(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.ANALOG_VALUE, List.of(
                    value(PropertyIdentifier.OBJECT_NAME, BACnetValue.CharacterString.of("remote")),
                    value(PropertyIdentifier.PRESENT_VALUE, real(4.5f)),
                    value(PropertyIdentifier.UNITS, new BACnetValue.Enumerated(62)),
                    value(PropertyIdentifier.COV_INCREMENT, real(0.5f)),
                    value(PropertyIdentifier.DESCRIPTION, BACnetValue.CharacterString.of("made remotely")))));
            await(p.client.createObject(ServerLoopbackTest.DEVICE, multiState,
                    List.of(value(PropertyIdentifier.NUMBER_OF_STATES, unsigned(4)),
                            value(PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Bool(true)))));
            await(p.client.deleteObject(ServerLoopbackTest.DEVICE, ServerLoopbackTest.BI1));
            revision = read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION);
        }
        written.clear();
        try (LoopbackPair p = start()) {
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(40f));
            assertThat(read(p, AO1, PropertyIdentifier.CURRENT_COMMAND_PRIORITY)).isEqualTo(unsigned(8));
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(25f));
            assertThat(p.server.outOfService(AI1)).isTrue();
            assertThat(p.server.presentValue(AI1)).isEqualTo(real(12.5f));
            assertThat(read(p, EVENT_AV, PropertyIdentifier.LOW_LIMIT)).isEqualTo(real(1f));
            assertThat(read(p, EVENT_AV, PropertyIdentifier.HIGH_LIMIT)).isEqualTo(real(5f));
            assertThat(read(p, EVENT_AV, PropertyIdentifier.DEADBAND)).isEqualTo(real(2f));
            assertThat(read(p, EVENT_AV, PropertyIdentifier.LIMIT_ENABLE)).isEqualTo(limits);
            assertThat(read(p, EVENT_AV, PropertyIdentifier.TIME_DELAY)).isEqualTo(unsigned(30));
            assertThat(p.server.property(CUSTOM, SCALAR)).isEqualTo(unsigned(8));
            assertThat(p.server.property(CUSTOM, ARRAY)).isEqualTo(numbers(1, 9));
            assertThat(p.server.property(CUSTOM, NUMBERS)).isEqualTo(numbers(1, 2, 3));
            assertThat(p.server.fileContent(FILE)).startsWith(1, 2, 3).endsWith(large).hasSize(3 + large.length);
            assertThat(p.server.property(CUSTOM, READ_ONLY)).isEqualTo(unsigned(3));
            assertThat(read(p, FILE, PropertyIdentifier.MODIFICATION_DATE)).isEqualTo(modified);
            assertThat(read(p, FILE, PropertyIdentifier.ARCHIVE)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, LOG, PropertyIdentifier.ENABLE)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, LOG, PropertyIdentifier.STOP_WHEN_FULL)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, LOG, PropertyIdentifier.BUFFER_SIZE)).isEqualTo(unsigned(50));
            assertThat(read(p, LOG, PropertyIdentifier.LOG_INTERVAL)).isEqualTo(unsigned(6_000));
            assertThat(read(p, LOG, PropertyIdentifier.START_TIME)).isEqualTo(start);
            assertThat(read(p, LOG, PropertyIdentifier.RECORD_COUNT)).as("buffer-purged and log-disabled")
                    .isEqualTo(unsigned(2));
            assertThat(read(p, analog, PropertyIdentifier.OBJECT_NAME))
                    .isEqualTo(BACnetValue.CharacterString.of("remote"));
            assertThat(read(p, analog, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(real(4.5f));
            assertThat(read(p, analog, PropertyIdentifier.UNITS)).isEqualTo(new BACnetValue.Enumerated(62));
            assertThat(read(p, analog, PropertyIdentifier.COV_INCREMENT)).isEqualTo(real(0.5f));
            assertThat(read(p, analog, PropertyIdentifier.DESCRIPTION))
                    .isEqualTo(BACnetValue.CharacterString.of("made remotely"));
            assertThat(read(p, multiState, PropertyIdentifier.NUMBER_OF_STATES)).isEqualTo(unsigned(4));
            assertThat(p.server.outOfService(multiState)).isTrue();
            assertThat(p.server.objects()).doesNotContain(ServerLoopbackTest.BI1);
            assertThat(read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION)).isEqualTo(revision);
            assertThat(written).isEmpty();
            assertThat(p.server.statistics().stateStoreFailures()).isZero();

            await(p.client.deleteObject(ServerLoopbackTest.DEVICE, analog));
            assertThat(store.holds(analog)).isFalse();
        }
        // Another configuration: Database_Revision moves, and a local object replaces a tombstone.
        BACnetValue after;
        try (LoopbackPair p = start()) {
            after = read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION);
            p.server.addObject(LocalObject.binaryInput(1, "Alarm contact").build()); // as BI1, after start()
            until(() -> !store.holds(ServerLoopbackTest.BI1));
        }
        try (LoopbackPair p = LoopbackPair.start(options(b -> { }), s -> {
            objects(s);
            s.addObject(LocalObject.binaryValue(30, "new in this release").build());
        })) {
            assertThat(p.server.objects()).contains(ServerLoopbackTest.BI1);
            assertThat(((BACnetValue.Unsigned) read(p, DEVICE, PropertyIdentifier.DATABASE_REVISION)).value())
                    .isEqualTo(((BACnetValue.Unsigned) after).value() + 2);
        }
    }

    @Test
    void anObjectCreatedInPlaceOfADeletedOneStaysUntilDeletedToo() throws Exception {
        try (LoopbackPair p = start()) {
            await(p.client.deleteObject(ServerLoopbackTest.DEVICE, AV1));
            await(p.client.createObject(ServerLoopbackTest.DEVICE, AV1,
                    List.of(value(PropertyIdentifier.PRESENT_VALUE, real(77f)))));
        }
        try (LoopbackPair p = start()) {
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(77f));
            await(p.client.deleteObject(ServerLoopbackTest.DEVICE, AV1));
        }
        try (LoopbackPair p = start()) {
            assertThat(p.server.objects()).doesNotContain(AV1);
        }
    }

    @Test
    void badStoredStatesAreLeftOutAndTheRestIsRestored() throws Exception {
        try (LoopbackPair p = start()) {
            await(write(p, AV1, PV, real(25f)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AO1, PV, real(40f), Priority.of(8)));
            await(write(p, CUSTOM, PropertyReference.of(SCALAR), unsigned(8)));
            await(p.client.atomicWriteFile(ServerLoopbackTest.DEVICE, FILE, -1, new byte[] {4}));
            await(p.client.createObject(ServerLoopbackTest.DEVICE, ObjectType.ANALOG_VALUE, List.of()));
        }
        Map<ObjectIdentifier, byte[]> good;
        synchronized (store) {
            good = new java.util.LinkedHashMap<>(store.states);
        }
        store.states.put(AV1, new byte[] {9, 9, 9}); // unknown version
        store.states.put(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 500), good.get(AO1)); // not configured
        store.states.put(AI1, good.get(AV1)); // a Present_Value on an input
        store.states.put(FILE, new byte[1 << 22]); // larger than any state
        try (LoopbackPair p = start()) {
            assertThat(p.server.presentValue(AO1)).isEqualTo(real(40f));
            assertThat(p.server.presentValue(AV1)).isEqualTo(real(21f));
            assertThat(p.server.presentValue(AI1)).isEqualTo(real(12.5f));
            assertThat(p.server.fileContent(FILE)).containsExactly(1, 2, 3);
            assertThat(p.server.statistics().stateStoreFailures()).isEqualTo(4);
        }
        // Damaged octets never stop the start.
        Random random = new Random(69);
        for (int round = 0; round < 40; round++) {
            FaultStore damaged = new FaultStore();
            for (Map.Entry<ObjectIdentifier, byte[]> e : good.entrySet()) {
                byte[] s = e.getValue().clone();
                for (int i = 0; i <= random.nextInt(4); i++) {
                    s[random.nextInt(s.length)] = (byte) random.nextInt(256);
                }
                damaged.states.put(e.getKey(), random.nextInt(5) == 0
                        ? Arrays.copyOf(s, random.nextInt(s.length)) : s);
            }
            try (LoopbackPair p = LoopbackPair.start(b -> b.stateStore(damaged), ServerStateStoreTest::objects)) {
                assertThat(p.server.isRunning()).isTrue();
            }
        }
    }

    @Test
    @Requirement("SEC-SRV-004")
    void aStoreThatCannotBeLoadedStopsTheStart() throws Exception {
        Consumer<BACnetServer.Builder> small = options(b -> b.limits(ServerLimits.builder().maxObjects(2).build()));
        for (int i = 0; i < 6; i++) { // more than two states for each possible object, and the Device
            store.states.put(ObjectIdentifier.of(ObjectType.BINARY_VALUE, i), new byte[] {1});
        }
        assertThatThrownBy(() -> LoopbackPair.start(small, s -> { })).isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(UncheckedIOException.class); // populate() passes the object limit first
        BACnetServer.Builder b = BACnetServer.builder().device(1, "d").vendor(999, "v")
                .bindAddress(java.net.InetAddress.getLoopbackAddress()).port(0).announceOnStart(false);
        small.accept(b);
        try (BACnetServer server = b.build()) {
            assertThatThrownBy(server::start).isInstanceOf(UncheckedIOException.class);
            assertThat(server.isRunning()).isFalse();
            store.states.clear();
            store.failLoad = true;
            assertThatThrownBy(server::start).isInstanceOf(UncheckedIOException.class);
            store.failLoad = false;
            server.start();
            assertThat(server.isRunning()).isTrue();
        }
    }

    // ---- device management --------------------------------------------------------------------------------------

    @Test
    @Requirement("SEC-SECRET-001")
    void reinitializeWritesPendingChangesFirstAndNoPasswordIsStored() throws Exception {
        char[] password = "s3cret-pw".toCharArray();
        CompletableFuture<Boolean> storedAtRestart = new CompletableFuture<>();
        try (LoopbackPair p = start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll())
                .deviceControlPassword(password)
                .reinitializeHandler(r -> storedAtRestart.complete(store.holds(AO1))))) {
            await(p.client.deviceCommunicationControl(ServerLoopbackTest.DEVICE, CommunicationState.ENABLED, null,
                    password.clone()));
            p.server.command(AO1, real(33f), Priority.of(8));
            await(p.client.reinitializeDevice(ServerLoopbackTest.DEVICE, ReinitializedState.WARMSTART,
                    password.clone()));
            assertThat(storedAtRestart.get(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
        String needle = new String("s3cret-pw".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        for (StateBatch batch : store.batches) {
            for (StoredState s : batch.saves()) {
                assertThat(new String(s.state(), StandardCharsets.ISO_8859_1)).doesNotContain(needle);
            }
        }
    }

    @Test
    void factoryDefaultsEraseTheStore() throws Exception {
        try (LoopbackPair p = start()) {
            await(write(p, AV1, PV, real(25f)));
            p.server.resetToFactoryDefaults();
            assertThat(store.erased.get()).isEqualTo(1);
            assertThat(store.states).isEmpty();
            assertThat(p.server.isRunning()).isFalse();
        }
    }

    @Test
    void factoryDefaultsReportACommitStillRunning() throws Exception {
        try (LoopbackPair p = start(); ServerWireTest.Probe probe = new ServerWireTest.Probe()) {
            store.ignoreInterrupt = true;
            store.hang();
            send(probe, p, 1, ServiceChoice.WRITE_PROPERTY, writeAv1(25f));
            store.awaitHeld();
            assertThatThrownBy(p.server::resetToFactoryDefaults).isInstanceOf(java.io.IOException.class);
            assertThat(store.erased.get()).isEqualTo(1);
        } finally {
            store.release();
        }
    }

    @Test
    void storedStatesAreCopiedAndTheirOctetsNeverPrinted() {
        byte[] octets = {1, 2, 3};
        StoredState s = new StoredState(AV1, octets);
        octets[0] = 9;
        s.state()[1] = 9;
        assertThat(s.state()).containsExactly(1, 2, 3);
        assertThat(s).isEqualTo(new StoredState(AV1, new byte[] {1, 2, 3}))
                .hasSameHashCodeAs(new StoredState(AV1, new byte[] {1, 2, 3}))
                .isNotEqualTo(new StoredState(AO1, new byte[] {1, 2, 3}));
        assertThat(s.toString()).contains("3 octets").doesNotContain("[1");
        StateBatch batch = new StateBatch(new ArrayList<>(List.of(s)), new java.util.HashSet<>(Set.of(AO1)));
        assertThatThrownBy(() -> batch.saves().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> batch.removes().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void theCommitTimeoutHasARange() {
        assertThat(ServerLimits.defaults().stateCommitTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThatThrownBy(() -> ServerLimits.builder().stateCommitTimeout(Duration.ofMillis(99)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().stateCommitTimeout(Duration.ofSeconds(61)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
