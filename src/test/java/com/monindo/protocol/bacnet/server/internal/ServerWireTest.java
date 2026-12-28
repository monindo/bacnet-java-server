package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.CovCodec;
import com.monindo.protocol.bacnet.apdu.DiscoveryCodec;
import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.type.PrivateTransfer;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.AbortReason;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyResult;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ApduCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.ByteReader;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.TagCodec;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.network.Npdu;
import com.monindo.protocol.bacnet.network.NpduCodec;
import com.monindo.protocol.bacnet.transport.Bvlc;
import com.monindo.protocol.bacnet.transport.BvlcCodec;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Raw PDUs against the server: exact answers, segmentation, duplicates, bounds. */
@Timeout(30)
class ServerWireTest {

    private static final ObjectIdentifier DEVICE_OID = ServerLoopbackTest.DEVICE_OID;
    private static final ObjectIdentifier AO1 = ServerLoopbackTest.AO1;
    private static final ObjectIdentifier AI1 = ServerLoopbackTest.AI1;
    private static final int MAX_APDU_1476 = 5;

    private BACnetServer server;
    private Probe probe;
    private final List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();

    /** A received datagram, decoded. */
    record Received(Bvlc bvlc, Npdu npdu, Apdu apdu, InetSocketAddress from) {
    }

    /** A raw BACnet/IP endpoint on 127.0.0.1. */
    static final class Probe implements AutoCloseable {
        final DatagramSocket socket;

        Probe() throws Exception {
            socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        }

        int port() {
            return socket.getLocalPort();
        }

        void send(byte[] datagram, InetSocketAddress to) throws Exception {
            socket.send(new DatagramPacket(datagram, datagram.length, to));
        }

        /** The next datagram, or {@code null} after {@code timeout}. */
        Received receive(Duration timeout) throws Exception {
            byte[] buf = new byte[2000];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            socket.setSoTimeout((int) timeout.toMillis());
            try {
                socket.receive(p);
            } catch (SocketTimeoutException e) {
                return null;
            }
            Bvlc bvlc = BvlcCodec.decode(buf, p.getLength());
            if (!bvlc.carriesNpdu()) {
                return new Received(bvlc, null, null, (InetSocketAddress) p.getSocketAddress());
            }
            ByteReader r = new ByteReader(buf, bvlc.npduOffset(), bvlc.npduLength());
            Npdu npdu = NpduCodec.decode(r);
            return new Received(bvlc, npdu, ApduCodec.decode(r), (InetSocketAddress) p.getSocketAddress());
        }

        Apdu next() throws Exception {
            Received r = receive(Duration.ofSeconds(3));
            assertThat(r).as("an answer").isNotNull();
            return r.apdu();
        }

        void assertSilent(Duration d) throws Exception {
            assertThat(receive(d)).as("no answer").isNull();
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private void start(Consumer<BACnetServer.Builder> custom) throws Exception {
        probe = new Probe();
        BACnetServer.Builder b = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "Wire server")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(probe.port())
                .announceOnStart(false)
                .apduTimeout(Duration.ofMillis(300))
                .retries(1)
                .diagnosticListener(events::add);
        custom.accept(b);
        server = b.build();
        ServerLoopbackTest.populate(server);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        if (probe != null) {
            probe.close();
        }
    }

    private InetSocketAddress target() {
        return server.localAddress();
    }

    private void sendConfirmed(int invokeId, int service, byte[] params) throws Exception {
        sendConfirmed(invokeId, service, params, true, 0, MAX_APDU_1476);
    }

    private void sendConfirmed(int invokeId, int service, byte[] params, boolean segmentedAccepted,
                               int maxSegmentsCode, int maxApduCode) throws Exception {
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, segmentedAccepted, maxSegmentsCode,
                maxApduCode, invokeId, 0, 0, service, params);
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
    }

    private static byte[] readProperty(ObjectIdentifier object, PropertyIdentifier p) {
        return PropertyCodec.encodeReadProperty(object, PropertyReference.of(p), 64);
    }

    /** WriteProperty parameters with a raw priority (-1 = absent). */
    private static byte[] writeProperty(ObjectIdentifier object, PropertyIdentifier p, BACnetValue value,
                                        long priority) {
        ByteWriter w = new ByteWriter(64);
        ValueCodec.writeContextObjectId(w, 0, object);
        ValueCodec.writeContextUnsigned(w, 1, p.value());
        TagCodec.writeOpening(w, 3);
        ValueCodec.encode(w, value);
        TagCodec.writeClosing(w, 3);
        if (priority >= 0) {
            ValueCodec.writeContextUnsigned(w, 4, priority);
        }
        return w.toByteArray();
    }

    private static ErrorCodec.ErrorInfo errorInfo(Apdu apdu, int service) throws Exception {
        assertThat(apdu).isInstanceOf(Apdu.Error.class);
        Apdu.Error e = (Apdu.Error) apdu;
        assertThat(e.serviceChoice()).as("service choice echoed (REQ-APDU-016)").isEqualTo(service);
        return ErrorCodec.decodeError(service, e.parameters(), DecodeLimits.DEFAULT);
    }

    // ---- request handling ---------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-APDU-010", "SEC-SRV-003"})
    void unexecutedServicesAreRejected() throws Exception {
        start(b -> { });
        sendConfirmed(1, 21, new byte[] {0x09, 0x00}); // VT-Open
        Apdu a = probe.next();
        assertThat(a).isEqualTo(new Apdu.Reject(1, (int) RejectReason.UNRECOGNIZED_SERVICE.value()));
        sendConfirmed(2, 18, new byte[] {0x09, 0x00}); // ConfirmedPrivateTransfer
        assertThat(probe.next()).isEqualTo(new Apdu.Reject(2, (int) RejectReason.UNRECOGNIZED_SERVICE.value()));
    }

    @Test
    @Requirement({"REQ-APDU-011", "REQ-APDU-012", "SEC-SRV-003"})
    void undecodableRequestsAreAlwaysRejected() throws Exception {
        start(b -> { });
        List<Long> allowed = List.of(RejectReason.INVALID_TAG.value(), RejectReason.INCONSISTENT_PARAMETERS.value(),
                RejectReason.INVALID_PARAMETER_DATA_TYPE.value(), RejectReason.MISSING_REQUIRED_PARAMETER.value(),
                RejectReason.TOO_MANY_ARGUMENTS.value());
        byte[][] malformed = {
            {},                                       // nothing
            {0x0C, 0x00, 0x00},                       // truncated object identifier
            {0x19, 0x55},                             // property without object
            {0x0C, 0x00, 0x00, 0x00, 0x01},           // object without property
            {(byte) 0x3E, 0x0C},                      // opening tag, nothing else
        };
        int invoke = 10;
        for (byte[] params : malformed) {
            sendConfirmed(invoke, ServiceChoice.READ_PROPERTY, params);
            Apdu a = probe.next();
            assertThat(a).isInstanceOf(Apdu.Reject.class);
            assertThat(a.invokeId()).isEqualTo(invoke);
            assertThat((long) ((Apdu.Reject) a).reason()).isIn(allowed);
            invoke++;
        }
        // An extra argument after a complete ReadProperty (REQ-APDU-012).
        byte[] ok = readProperty(AI1, PropertyIdentifier.PRESENT_VALUE);
        byte[] extra = java.util.Arrays.copyOf(ok, ok.length + 2);
        extra[ok.length] = 0x19;
        extra[ok.length + 1] = 0x55;
        sendConfirmed(30, ServiceChoice.READ_PROPERTY, extra);
        Apdu a = probe.next();
        assertThat(a).isInstanceOf(Apdu.Reject.class);
        assertThat((long) ((Apdu.Reject) a).reason()).isIn(RejectReason.TOO_MANY_ARGUMENTS.value(),
                RejectReason.INVALID_TAG.value());
    }

