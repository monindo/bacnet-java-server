package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.ServerLoopbackTest.AO1;
import static com.monindo.protocol.bacnet.server.internal.ServerLoopbackTest.AV1;
import static com.monindo.protocol.bacnet.server.internal.ServerLoopbackTest.DEVICE;
import static com.monindo.protocol.bacnet.server.internal.ServerLoopbackTest.DEVICE_OID;
import static com.monindo.protocol.bacnet.server.internal.ServerLoopbackTest.MSV1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WriteHandler;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A write handler that the server waits for before it applies and answers a write (SEC-SRV-012). */
@Timeout(30)
@Requirement("SEC-SRV-012")
class ServerWriteHandlerTest {

    private static final PropertyReference PV = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
    private static final BACnetError OPERATIONAL = new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM);
    private static final BACnetError OUT_OF_RANGE = new BACnetError(ErrorClass.PROPERTY,
            ErrorCode.VALUE_OUT_OF_RANGE);

    /** Records each write it is asked about, and answers with {@code outcome}. */
    private static final class Recorder implements WriteHandler {
        final List<RemoteWrite> asked = new CopyOnWriteArrayList<>();
        final Function<RemoteWrite, CompletionStage<Optional<BACnetError>>> outcome;

        Recorder(Function<RemoteWrite, CompletionStage<Optional<BACnetError>>> outcome) {
            this.outcome = outcome;
        }

        @Override
        public CompletionStage<Optional<BACnetError>> handle(RemoteWrite write) {
            asked.add(write);
            return outcome.apply(write);
        }
    }

    /** The server of the running test, for a handler that reads it; set once the pair has started. */
    private final AtomicReference<BACnetServer> running = new AtomicReference<>();

    private static Recorder accepting() {
        return new Recorder(w -> CompletableFuture.completedFuture(Optional.empty()));
    }

    private static LoopbackPair start(WriteHandler handler, Consumer<BACnetServer.Builder> more) throws Exception {
        return LoopbackPair.start(b -> {
            b.writePolicy(WritePolicy.allowAll()).writeHandler(handler);
            more.accept(b);
        }, s -> { });
    }

    private static BACnetError errorOf(CompletionStage<?> stage) {
        try {
            LoopbackPair.await(stage);
        } catch (BACnetErrorException e) {
            return e.error();
        } catch (Exception e) {
            throw new AssertionError("expected an Error PDU, got " + e, e);
        }
        throw new AssertionError("expected an Error PDU, got success");
    }

    @Test
    void anAcceptedWriteIsAppliedAfterTheHandler() throws Exception {
        List<RemoteWrite> listened = new CopyOnWriteArrayList<>();
        AtomicInteger seenBefore = new AtomicInteger(-1);
        Recorder handler = new Recorder(w -> CompletableFuture.completedFuture(Optional.empty()));
        try (LoopbackPair p = start(w -> {
            // The handler runs before the write is applied: Present_Value still has its value before.
            seenBefore.set(Math.round(((BACnetValue.Real) running.get().presentValue(AO1)).value()));
            return handler.handle(w);
        }, b -> b.writeListener(listened::add))) {
            running.set(p.server);
            LoopbackPair.await(p.client.writeProperty(DEVICE, AO1, PV, new BACnetValue.Real(40f), Priority.of(8)));
            assertThat(p.server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(40f));
            assertThat(seenBefore.get()).isZero();
            assertThat(handler.asked).singleElement().satisfies(w -> {
                assertThat(w.object()).isEqualTo(AO1);
                assertThat(w.value()).isEqualTo(new BACnetValue.Real(40f));
                assertThat(w.priority()).isEqualTo(Priority.of(8));
                assertThat(w.requester().getAddress()).isEqualTo(InetAddress.getLoopbackAddress());
            });
            for (int i = 0; i < 100 && listened.isEmpty(); i++) {
                Thread.sleep(20);
            }
            assertThat(listened).singleElement().isSameAs(handler.asked.get(0));
            assertThat(p.server.statistics().writesAccepted()).isEqualTo(1);
            assertThat(p.server.statistics().writesDenied()).isZero();
        }
    }

    @Test
    void aRefusalIsAnsweredWithTheHandlersErrorAndAppliesNothing() throws Exception {
        List<RemoteWrite> listened = new CopyOnWriteArrayList<>();
        Recorder handler = new Recorder(w -> CompletableFuture.completedFuture(Optional.of(OUT_OF_RANGE)));
        try (LoopbackPair p = start(handler, b -> b.writeListener(listened::add))) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OUT_OF_RANGE);
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(21f));
            assertThat(p.server.statistics().writesDenied()).isEqualTo(1);
            assertThat(p.server.statistics().writesAccepted()).isZero();
            assertThat(p.events).anySatisfy(e -> {
                assertThat(e.kind()).isEqualTo(DiagnosticEvent.Kind.WRITE_DENIED);
                assertThat(e.detail()).contains("refused by the write handler");
            });
            assertThat(listened).isEmpty();
        }
    }

    @Test
    void aFailingHandlerGivesOperationalProblem() throws Exception {
        Recorder failing = new Recorder(w -> CompletableFuture.failedFuture(new IllegalStateException("plant")));
        try (LoopbackPair p = start(failing, b -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OPERATIONAL);
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(21f));
            assertThat(p.server.statistics().listenerFailures()).isZero();
        }
        WriteHandler throwing = w -> {
            throw new IllegalStateException("bug");
        };
        try (LoopbackPair p = start(throwing, b -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OPERATIONAL);
            assertThat(p.server.statistics().listenerFailures()).isEqualTo(1);
            assertThat(p.events).anySatisfy(e -> assertThat(e.detail()).contains("threw IllegalStateException"));
        }
        try (LoopbackPair p = start(w -> null, b -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OPERATIONAL);
            assertThat(p.server.statistics().listenerFailures()).isEqualTo(1);
        }
        try (LoopbackPair p = start(w -> CompletableFuture.completedFuture(null), b -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OPERATIONAL);
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(21f));
        }
    }

    @Test
    void aSlowHandlerIsRefusedAndItsLateOutcomeIgnored() throws Exception {
        CompletableFuture<Optional<BACnetError>> late = new CompletableFuture<>();
        Recorder slow = new Recorder(w -> late);
        try (LoopbackPair p = start(slow, b -> b.limits(ServerLimits.builder()
                .maxWriteHandlerTime(Duration.ofMillis(200)).build()))) {
            long started = System.nanoTime();
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(OPERATIONAL);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
            late.complete(Optional.empty());
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(21f));
            assertThat(slow.asked).hasSize(1); // a retransmission, if any, is not asked again
            assertThat(p.events).anySatisfy(e -> assertThat(e.detail()).contains("did not finish in time"));
        }
    }

    @Test
    void theHandlerNeverSeesAWriteThatThePolicyOrTheModelRefuses() throws Exception {
        Recorder handler = accepting();
        InetAddress supervisor = InetAddress.getByName("192.0.2.10");
        try (LoopbackPair p = LoopbackPair.start(b -> b
                .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))
                .writeHandler(handler), s -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f))))
                    .isEqualTo(new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED));
        }
        try (LoopbackPair p = start(handler, b -> { })) {
            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(99f))))
                    .isEqualTo(OUT_OF_RANGE);
            assertThat(errorOf(p.client.writeProperty(DEVICE, AO1, PV, new BACnetValue.Unsigned(5))))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE));
            assertThat(errorOf(p.client.writeProperty(DEVICE, AO1, PropertyReference.of(PropertyIdentifier.UNITS),
                    new BACnetValue.Enumerated(62)))).isEqualTo(new BACnetError(ErrorClass.PROPERTY,
                    ErrorCode.WRITE_ACCESS_DENIED));
            // The Device object has no private copy: its writes are applied as without a handler.
            assertThat(errorOf(p.client.writeProperty(DEVICE, DEVICE_OID,
                    PropertyReference.of(PropertyIdentifier.OBJECT_NAME), BACnetValue.CharacterString.of("x"))))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
            assertThat(p.server.statistics().writesAccepted()).isZero();
        }
        assertThat(handler.asked).isEmpty();
    }

    @Test
    void writePropertyMultipleStopsAtTheFirstRefusal() throws Exception {
        Recorder handler = new Recorder(w -> CompletableFuture.completedFuture(
                w.object().equals(MSV1) ? Optional.of(OUT_OF_RANGE) : Optional.empty()));
        try (LoopbackPair p = start(handler, b -> { })) {
            assertThatThrownBy(() -> LoopbackPair.await(p.client.writePropertyMultiple(DEVICE, List.of(
                    WriteAccessSpecification.of(AV1, PropertyValue.of(PV, new BACnetValue.Real(26f))),
                    WriteAccessSpecification.of(MSV1, PropertyValue.of(PV, new BACnetValue.Unsigned(3))),
                    WriteAccessSpecification.of(AO1, PropertyValue.of(PV, new BACnetValue.Real(70f)))))))
                    .isInstanceOfSatisfying(BACnetErrorException.class, e -> {
                        assertThat(e.error()).isEqualTo(OUT_OF_RANGE);
                        assertThat(e.firstFailedWrite()).hasValueSatisfying(f -> assertThat(f.object())
                                .isEqualTo(MSV1));
                    });
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(26f)); // stays applied
            assertThat(p.server.presentValue(MSV1)).isEqualTo(new BACnetValue.Unsigned(2));
            assertThat(p.server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(0f));
            assertThat(handler.asked).extracting(RemoteWrite::object).containsExactly(AV1, MSV1);
        }
    }

    @Test
    void withAStateStoreTheHandlerIsAskedBeforeTheCommit() throws Exception {
        FaultStore store = new FaultStore();
        AtomicInteger commitsWhenAsked = new AtomicInteger(-1);
        Recorder handler = new Recorder(w -> {
            commitsWhenAsked.set(store.commits.get());
            return CompletableFuture.completedFuture(w.value().equals(new BACnetValue.Real(13f))
                    ? Optional.of(OUT_OF_RANGE) : Optional.empty());
        });
        try (LoopbackPair p = start(handler, b -> b.stateStore(store))) {
            int before = store.commits.get();
            LoopbackPair.await(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(25f)));
            assertThat(commitsWhenAsked.get()).isEqualTo(before);
            assertThat(store.commits.get()).isEqualTo(before + 1);
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(25f));

            assertThat(errorOf(p.client.writeProperty(DEVICE, AV1, PV, new BACnetValue.Real(13f))))
                    .isEqualTo(OUT_OF_RANGE);
            assertThat(store.commits.get()).isEqualTo(before + 1); // nothing committed
            assertThat(p.server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(25f));
        }
    }

    @Test
    void theTimeoutHasARange() {
        assertThat(ServerLimits.builder().build().maxWriteHandlerTime()).isEqualTo(Duration.ofSeconds(2));
        assertThat(ServerLimits.builder().maxWriteHandlerTime(Duration.ofMillis(100)).build().maxWriteHandlerTime())
                .isEqualTo(Duration.ofMillis(100));
        assertThatThrownBy(() -> ServerLimits.builder().maxWriteHandlerTime(Duration.ofMillis(99)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().maxWriteHandlerTime(Duration.ofSeconds(61)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().writeHandler(null))
                .isInstanceOf(NullPointerException.class);
    }
}