    @Test
    @Requirement({"REQ-APDU-016", "REQ-RP-002"})
    void answersEchoTheRequest() throws Exception {
        start(b -> { });
        byte[] params = PropertyCodec.encodeReadProperty(DEVICE_OID,
                PropertyReference.of(PropertyIdentifier.OBJECT_LIST, 2), 64);
        sendConfirmed(42, ServiceChoice.READ_PROPERTY, params);
        Apdu a = probe.next();
        assertThat(a).isInstanceOf(Apdu.ComplexAck.class);
        Apdu.ComplexAck ack = (Apdu.ComplexAck) a;
        assertThat(ack.invokeId()).isEqualTo(42);
        assertThat(ack.serviceChoice()).isEqualTo(ServiceChoice.READ_PROPERTY);
        PropertyCodec.ReadPropertyAck rp = PropertyCodec.decodeReadPropertyAck(ack.parameters(), DecodeLimits.DEFAULT);
        assertThat(rp.object()).isEqualTo(DEVICE_OID);
        assertThat(rp.property()).isEqualTo(PropertyIdentifier.OBJECT_LIST);
        assertThat(rp.arrayIndex()).hasValue(2);
        assertThat(rp.values()).containsExactly(new BACnetValue.ObjectId(AI1));

        sendConfirmed(43, ServiceChoice.WRITE_PROPERTY, writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE,
                new BACnetValue.Real(1f), 8));
        assertThat(errorInfo(probe.next(), ServiceChoice.WRITE_PROPERTY).error().errorCode())
                .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
    }

    @Test
    @Requirement({"REQ-RPM-001", "REQ-RPM-002"})
    void oneReadAccessResultPerSpecificationEvenForTheSameObject() throws Exception {
        // Found in the lab: plc4go asks for AI1 Present_Value and AI1 Units as two specifications and failed with
        // "expected 2 results, got 1", because the server merged them into one ReadAccessResult.
        start(b -> { });
        byte[] request = PropertyCodec.encodeReadPropertyMultiple(List.of(
                com.monindo.protocol.bacnet.ReadAccessSpecification.of(AI1, PropertyIdentifier.PRESENT_VALUE),
                com.monindo.protocol.bacnet.ReadAccessSpecification.of(AI1, PropertyIdentifier.UNITS),
                com.monindo.protocol.bacnet.ReadAccessSpecification.of(AO1, PropertyIdentifier.OBJECT_NAME),
                com.monindo.protocol.bacnet.ReadAccessSpecification.of(AI1, PropertyIdentifier.OBJECT_NAME)), 64);
        sendConfirmed(40, ServiceChoice.READ_PROPERTY_MULTIPLE, request);
        Apdu a = probe.next();
        assertThat(a).isInstanceOf(Apdu.ComplexAck.class);
        byte[] params = ((Apdu.ComplexAck) a).parameters();
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        PropertyReference units = PropertyReference.of(PropertyIdentifier.UNITS);
        PropertyReference name = PropertyReference.of(PropertyIdentifier.OBJECT_NAME);
        byte[] expected = PropertyCodec.encodeReadPropertyMultipleAck(List.of(
                new PropertyCodec.ObjectResults(AI1, List.of(
                        PropertyResult.success(AI1, pv, new BACnetValue.Real(12.5f)))),
                new PropertyCodec.ObjectResults(AI1, List.of(
                        PropertyResult.success(AI1, units, new BACnetValue.Enumerated(62)))),
                new PropertyCodec.ObjectResults(AO1, List.of(
                        PropertyResult.success(AO1, name, BACnetValue.CharacterString.of("Valve")))),
                new PropertyCodec.ObjectResults(AI1, List.of(
                        PropertyResult.success(AI1, name, BACnetValue.CharacterString.of("Outside air"))))), 1476);
        assertThat(params).as("four ReadAccessResults, one per specification, in request order").isEqualTo(expected);
    }

    @Test
    @Requirement({"REQ-WP-006", "REQ-CMD-004"})
    void priorityRangeAndDefaultPriority() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()));
        for (long bad : new long[] {0, 17, 255}) {
            sendConfirmed(50, ServiceChoice.WRITE_PROPERTY, writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE,
                    new BACnetValue.Real(5f), bad));
            ErrorCodec.ErrorInfo info = errorInfo(probe.next(), ServiceChoice.WRITE_PROPERTY);
            assertThat(info.error().errorClass()).isEqualTo(ErrorClass.SERVICES);
            assertThat(info.error().errorCode()).isEqualTo(ErrorCode.PARAMETER_OUT_OF_RANGE);
        }
        sendConfirmed(51, ServiceChoice.WRITE_PROPERTY, writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE,
                new BACnetValue.Real(5f), -1));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(51, ServiceChoice.WRITE_PROPERTY));
        sendConfirmed(52, ServiceChoice.READ_PROPERTY, readProperty(AO1, PropertyIdentifier.CURRENT_COMMAND_PRIORITY));
        Apdu.ComplexAck ack = (Apdu.ComplexAck) probe.next();
        assertThat(PropertyCodec.decodeReadPropertyAck(ack.parameters(), DecodeLimits.DEFAULT).values())
                .containsExactly(new BACnetValue.Unsigned(16));
        // A non-commandable property ignores the priority (REQ-WP-006 allows it).
        sendConfirmed(53, ServiceChoice.WRITE_PROPERTY, writeProperty(ServerLoopbackTest.AV1,
                PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Real(20f), 0));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(53, ServiceChoice.WRITE_PROPERTY));
    }

    @Test
    @Requirement({"REQ-TSM-002", "SEC-SRV-005"})
    void retransmittedWriteIsAnsweredButExecutedOnce() throws Exception {
        List<Integer> policyCalls = new CopyOnWriteArrayList<>();
        start(b -> b.writePolicy(w -> policyCalls.add(1)));
        byte[] params = writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Real(10f), 9);
        sendConfirmed(77, ServiceChoice.WRITE_PROPERTY, params);
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(77, ServiceChoice.WRITE_PROPERTY));
        server.command(AO1, BACnetValue.Null.INSTANCE, Priority.of(9)); // relinquished locally meanwhile
        sendConfirmed(77, ServiceChoice.WRITE_PROPERTY, params); // retransmission
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(77, ServiceChoice.WRITE_PROPERTY));
        assertThat(server.presentValue(AO1)).as("not commanded again").isEqualTo(new BACnetValue.Real(0f));
        assertThat(policyCalls).hasSize(1);
        assertThat(server.statistics().duplicateRequests()).isEqualTo(1);
        assertThat(server.statistics().writesAccepted()).isEqualTo(1);
        // Same invoke id, other parameters: a new request.
        sendConfirmed(77, ServiceChoice.WRITE_PROPERTY, writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE,
                new BACnetValue.Real(11f), 9));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(77, ServiceChoice.WRITE_PROPERTY));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(11f));
    }

    // ---- segmentation -------------------------------------------------------------------------------------------

    private void addMany(int n) {
        for (int i = 0; i < n; i++) {
            server.addObject(LocalObject.binaryValue(1000 + i, "Point " + i).build());
        }
    }

    @Test
    @Requirement({"REQ-SEG-001", "REQ-SEG-004"})
    void tooLongWithoutSegmentationIsAborted() throws Exception {
        start(b -> { });
        addMany(400);
        sendConfirmed(5, ServiceChoice.READ_PROPERTY, readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST),
                false, 0, MAX_APDU_1476);
        Apdu a = probe.next();
        assertThat(a).isEqualTo(new Apdu.Abort(true, 5, (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
        // A 50-octet max-APDU makes an RPM ALL of one object too long.
        byte[] all = PropertyCodec.encodeReadPropertyMultiple(List.of(
                com.monindo.protocol.bacnet.ReadAccessSpecification.of(AI1, PropertyIdentifier.ALL)), 64);
        sendConfirmed(6, ServiceChoice.READ_PROPERTY_MULTIPLE, all, false, 0, 0);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 6,
                (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
    }

    @Test
    @Requirement("REQ-SEG-005")
    void moreSegmentsThanAcceptedIsAborted() throws Exception {
        start(b -> { });
        addMany(400); // about 2 kB: 5 segments of 480
        sendConfirmed(7, ServiceChoice.READ_PROPERTY, readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST),
                true, 1, 3); // 2 segments of 480 octets at most
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 7, (int) AbortReason.BUFFER_OVERFLOW.value()));
    }

    @Test
    @Requirement({"REQ-SEG-002", "REQ-SEG-003", "REQ-SEG-006", "REQ-TSM-003"})
    void segmentedResponseFollowsTheWindow() throws Exception {
        start(b -> b.limits(ServerLimits.builder().proposedWindowSize(4).build()));
        addMany(400);
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        // A stray Segment-ACK for no transaction is ignored.
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.SegmentAck(false, false, 9, 0, 4)),
                target());
        probe.assertSilent(Duration.ofMillis(100));

        sendConfirmed(9, ServiceChoice.READ_PROPERTY, request, true, 0, 3); // 480-octet APDUs
        Received first = probe.receive(Duration.ofSeconds(3));
        Apdu.ComplexAck s0 = (Apdu.ComplexAck) first.apdu();
        assertThat(s0.segmented()).isTrue();
        assertThat(s0.moreFollows()).isTrue();
        assertThat(s0.sequenceNumber()).isZero();
        assertThat(s0.proposedWindowSize()).isEqualTo(4);
        assertThat(first.npdu().expectingReply()).as("segments expect a reply (V-11)").isTrue();
        assertThat(5 + s0.parameters().length).isLessThanOrEqualTo(480);
        probe.assertSilent(Duration.ofMillis(150)); // segment 0 alone, then wait

        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(s0.parameters());
        int last = 0;
        int window = 2; // smaller than proposed: the server adopts it
        boolean more = true;
        while (more) {
            probe.send(Frames.unicast(BACnetAddress.ip(target()), false,
                    new Apdu.SegmentAck(false, false, 9, last, window)), target());
            for (int i = 0; i < window && more; i++) {
                Received r = probe.receive(Duration.ofSeconds(3));
                assertThat(r).as("segment " + (last + 1)).isNotNull();
                Apdu.ComplexAck s = (Apdu.ComplexAck) r.apdu();
                assertThat(s.sequenceNumber()).isEqualTo(last + 1);
                all.write(s.parameters());
                last = s.sequenceNumber();
                more = s.moreFollows();
            }
            if (more) {
                probe.assertSilent(Duration.ofMillis(100)); // no more than the window
            }
        }
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false,
                new Apdu.SegmentAck(false, false, 9, last, window)), target());
        PropertyCodec.ReadPropertyAck ack = PropertyCodec.decodeReadPropertyAck(all.toByteArray(), DecodeLimits.DEFAULT);
        assertThat(ack.values()).hasSize(407);
        assertThat(last).isGreaterThanOrEqualTo(4);
    }

    @Test
    @Requirement({"REQ-TSM-002", "REQ-SEG-001", "REQ-SEG-005", "SEC-SRV-005"})
    void aDuplicateOfASegmentedAnswerIsAbortedNotExecutedAgain() throws Exception {
        // Found in the lab (KB SEG-002..004): a client that completes a segmented read and sends the same request
        // with the same invoke id got no answer at all for the whole duplicate window.
        start(b -> b.limits(ServerLimits.builder().proposedWindowSize(1).build()));
        addMany(400); // about 2 kB: 5 segments of 480
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(21, ServiceChoice.READ_PROPERTY, request, true, 0, 3);
        boolean more = true;
        while (more) {
            Apdu.ComplexAck s = (Apdu.ComplexAck) probe.next();
            assertThat(s.segmented()).isTrue();
            more = s.moreFollows();
            probe.send(Frames.unicast(BACnetAddress.ip(target()), false,
                    new Apdu.SegmentAck(false, false, 21, s.sequenceNumber(), 1)), target());
        }
        probe.assertSilent(Duration.ofMillis(100));
        long served = server.statistics().requestsServed();

        // Same peer, invoke id, service and parameters: a duplicate, refused as a fresh execution would be for the
        // header it carries, and never executed again.
        sendConfirmed(21, ServiceChoice.READ_PROPERTY, request, false, 0, 3);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 21,
                (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
        sendConfirmed(21, ServiceChoice.READ_PROPERTY, request, true, 1, 3); // 2 segments at most
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 21, (int) AbortReason.BUFFER_OVERFLOW.value()));
        sendConfirmed(21, ServiceChoice.READ_PROPERTY, request, true, 0, 3); // sendable, but no longer held
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 21, (int) AbortReason.OUT_OF_RESOURCES.value()));
        assertThat(server.statistics().requestsServed()).as("not executed again").isEqualTo(served);
        assertThat(server.statistics().duplicateRequests()).isEqualTo(3);

        // Another invoke id is a new request, executed and answered in segments.
        sendConfirmed(22, ServiceChoice.READ_PROPERTY, request, true, 0, 3);
        Apdu.ComplexAck first = (Apdu.ComplexAck) probe.next();
        assertThat(first.invokeId()).isEqualTo(22);
        assertThat(first.segmented()).isTrue();
    }

    /** Acknowledges a segmented answer one segment at a time, from segment 0 given; returns its parameters. */
    private byte[] completeSegmented(Apdu first) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        Apdu.ComplexAck s = (Apdu.ComplexAck) first;
        assertThat(s.segmented()).isTrue();
        assertThat(s.sequenceNumber()).isZero();
        while (true) {
            all.write(s.parameters());
            probe.send(Frames.unicast(BACnetAddress.ip(target()), false,
                    new Apdu.SegmentAck(false, false, s.invokeId(), s.sequenceNumber(), 1)), target());
            if (!s.moreFollows()) {
                return all.toByteArray();
            }
            s = (Apdu.ComplexAck) probe.next();
        }
    }

    private static int objectCount(byte[] parameters) throws Exception {
        return PropertyCodec.decodeReadPropertyAck(parameters, DecodeLimits.DEFAULT).values().size();
    }

    @Test
    @Requirement({"REQ-TSM-002", "SEC-SRV-005"})
    void aRepeatedSegmentedReadIsExecutedAgainWhenEnabled() throws Exception {
        start(b -> b.reexecuteSegmentedReads(true)
                .limits(ServerLimits.builder().proposedWindowSize(1).build()));
        addMany(400);
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(23, ServiceChoice.READ_PROPERTY, request);
        int objects = objectCount(completeSegmented(probe.next()));
        probe.assertSilent(Duration.ofMillis(100));
        long served = server.statistics().requestsServed();

        server.addObject(LocalObject.analogValue(9000, "added between the two reads").build());
        sendConfirmed(23, ServiceChoice.READ_PROPERTY, request);
        Apdu first = probe.next();
        assertThat(first.getClass()).isEqualTo(Apdu.ComplexAck.class);
        // A retransmission while the transfer is active is ignored: no second transfer for the same key.
        sendConfirmed(23, ServiceChoice.READ_PROPERTY, request);
        assertThat(objectCount(completeSegmented(first))).as("executed on current data").isEqualTo(objects + 1);
        probe.assertSilent(Duration.ofMillis(700)); // past the segment timeouts: one transfer only
        assertThat(server.statistics().requestsServed()).isEqualTo(served + 1);
        assertThat(server.statistics().duplicateRequests()).isEqualTo(1);
    }

    @Test
    @Requirement({"SEC-SRV-005"})
    void aRepeatedRequestThatCallsTheApplicationIsNeverExecutedAgain() throws Exception {
        AtomicInteger transfers = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        start(b -> b.reexecuteSegmentedReads(true)
                .writePolicy(w -> {
                    writes.incrementAndGet();
                    return true;
                })
                .privateTransferHandler(r -> {
                    transfers.incrementAndGet();
                    return Optional.of(new PrivateTransfer(999, 1,
                            Optional.of(new BACnetValue.OctetString(new byte[2000]))));
                }));
        byte[] transfer = ServiceCodec.encode(PrivateTransfer.TYPE, new PrivateTransfer(999, 1, Optional.empty()), 64);
        sendConfirmed(24, ServiceChoice.CONFIRMED_PRIVATE_TRANSFER, transfer);
        Apdu.ComplexAck s = (Apdu.ComplexAck) probe.next();
        assertThat(s.segmented()).isTrue();
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.Abort(false, 24, 0)), target());
        probe.assertSilent(Duration.ofMillis(100));
        sendConfirmed(24, ServiceChoice.CONFIRMED_PRIVATE_TRANSFER, transfer);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 24, (int) AbortReason.OUT_OF_RESOURCES.value()));
        assertThat(transfers).hasValue(1);

        byte[] write = writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Real(3f), 9);
        for (int i = 0; i < 2; i++) {
            sendConfirmed(25, ServiceChoice.WRITE_PROPERTY, write);
            assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(25, ServiceChoice.WRITE_PROPERTY));
        }
        assertThat(writes).hasValue(1);
    }

    @Test
    @Requirement("SEC-SRV-005")
    void onlyReadsThatCallNoApplicationCodeAreRepeatable() {
        assertThat(IntStream.range(0, 256).filter(DefaultBACnetServer::repeatableRead).boxed())
                .containsExactlyInAnyOrder(ServiceChoice.READ_PROPERTY, ServiceChoice.READ_PROPERTY_MULTIPLE,
                        ServiceChoice.READ_RANGE, ServiceChoice.ATOMIC_READ_FILE,
                        ServiceChoice.GET_EVENT_INFORMATION, ServiceChoice.GET_ALARM_SUMMARY,
                        ServiceChoice.GET_ENROLLMENT_SUMMARY);
    }

    @Test
    @Requirement({"SEC-SRV-004", "SEC-SRV-005"})
    void aRepeatedReadExecutedAgainCountsAgainstTheRequestRate() throws Exception {
        start(b -> b.reexecuteSegmentedReads(true)
                .limits(ServerLimits.builder().maxRequestsPerSecond(1).proposedWindowSize(1).build()));
        addMany(400);
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(26, ServiceChoice.READ_PROPERTY, request);
        completeSegmented(probe.next());
        long served = server.statistics().requestsServed();
        for (int i = 0; i < 20; i++) {
            sendConfirmed(26, ServiceChoice.READ_PROPERTY, request);
        }
        // At most the one token a second refills; the 20 repeats never become 20 transfers.
        int transfers = countAnswers(Apdu.ComplexAck.class);
        assertThat(server.statistics().requestsServed() - served).isLessThanOrEqualTo(1);
        assertThat(server.statistics().requestsDropped()).isPositive();
        assertThat(transfers).as("segment 0, sent and resent once at most").isLessThanOrEqualTo(2);
    }

    @Test
    @Requirement({"SEC-SRV-004", "SEC-SRV-005"})
    void aRepeatedReadExecutedAgainIsHeldToTheSegmentationBounds() throws Exception {
        start(b -> b.reexecuteSegmentedReads(true).segmentTimeout(Duration.ofSeconds(5))
                .limits(ServerLimits.builder().maxSegmentedResponses(1).proposedWindowSize(1).build()));
        addMany(400);
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(27, ServiceChoice.READ_PROPERTY, request);
        completeSegmented(probe.next());
        probe.assertSilent(Duration.ofMillis(100));
        sendConfirmed(28, ServiceChoice.READ_PROPERTY, request); // holds the only transfer
        assertThat(((Apdu.ComplexAck) probe.next()).invokeId()).isEqualTo(28);
        sendConfirmed(27, ServiceChoice.READ_PROPERTY, request);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 27, (int) AbortReason.OUT_OF_RESOURCES.value()));
        // Refused for its own header, as a new request would be.
        sendConfirmed(27, ServiceChoice.READ_PROPERTY, request, false, 0, 3);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 27,
                (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
    }

    @Test
    @Requirement({"REQ-TSM-002", "REQ-SEG-001", "REQ-SEG-005", "SEC-SRV-005"})
    void aDuplicateOfARefusedLongAnswerIsRefusedForItsOwnHeader() throws Exception {
        // Found in the lab (KB SEG-003 then SEG-004 from one probe port and invoke id): the Abort BUFFER_OVERFLOW
        // chosen for the first request was replayed to the second, which refuses segments and needed
        // SEGMENTATION_NOT_SUPPORTED.
        start(b -> { });
        addMany(400); // about 2 kB: more than 2 segments of 480
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(31, ServiceChoice.READ_PROPERTY, request, true, 1, 3); // 2 segments at most
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 31, (int) AbortReason.BUFFER_OVERFLOW.value()));
        long served = server.statistics().requestsServed();

        sendConfirmed(31, ServiceChoice.READ_PROPERTY, request, false, 0, 3);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 31,
                (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
        sendConfirmed(31, ServiceChoice.READ_PROPERTY, request, true, 1, 3); // a plain retransmission
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 31, (int) AbortReason.BUFFER_OVERFLOW.value()));
        assertThat(server.statistics().requestsServed()).as("not executed again").isEqualTo(served);
    }

    @Test
    @Requirement("REQ-SEG-002")
    void negativeAckRetransmitsAndSilenceAborts() throws Exception {
        start(b -> b.limits(ServerLimits.builder().proposedWindowSize(3).build()));
        addMany(400);
        sendConfirmed(11, ServiceChoice.READ_PROPERTY, readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST),
                true, 0, 3);
        Apdu.ComplexAck s0 = (Apdu.ComplexAck) probe.next();
        assertThat(s0.sequenceNumber()).isZero();
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.SegmentAck(false, false, 11, 0, 3)),
                target());
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(1);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(2);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(3);
        // Segment 2 "lost": negative ACK of 1 → resend from 2.
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.SegmentAck(true, false, 11, 1, 3)),
                target());
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(2);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(3);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(4);
        // Then silence: one retransmission of the window (retries = 1), then Abort.
        List<Apdu> rest = new ArrayList<>();
        Received r;
        while ((r = probe.receive(Duration.ofSeconds(2))) != null) {
            rest.add(r.apdu());
            if (r.apdu() instanceof Apdu.Abort) {
                break;
            }
        }
        assertThat(rest).last().isEqualTo(new Apdu.Abort(true, 11, (int) AbortReason.TSM_TIMEOUT.value()));
        assertThat(rest).filteredOn(Apdu.ComplexAck.class::isInstance).hasSize(3);
    }

    @Test
    @Requirement({"REQ-SEG-002", "REQ-SEG-011", "SEC-SRV-004"})
    void aSegmentAckThatAcknowledgesNothingNewSendsNothing() throws Exception {
        start(b -> b.segmentTimeout(Duration.ofSeconds(1))
                .limits(ServerLimits.builder().proposedWindowSize(3).build()));
        addMany(400);
        sendConfirmed(12, ServiceChoice.READ_PROPERTY, readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST),
                true, 0, 3);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isZero();
        BACnetAddress to = BACnetAddress.ip(target());
        byte[] positive = Frames.unicast(to, false, new Apdu.SegmentAck(false, false, 12, 0, 3));
        byte[] negative = Frames.unicast(to, false, new Apdu.SegmentAck(true, false, 12, 0, 3));
        probe.send(positive, target());
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(1);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(2);
        assertThat(((Apdu.ComplexAck) probe.next()).sequenceNumber()).isEqualTo(3);
        // The same Segment-ACK again, then negative ones that name segment 0: a requester sends one for each segment
        // that arrives out of order. They acknowledge nothing new: nothing is sent, and no retry is given or used.
        for (int i = 0; i < 3; i++) {
            probe.send(positive, target());
        }
        for (int i = 0; i < 5; i++) {
            probe.send(negative, target());
        }
        probe.assertSilent(Duration.ofMillis(300));
        // The segment timer sends the window again, which is the one retry (retries = 1), then ends the answer.
        List<Apdu> rest = new ArrayList<>();
        Received r;
        while ((r = probe.receive(Duration.ofSeconds(3))) != null) {
            rest.add(r.apdu());
            if (r.apdu() instanceof Apdu.Abort) {
                break;
            }
        }
        assertThat(rest).last().isEqualTo(new Apdu.Abort(true, 12, (int) AbortReason.TSM_TIMEOUT.value()));
        assertThat(rest).filteredOn(Apdu.ComplexAck.class::isInstance)
                .extracting(a -> ((Apdu.ComplexAck) a).sequenceNumber()).containsExactly(1, 2, 3);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void segmentedResponsesAreBounded() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxSegmentedResponses(1).build()));
        addMany(400);
        byte[] request = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        sendConfirmed(20, ServiceChoice.READ_PROPERTY, request, true, 0, 3);
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
        sendConfirmed(21, ServiceChoice.READ_PROPERTY, request, true, 0, 3);
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 21, (int) AbortReason.OUT_OF_RESOURCES.value()));
        // The requester aborts the first one: a slot is free again.
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.Abort(false, 20, 0)), target());
        Thread.sleep(100);
        sendConfirmed(22, ServiceChoice.READ_PROPERTY, request, true, 0, 3);
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
    }

    @Test
    @Requirement("SEC-SRV-003")
    void segmentedRequestsAreAbortedWhenReceptionIsOff() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxSegmentedRequests(0).build()));
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(true, true, true, 0, MAX_APDU_1476, 3, 0, 4,
                ServiceChoice.WRITE_PROPERTY_MULTIPLE, new byte[] {0x0C, 0x00});
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 3,
                (int) AbortReason.SEGMENTATION_NOT_SUPPORTED.value()));
    }

    // ---- segmented requests -------------------------------------------------------------------------------------

    private void sendSegment(int invokeId, int sequence, boolean more, int window, byte[] part) throws Exception {
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(true, more, true, 0, MAX_APDU_1476, invokeId, sequence,
                window, ServiceChoice.WRITE_PROPERTY_MULTIPLE, part);
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
    }

    /** WritePropertyMultiple of AO1 present value at priority 8, written {@code times} times. */
    private static List<byte[]> segmentsOfWrites(int times, int segments) {
        byte[] one = PropertyCodec.encodeWritePropertyMultiple(List.of(WriteAccessSpecification.of(AO1,
                new PropertyValue(PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(42f),
                        Priority.of(8)))), null, 4096);
        byte[] all = new byte[one.length * times];
        for (int i = 0; i < times; i++) {
            System.arraycopy(one, 0, all, i * one.length, one.length);
        }
        int size = (all.length + segments - 1) / segments;
        List<byte[]> parts = new ArrayList<>();
        for (int from = 0; from < all.length; from += size) {
            parts.add(Arrays.copyOfRange(all, from, Math.min(all.length, from + size)));
        }
        return parts;
    }

    private static Apdu.SegmentAck ack(boolean negative, int invokeId, int sequence, int window) {
        return new Apdu.SegmentAck(negative, true, invokeId, sequence, window);
    }

    @Test
    @Requirement("REQ-SEG-007")
    void aSegmentedRequestIsReassembledAndExecuted() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()));
        List<byte[]> parts = segmentsOfWrites(40, 4);
        sendSegment(60, 0, true, 2, parts.get(0));
        assertThat(probe.next()).isEqualTo(ack(false, 60, 0, 2));
        sendSegment(60, 2, true, 2, parts.get(2)); // a gap: segment 1 is missing
        assertThat(probe.next()).isEqualTo(ack(true, 60, 0, 2));
        sendSegment(60, 1, true, 2, parts.get(1));
        sendSegment(60, 2, true, 2, parts.get(2));
        assertThat(probe.next()).isEqualTo(ack(false, 60, 2, 2));
        sendSegment(60, 3, false, 2, parts.get(3));
        assertThat(probe.next()).isEqualTo(ack(false, 60, 3, 2));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(60, ServiceChoice.WRITE_PROPERTY_MULTIPLE));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(42f));
    }

    /** A confirmed request is for one device: one that arrives in a broadcast gets no answer. */
    @Test
    @Requirement("REQ-TSM-005")
    void aConfirmedRequestInABroadcastGetsNoAnswer() throws Exception {
        start(b -> { });
        byte[] parameters = readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_NAME);
        Apdu.ConfirmedRequest read = new Apdu.ConfirmedRequest(false, false, true, 0, MAX_APDU_1476, 70, 0, 0,
                ServiceChoice.READ_PROPERTY, parameters);
        long dropped = server.statistics().datagramsDropped();
        probe.send(Frames.broadcast(false, read), target());
        probe.send(Frames.broadcast(true, read), target());
        probe.assertSilent(Duration.ofMillis(300));
        assertThat(server.statistics().datagramsDropped()).isEqualTo(dropped + 2);
        // The same request to the server alone is answered.
        sendConfirmed(71, ServiceChoice.READ_PROPERTY, parameters);
        assertThat(probe.next()).isInstanceOfSatisfying(Apdu.ComplexAck.class,
                a -> assertThat(a.invokeId()).isEqualTo(71));
    }

    @Test
    @Requirement("REQ-SEG-010")
    void duplicateSegmentsOfARequestAreDiscardedWithoutAnAnswer() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()));
        List<byte[]> parts = segmentsOfWrites(40, 12);
        assertThat(parts).hasSize(12);
        sendSegment(66, 0, true, 4, parts.get(0));
        assertThat(probe.next()).isEqualTo(ack(false, 66, 0, 4));
        // Segment 4, the last one of the window, did not arrive, and the requester sends the window again.
        // Segments 1, 2 and 3 are duplicates: no answer. Then segment 4 completes the window.
        for (int i = 1; i <= 3; i++) {
            sendSegment(66, i, true, 4, parts.get(i));
        }
        for (int i = 1; i <= 3; i++) {
            sendSegment(66, i, true, 4, parts.get(i));
        }
        probe.assertSilent(Duration.ofMillis(150));
        sendSegment(66, 4, true, 4, parts.get(4));
        assertThat(probe.next()).isEqualTo(ack(false, 66, 4, 4));
        // A segment of a window that is already acknowledged: a negative ACK says where the request is.
        sendSegment(66, 1, true, 4, parts.get(1));
        assertThat(probe.next()).isEqualTo(ack(true, 66, 4, 4));
        // As many duplicates as the window size get no answer; the next one gets one negative ACK.
        sendSegment(66, 5, true, 4, parts.get(5));
        sendSegment(66, 6, true, 4, parts.get(6));
        for (int i = 0; i < 4; i++) {
            sendSegment(66, 5 + i % 2, true, 4, parts.get(5 + i % 2));
        }
        probe.assertSilent(Duration.ofMillis(150));
        sendSegment(66, 5, true, 4, parts.get(5));
        assertThat(probe.next()).isEqualTo(ack(true, 66, 6, 4));
        // A gap gets a negative ACK at once.
        sendSegment(66, 8, true, 4, parts.get(8));
        assertThat(probe.next()).isEqualTo(ack(true, 66, 6, 4));
        // After a negative ACK the requester starts a new window after segment 6: the next ACK is due at segment 10.
        for (int i = 7; i <= 9; i++) {
            sendSegment(66, i, true, 4, parts.get(i));
        }
        probe.assertSilent(Duration.ofMillis(150));
        sendSegment(66, 10, true, 4, parts.get(10));
        assertThat(probe.next()).isEqualTo(ack(false, 66, 10, 4));
        sendSegment(66, 11, false, 4, parts.get(11));
        assertThat(probe.next()).isEqualTo(ack(false, 66, 11, 4));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(66, ServiceChoice.WRITE_PROPERTY_MULTIPLE));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(42f));
    }

    @Test
    @Requirement({"REQ-SEG-008", "SEC-SRV-003"})
    void segmentedRequestsAreBounded() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxSegmentsPerRequest(2).maxSegmentedRequestsPerPeer(1).build()));
        List<byte[]> parts = segmentsOfWrites(4, 4);
        sendSegment(61, 0, true, 1, parts.get(0));
        assertThat(probe.next()).isEqualTo(ack(false, 61, 0, 1));
        sendSegment(62, 0, true, 1, parts.get(0)); // a second one for the same peer
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 62, (int) AbortReason.OUT_OF_RESOURCES.value()));
        sendSegment(61, 1, true, 1, parts.get(1));
        assertThat(probe.next()).isEqualTo(ack(false, 61, 1, 1));
        sendSegment(61, 2, true, 1, parts.get(2));
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 61, (int) AbortReason.BUFFER_OVERFLOW.value()));
        sendSegment(63, 0, true, 0, parts.get(0));
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 63,
                (int) AbortReason.WINDOW_SIZE_OUT_OF_RANGE.value()));
        sendSegment(64, 7, true, 1, parts.get(1)); // no transaction: ignored
        probe.assertSilent(Duration.ofMillis(200));
    }

    @Test
    @Requirement("REQ-SEG-008")
    void aStalledSegmentedRequestIsAborted() throws Exception {
        start(b -> b.segmentTimeout(Duration.ofMillis(200)).retries(0));
        sendSegment(65, 0, true, 4, segmentsOfWrites(4, 4).get(0));
        assertThat(probe.next()).isEqualTo(ack(false, 65, 0, 4));
        assertThat(probe.next()).isEqualTo(new Apdu.Abort(true, 65, (int) AbortReason.TSM_TIMEOUT.value()));
    }

    // ---- routed requests ----------------------------------------------------------------------------------------

    /**
     * Sends {@code apdu} as if forwarded by a router from network {@code snet}: Original-Unicast-NPDU from the probe
     * (the router's data-link address), NPDU with SNET/SADR and no destination.
     */
    private void sendRouted(int snet, byte[] sadr, Apdu apdu) throws Exception {
        ByteWriter w = new ByteWriter(1500);
        w.u8(0x01).u8(0x0C).u16(snet).u8(sadr.length).bytes(sadr); // version 1, SNET present, expecting reply
        ApduCodec.encode(w, apdu);
        probe.send(BvlcCodec.wrap(Bvlc.ORIGINAL_UNICAST_NPDU, w.toByteArray()), target());
    }

    /** The next datagram, checked to go back through the router to {@code dnet}/{@code dadr}; its APDU. */
    private Apdu nextRouted(int dnet, byte[] dadr) throws Exception {
        Received r = probe.receive(Duration.ofSeconds(3));
        assertThat(r).as("an answer").isNotNull();
        assertThat(r.bvlc().function()).isEqualTo(Bvlc.ORIGINAL_UNICAST_NPDU);
        assertThat(r.npdu().destinationNet()).as("DNET = the request's SNET").isEqualTo(dnet);
        assertThat(r.npdu().destinationMac()).as("DADR = the request's SADR").containsExactly(dadr);
        assertThat(r.npdu().hopCount()).isEqualTo(255);
        assertThat(r.npdu().hasSource()).as("no SNET: the server is not a router").isFalse();
        return r.apdu();
    }

    @Test
    @Requirement("REQ-NET-004")
    void routedRequestsAreAnsweredThroughTheRouter() throws Exception {
        start(b -> { });
        // Probe = the router's address: every answer below arrives on its socket, so it was sent to the data-link
        // source of the request.
        byte[] sixOctets = {0x0A, 0x00, 0x00, 0x05, (byte) 0xBA, (byte) 0xC0};
        sendRouted(7, sixOctets, new Apdu.ConfirmedRequest(false, false, true, 0, MAX_APDU_1476, 11, 0, 0,
                ServiceChoice.READ_PROPERTY, readProperty(DEVICE_OID, PropertyIdentifier.OBJECT_NAME)));
        Apdu ack = nextRouted(7, sixOctets);
        assertThat(ack).isInstanceOf(Apdu.ComplexAck.class);
        assertThat(((Apdu.ComplexAck) ack).invokeId()).isEqualTo(11);

        byte[] mstpMac = {0x2A};
        sendRouted(9, mstpMac, new Apdu.ConfirmedRequest(false, false, true, 0, MAX_APDU_1476, 12, 0, 0,
                21, new byte[] {0x09, 0x00})); // VT-Open: not executed
        assertThat(nextRouted(9, mstpMac))
                .isEqualTo(new Apdu.Reject(12, (int) RejectReason.UNRECOGNIZED_SERVICE.value()));

        // A routed COV subscriber: the SimpleACK and the initial notification both go back through the router.
        sendRouted(9, mstpMac, new Apdu.ConfirmedRequest(false, false, true, 0, MAX_APDU_1476, 13, 0, 0,
                ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, AI1, false, 60)));
        assertThat(nextRouted(9, mstpMac)).isEqualTo(new Apdu.SimpleAck(13, ServiceChoice.SUBSCRIBE_COV));
        Apdu notification = nextRouted(9, mstpMac);
        assertThat(notification).isInstanceOf(Apdu.UnconfirmedRequest.class);
        assertThat(((Apdu.UnconfirmedRequest) notification).serviceChoice())
                .isEqualTo(ServiceChoice.UNCONFIRMED_COV_NOTIFICATION);
    }

    // ---- COV ----------------------------------------------------------------------------------------------------

    private static byte[] subscribeCov(long pid, ObjectIdentifier object, Boolean confirmed, long lifetime) {
        ByteWriter w = new ByteWriter(32);
        ValueCodec.writeContextUnsigned(w, 0, pid);
        ValueCodec.writeContextObjectId(w, 1, object);
        if (confirmed != null) {
            ValueCodec.writeContextBoolean(w, 2, confirmed);
        }
        if (lifetime >= 0) {
            ValueCodec.writeContextUnsigned(w, 3, lifetime);
        }
        return w.toByteArray();
    }

    @Test
    @Requirement({"REQ-COV-005", "REQ-COV-006", "REQ-COV-007", "REQ-COV-009"})
    void subscribeCovParameters() throws Exception {
        start(b -> { });
        // Lifetime without issue-confirmed (REQ-COV-009): rejected, nothing subscribed.
        sendConfirmed(1, ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, AI1, null, 60));
        assertThat(probe.next()).isEqualTo(new Apdu.Reject(1,
                (int) RejectReason.MISSING_REQUIRED_PARAMETER.value()));
        // Cancelling a subscription that does not exist succeeds (REQ-COV-005).
        sendConfirmed(2, ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, AI1, null, -1));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(2, ServiceChoice.SUBSCRIBE_COV));
        // Unknown object, Device object (REQ-COV-006).
        sendConfirmed(3, ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 9),
                false, 60));
        assertThat(errorInfo(probe.next(), ServiceChoice.SUBSCRIBE_COV).error().errorCode())
                .isEqualTo(ErrorCode.UNKNOWN_OBJECT);
        sendConfirmed(4, ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, DEVICE_OID, false, 60));
        assertThat(errorInfo(probe.next(), ServiceChoice.SUBSCRIBE_COV).error().errorCode())
                .isEqualTo(ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED);
        // Lifetime beyond the limit.
        sendConfirmed(5, ServiceChoice.SUBSCRIBE_COV, subscribeCov(1, AI1, false, 30L * 24 * 3600));
        ErrorCodec.ErrorInfo tooLong = errorInfo(probe.next(), ServiceChoice.SUBSCRIBE_COV);
        assertThat(tooLong.error().errorClass()).isEqualTo(ErrorClass.SERVICES);
        assertThat(tooLong.error().errorCode()).isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
        // Lifetime 0: indefinite, notifications report time-remaining 0 (REQ-COV-007).
        sendConfirmed(6, ServiceChoice.SUBSCRIBE_COV, subscribeCov(77, AI1, false, 0));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(6, ServiceChoice.SUBSCRIBE_COV));
        Apdu n = probe.next();
        assertThat(n).isInstanceOf(Apdu.UnconfirmedRequest.class);
        CovCodec.CovNotificationData data = CovCodec.decodeCovNotification(
                ((Apdu.UnconfirmedRequest) n).parameters(), DecodeLimits.DEFAULT);
        assertThat(data.subscriberProcessId()).isEqualTo(77);
        assertThat(data.timeRemaining()).isZero();
        assertThat(data.initiatingDevice()).isEqualTo(DEVICE_OID);
        // Cancellation of the real one.
        sendConfirmed(7, ServiceChoice.SUBSCRIBE_COV, subscribeCov(77, AI1, null, -1));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(7, ServiceChoice.SUBSCRIBE_COV));
        assertThat(server.statistics().activeSubscriptions()).isZero();
    }

    @Test
    @Requirement("SEC-SRV-004")
    void covSubscriptionsAreBounded() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxCovSubscriptions(10).maxCovSubscriptionsPerPeer(2).build()));
        for (int pid = 1; pid <= 2; pid++) {
            sendConfirmed(pid, ServiceChoice.SUBSCRIBE_COV, subscribeCov(pid, AI1, false, 60));
            assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(pid, ServiceChoice.SUBSCRIBE_COV));
            probe.next(); // initial notification
        }
        sendConfirmed(3, ServiceChoice.SUBSCRIBE_COV, subscribeCov(3, AI1, false, 60));
        ErrorCodec.ErrorInfo full = errorInfo(probe.next(), ServiceChoice.SUBSCRIBE_COV);
        assertThat(full.error().errorClass()).isEqualTo(ErrorClass.RESOURCES);
        assertThat(full.error().errorCode()).isEqualTo(ErrorCode.NO_SPACE_TO_ADD_LIST_ELEMENT);
        // A renewal does not take a new slot.
        sendConfirmed(4, ServiceChoice.SUBSCRIBE_COV, subscribeCov(2, AI1, false, 120));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(4, ServiceChoice.SUBSCRIBE_COV));
        assertThat(server.statistics().activeSubscriptions()).isEqualTo(2);
    }

    // ---- unconfirmed services -----------------------------------------------------------------------------------

    private void sendUnconfirmed(int service, byte[] params) throws Exception {
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.UnconfirmedRequest(service, params)),
                target());
    }

    @Test
    @Requirement({"REQ-DISC-002", "REQ-DISC-003", "REQ-APDU-015", "REQ-APDU-014"})
    void whoIsRangeAndMalformedUnconfirmed() throws Exception {
        start(b -> b.iAmReply(BACnetServer.IAmReply.UNICAST));
        sendUnconfirmed(ServiceChoice.WHO_IS, DiscoveryCodec.encodeWhoIs(ServerLoopbackTest.INSTANCE + 1, 4_000_000));
        probe.assertSilent(Duration.ofMillis(200));
        sendUnconfirmed(ServiceChoice.WHO_IS, DiscoveryCodec.encodeWhoIs(ServerLoopbackTest.INSTANCE,
                ServerLoopbackTest.INSTANCE));
        Apdu a = probe.next();
        assertThat(a).isInstanceOf(Apdu.UnconfirmedRequest.class);
        Apdu.UnconfirmedRequest iAm = (Apdu.UnconfirmedRequest) a;
        assertThat(iAm.serviceChoice()).isEqualTo(ServiceChoice.I_AM);
        DiscoveryCodec.IAm decoded = DiscoveryCodec.decodeIAm(iAm.parameters(), DecodeLimits.DEFAULT);
        assertThat(decoded.device()).isEqualTo(DEVICE_OID);
        assertThat(decoded.maxApduLength()).isEqualTo(1476);
        assertThat(decoded.segmentation()).isZero();
        assertThat(decoded.vendorId()).isEqualTo(999);
        // Who-Is with one limit only, and an unknown unconfirmed service: no answer.
        ByteWriter w = new ByteWriter(8);
        ValueCodec.writeContextUnsigned(w, 0, 5);
        sendUnconfirmed(ServiceChoice.WHO_IS, w.toByteArray());
        sendUnconfirmed(14, new byte[] {1, 2, 3});
        probe.assertSilent(Duration.ofMillis(200));
    }

    @Test
    @Requirement("SEC-SRV-004")
    void iAmAnswersAreRateLimited() throws Exception {
        start(b -> b.iAmReply(BACnetServer.IAmReply.UNICAST)
                .limits(ServerLimits.builder().maxIAmPerSecond(2).build()));
        for (int i = 0; i < 10; i++) {
            sendUnconfirmed(ServiceChoice.WHO_IS, new byte[0]);
        }
        int answers = 0;
        while (probe.receive(Duration.ofMillis(200)) != null) {
            answers++;
        }
        assertThat(answers).isBetween(1, 3);
        assertThat(events).anyMatch(e -> e.kind() == DiagnosticEvent.Kind.RATE_LIMITED);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void confirmedRequestsAreRateLimitedAndQueued() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxRequestsPerSecond(3).build()));
        for (int i = 0; i < 10; i++) {
            sendConfirmed(100 + i, ServiceChoice.READ_PROPERTY, readProperty(AI1, PropertyIdentifier.PRESENT_VALUE));
        }
        int answers = 0;
        while (probe.receive(Duration.ofMillis(200)) != null) {
            answers++;
        }
        assertThat(answers).isBetween(3, 4);
        assertThat(server.statistics().requestsDropped()).isGreaterThanOrEqualTo(6);
    }

    /** Counts the datagrams that arrive until the probe has been silent for 200 ms; {@code kind} filters them. */
    private int countAnswers(Class<? extends Apdu> kind) throws Exception {
        int n = 0;
        Received r;
        while ((r = probe.receive(Duration.ofMillis(200))) != null) {
            if (kind.isInstance(r.apdu())) {
                n++;
            }
        }
        return n;
    }

    @Test
    @Requirement("SEC-SRV-004")
    void rejectAndAbortRepliesAreRateLimited() throws Exception {
        start(b -> b.limits(ServerLimits.builder().maxErrorRepliesPerSecond(5).maxSegmentedRequests(0).build()));
        // 30 undecodable ReadProperty requests: each is processed and rejected, but at most a burst of 5 (plus what
        // the bucket refills meanwhile) Reject replies leave the server.
        for (int i = 0; i < 30; i++) {
            sendConfirmed(i, ServiceChoice.READ_PROPERTY, new byte[] {0x0C, 0x00, 0x00});
        }
        int rejects = countAnswers(Apdu.Reject.class);
        assertThat(rejects).isBetween(1, 7);
        assertThat(server.statistics().requestsRejected()).isEqualTo(30);
        assertThat(server.statistics().datagramsDropped()).isGreaterThanOrEqualTo(30 - rejects);
        assertThat(events).anyMatch(e -> e.kind() == DiagnosticEvent.Kind.RATE_LIMITED
                && e.detail().equals("error reply rate limit"));
        // A valid request is still answered: ordinary answers do not draw on the error budget.
        sendConfirmed(100, ServiceChoice.READ_PROPERTY, readProperty(AI1, PropertyIdentifier.PRESENT_VALUE));
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);

        // Segmented requests take the Abort path before the request queue: the same bound applies.
        Thread.sleep(1_100); // let the bucket refill
        for (int i = 0; i < 30; i++) {
            Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(true, true, true, 0, MAX_APDU_1476, 120 + i, 0, 4,
                    ServiceChoice.WRITE_PROPERTY_MULTIPLE, new byte[] {0x0C, 0x00});
            probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
        }
        assertThat(countAnswers(Apdu.Abort.class)).isBetween(1, 7);
        assertThat(server.statistics().requestsRejected()).isEqualTo(60);
    }

    @Test
    @Requirement({"SEC-SRV-004", "SEC-SRV-005"})
    void replayedAnswersAreRateLimited() throws Exception {
        // A spoofed source resending one invoke id must not get the cached answer at line rate (reflection).
        start(b -> b.limits(ServerLimits.builder().maxRequestsPerSecond(3).maxErrorRepliesPerSecond(2).build()));
        byte[] read = readProperty(AI1, PropertyIdentifier.PRESENT_VALUE);
        sendConfirmed(7, ServiceChoice.READ_PROPERTY, read);
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
        for (int i = 0; i < 20; i++) {
            sendConfirmed(7, ServiceChoice.READ_PROPERTY, read);
        }
        int acks = countAnswers(Apdu.ComplexAck.class);
        assertThat(acks).as("replayed ComplexACKs, held to the request rate").isBetween(1, 3);
        assertThat(server.statistics().duplicateRequests()).isEqualTo(20);
        assertThat(server.statistics().requestsServed()).as("executed once").isEqualTo(1);
        assertThat(server.statistics().requestsDropped()).isGreaterThanOrEqualTo(20 - acks);
        assertThat(events).anyMatch(e -> e.kind() == DiagnosticEvent.Kind.RATE_LIMITED
                && e.detail().equals("replayed answer rate limit"));

        // A cached Reject is held to the error-reply rate.
        Thread.sleep(1_100);
        byte[] bad = {0x0C, 0x00, 0x00};
        sendConfirmed(8, ServiceChoice.READ_PROPERTY, bad);
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        for (int i = 0; i < 20; i++) {
            sendConfirmed(8, ServiceChoice.READ_PROPERTY, bad);
        }
        assertThat(countAnswers(Apdu.Reject.class)).isBetween(1, 2);
        assertThat(server.statistics().requestsRejected()).as("rejected once").isEqualTo(1);
    }

    @Test
    @Requirement("SEC-SRV-006")
    void aBlockingWritePolicyDoesNotStopTheReceivePath() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        start(b -> b.iAmReply(BACnetServer.IAmReply.UNICAST).writePolicy(w -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        }));
        sendConfirmed(1, ServiceChoice.WRITE_PROPERTY, writeProperty(AO1, PropertyIdentifier.PRESENT_VALUE,
                new BACnetValue.Real(3f), 9));
        Thread.sleep(100);
        sendUnconfirmed(ServiceChoice.WHO_IS, new byte[0]);
        Apdu first = probe.next();
        assertThat(first).as("I-Am while the policy blocks").isInstanceOf(Apdu.UnconfirmedRequest.class);
        release.countDown();
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, ServiceChoice.WRITE_PROPERTY));
    }

    @Test
    @Requirement("SEC-SRV-007")
    void peerFilterDropsBeforeDecoding() throws Exception {
        start(b -> b.iAmReply(BACnetServer.IAmReply.UNICAST).peerFilter(a -> a.getPort() != probe.port()));
        sendUnconfirmed(ServiceChoice.WHO_IS, new byte[0]);
        sendConfirmed(1, ServiceChoice.READ_PROPERTY, readProperty(AI1, PropertyIdentifier.PRESENT_VALUE));
        probe.assertSilent(Duration.ofMillis(300));
        assertThat(server.statistics().datagramsDropped()).isEqualTo(2);
    }

    @Test
    @Requirement({"REQ-BVLL-001", "SEC-SRV-003"})
    void bbmdFunctionsAreRefused() throws Exception {
        start(b -> { });
        probe.send(new byte[] {(byte) 0x81, Bvlc.READ_BDT, 0x00, 0x04}, target());
        Received r = probe.receive(Duration.ofSeconds(2));
        assertThat(r).isNotNull();
        assertThat(r.bvlc().function()).isEqualTo(Bvlc.RESULT);
        assertThat(r.bvlc().resultCode()).isEqualTo(0x0020);
    }
}
