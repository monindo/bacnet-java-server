package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.DeviceManagementCodec;
import com.monindo.protocol.bacnet.apdu.DiscoveryCodec;
import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.Password;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.transport.Bvlc;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * DeviceCommunicationControl, ReinitializeDevice and time synchronisation on the wire (KB scenarios DM-001..DM-009):
 * refused by default, policy before password, the three communication states and their time duration, the
 * reinitialize handler after the SimpleACK, and silence on time synchronisation.
 */
@Timeout(30)
class ServerDeviceManagementTest {

    private static final ObjectIdentifier DEVICE_OID = ServerLoopbackTest.DEVICE_OID;
    private static final ObjectIdentifier AI1 = ServerLoopbackTest.AI1;
    private static final int DCC = ServiceChoice.DEVICE_COMMUNICATION_CONTROL;
    private static final int RD = ServiceChoice.REINITIALIZE_DEVICE;
    private static final Duration QUIET = Duration.ofMillis(300);

    private BACnetServer server;
    private ServerWireTest.Probe probe;
    private ScheduledThreadPoolExecutor scheduler;
    private final List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();

    private void start(Consumer<BACnetServer.Builder> custom) throws Exception {
        probe = new ServerWireTest.Probe();
        BACnetServer.Builder b = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "DM server")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(probe.port())
                .iAmReply(BACnetServer.IAmReply.UNICAST)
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
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private InetSocketAddress target() {
        return server.localAddress();
    }

    private void sendConfirmed(int invokeId, int service, byte[] params) throws Exception {
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, true, 0, 5, invokeId, 0, 0, service,
                params);
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
    }

    private void sendUnconfirmed(int service, byte[] params) throws Exception {
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.UnconfirmedRequest(service, params)),
                target());
    }

    private static byte[] dcc(int minutes, CommunicationState state, String password) {
        return DeviceManagementCodec.encodeDeviceCommunicationControl(minutes, state.value(),
                password == null ? null : Password.adopt(password.toCharArray()));
    }

    private static byte[] rd(int state, String password) {
        return DeviceManagementCodec.encodeReinitializeDevice(state, password == null ? null : Password.adopt(password.toCharArray()));
    }

    private static byte[] readName() {
        return PropertyCodec.encodeReadProperty(DEVICE_OID, PropertyReference.of(PropertyIdentifier.OBJECT_NAME), 64);
    }

    private static BACnetError error(Apdu apdu, int service) throws Exception {
        assertThat(apdu).isInstanceOf(Apdu.Error.class);
        Apdu.Error e = (Apdu.Error) apdu;
        assertThat(e.serviceChoice()).isEqualTo(service);
        return ErrorCodec.decodeError(service, e.parameters(), DecodeLimits.DEFAULT).error();
    }

    private static byte[] subscribeCov(long pid, ObjectIdentifier object) {
        ByteWriter w = new ByteWriter(32);
        ValueCodec.writeContextUnsigned(w, 0, pid);
        ValueCodec.writeContextObjectId(w, 1, object);
        ValueCodec.writeContextBoolean(w, 2, false);
        ValueCodec.writeContextUnsigned(w, 3, 600);
        return w.toByteArray();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(condition.getAsBoolean()).as("condition reached").isTrue();
    }

    private static final BACnetError DENIED = new BACnetError(ErrorClass.SERVICES, ErrorCode.SERVICE_REQUEST_DENIED);
    private static final BACnetError PASSWORD = new BACnetError(ErrorClass.SECURITY, ErrorCode.PASSWORD_FAILURE);

    // ---- security defaults --------------------------------------------------------------------------------------

    @Test
    @Requirement("SEC-SRV-009")
    void deviceControlIsDeniedByDefault() throws Exception {
        start(b -> { });
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.DISABLED, null));
        assertThat(error(probe.next(), DCC)).isEqualTo(DENIED);
        sendConfirmed(2, RD, rd(DeviceManagementCodec.RD_WARMSTART, "any"));
        assertThat(error(probe.next(), RD)).isEqualTo(DENIED);
        assertThat(server.communicationState()).isEqualTo(CommunicationState.ENABLED);
        sendConfirmed(3, ServiceChoice.READ_PROPERTY, readName());
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
        assertThat(server.statistics().deviceControlDenied()).isEqualTo(2);
        assertThat(server.statistics().deviceControlAccepted()).isZero();
        await(() -> events.stream().filter(e -> e.kind() == DiagnosticEvent.Kind.DEVICE_CONTROL_DENIED).count() == 2);
        assertThat(DiagnosticEvent.Kind.DEVICE_CONTROL_DENIED.securityRelevant()).isTrue();
        assertThat(DiagnosticEvent.Kind.DEVICE_CONTROL_ACCEPTED.securityRelevant()).isTrue();
    }

    @Test
    @Requirement("SEC-SRV-009")
    void aThrowingPolicyRefuses() throws Exception {
        start(b -> b.deviceControlPolicy(r -> {
            throw new IllegalStateException("policy bug");
        }).reinitializeHandler(r -> { }));
        sendConfirmed(1, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, null));
        assertThat(error(probe.next(), DCC)).isEqualTo(DENIED);
        assertThat(server.statistics().listenerFailures()).isEqualTo(1);
        assertThat(server.communicationState()).isEqualTo(CommunicationState.ENABLED);
    }

    @Test
    @Requirement("SEC-SRV-009")
    void policiesSeeTheRequestAndCombine() throws Exception {
        List<RemoteDeviceControl> seen = new CopyOnWriteArrayList<>();
        DeviceControlPolicy recording = r -> seen.add(r);
        DeviceControlPolicy local = DeviceControlPolicy.fromAddresses(List.of(InetAddress.getLoopbackAddress()));
        start(b -> b.deviceControlPolicy(recording.and(local).and(DeviceControlPolicy.allowAll())));
        sendConfirmed(1, DCC, dcc(5, CommunicationState.INITIATION_DISABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
        assertThat(seen).hasSize(1);
        RemoteDeviceControl.CommunicationControl c = (RemoteDeviceControl.CommunicationControl) seen.get(0);
        assertThat(c.state()).isEqualTo(CommunicationState.INITIATION_DISABLED);
        assertThat(c.duration()).isEqualTo(Duration.ofMinutes(5));
        assertThat(c.optionalDuration()).hasValue(Duration.ofMinutes(5));
        assertThat(c.peer().socketAddress().getPort()).isEqualTo(probe.port());
        assertThat(c.toString()).doesNotContainIgnoringCase("password");

        DeviceControlPolicy remoteOnly = DeviceControlPolicy.fromAddresses(List.of(InetAddress.getByName("192.0.2.1")));
        assertThat(remoteOnly.permits(c)).isFalse();
        assertThat(DeviceControlPolicy.denyAll().permits(c)).isFalse();
        assertThat(DeviceControlPolicy.allowAll().and(DeviceControlPolicy.denyAll()).permits(c)).isFalse();
    }

    // ---- password -----------------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-DCC-005", "SEC-SRV-009", "SEC-SECRET-001"})
    void aWrongOrMissingPasswordGivesPasswordFailure() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).deviceControlPassword("s3cret".toCharArray())
                .reinitializeHandler(r -> { }));
        sendConfirmed(1, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, "wrong"));
        assertThat(error(probe.next(), DCC)).isEqualTo(PASSWORD);
        sendConfirmed(2, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, null));
        assertThat(error(probe.next(), DCC)).isEqualTo(PASSWORD);
        sendConfirmed(3, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, "s3cretX"));
        assertThat(error(probe.next(), DCC)).isEqualTo(PASSWORD);
        assertThat(server.communicationState()).isEqualTo(CommunicationState.ENABLED);
        sendConfirmed(4, RD, rd(DeviceManagementCodec.RD_WARMSTART, "S3cret"));
        assertThat(error(probe.next(), RD)).isEqualTo(PASSWORD);
        // The right one.
        sendConfirmed(5, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, "s3cret"));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(5, DCC));
        await(() -> server.communicationState() == CommunicationState.INITIATION_DISABLED);
        assertThat(server.statistics().deviceControlDenied()).isEqualTo(4);
        assertThat(server.statistics().deviceControlAccepted()).isEqualTo(1);
    }

    /** DCC disable-initiation with a password written by hand: any charset code and octets. */
    private static byte[] dccWithRawPassword(int charset, byte[] octets) {
        ByteWriter w = new ByteWriter(128);
        w.bytes(dcc(-1, CommunicationState.INITIATION_DISABLED, null));
        com.monindo.protocol.bacnet.codec.TagCodec.write(w, 2, true, octets.length + 1);
        w.u8(charset).bytes(octets);
        return w.toByteArray();
    }

    @Test
    @Requirement({"REQ-DCC-005", "SEC-SECRET-001", "SEC-SRV-009"})
    void passwordsAreComparedAsCharactersWhateverTheirEncoding() throws Exception {
        String secret = "pässwörd";
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).deviceControlPassword(secret.toCharArray()));
        // ISO 8859-1 (charset 5) and UTF-8 (charset 0) spell the same characters.
        sendConfirmed(1, DCC, dccWithRawPassword(5, secret.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
        sendConfirmed(2, DCC, dccWithRawPassword(0, secret.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(2, DCC));
        // The ISO 8859-1 octets read as UTF-8 are malformed: Reject, not a password failure.
        sendConfirmed(3, DCC, dccWithRawPassword(0, secret.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        // Other character sets (UCS-2 here) are refused.
        sendConfirmed(4, DCC, dccWithRawPassword(4, secret.getBytes(java.nio.charset.StandardCharsets.UTF_16BE)));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        // 21 characters, and an empty password: refused before any comparison.
        sendConfirmed(5, DCC, dccWithRawPassword(0, "123456789012345678901".getBytes(
                java.nio.charset.StandardCharsets.US_ASCII)));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        sendConfirmed(6, DCC, dccWithRawPassword(0, new byte[0]));
        assertThat(probe.next()).isInstanceOf(Apdu.Reject.class);
        // A prefix of the password is wrong.
        sendConfirmed(7, DCC, dccWithRawPassword(0, "pässw".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(error(probe.next(), DCC)).isEqualTo(PASSWORD);
        assertThat(server.statistics().deviceControlAccepted()).isEqualTo(2);
        assertThat(events).allSatisfy(e -> assertThat(e.toString()).doesNotContain(secret));
    }

    @Test
    @Requirement("SEC-SECRET-001")
    void theLongestPasswordIsAccepted() throws Exception {
        String longest = "ABCDEFGHIJKLMNOPQRS€"; // 20 characters, 22 UTF-8 octets
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).deviceControlPassword(longest.toCharArray())
                .reinitializeHandler(r -> { }));
        sendConfirmed(1, RD, rd(DeviceManagementCodec.RD_COLDSTART, longest));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, RD));
        sendConfirmed(2, RD, rd(DeviceManagementCodec.RD_COLDSTART, longest.substring(0, 19)));
        assertThat(error(probe.next(), RD)).isEqualTo(PASSWORD);
    }

    @Test
    @Requirement("SEC-SRV-009")
    void thePolicyIsCheckedBeforeThePassword() throws Exception {
        start(b -> b.deviceControlPassword("s3cret".toCharArray()));
        // Wrong and right password alike: a refused peer learns nothing about the password.
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.DISABLED, "wrong"));
        assertThat(error(probe.next(), DCC)).isEqualTo(DENIED);
        sendConfirmed(2, DCC, dcc(-1, CommunicationState.DISABLED, "s3cret"));
        assertThat(error(probe.next(), DCC)).isEqualTo(DENIED);
    }

    @Test
    @Requirement("SEC-SRV-009")
    void withoutAConfiguredPasswordARequestPasswordIsIgnored() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()));
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.ENABLED, "whatever"));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
    }

    @Test
    @Requirement("SEC-SECRET-001")
    void theConfiguredPasswordIsOverwrittenOnClose() throws Exception {
        char[] mine = "Tr0ub4dor".toCharArray();
        start(b -> b.deviceControlPassword(mine));
        DefaultBACnetServer impl = (DefaultBACnetServer) server;
        assertThat(impl.deviceControlPasswordCleared()).isFalse();
        server.close();
        assertThat(impl.deviceControlPasswordCleared()).isTrue();
        assertThat(new String(mine)).as("the caller's array is the caller's").isEqualTo("Tr0ub4dor");
    }

    @Test
    @Requirement({"SEC-SRV-009", "SEC-SECRET-001"})
    void passwordsNeverReachDiagnostics() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).deviceControlPassword("Tr0ub4dor".toCharArray())
                .reinitializeHandler(r -> { }));
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.ENABLED, "Hunter2xyz"));
        assertThat(error(probe.next(), DCC)).isEqualTo(PASSWORD);
        sendConfirmed(2, RD, rd(DeviceManagementCodec.RD_COLDSTART, "Tr0ub4dor"));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(2, RD));
        await(() -> events.stream().anyMatch(e -> e.kind() == DiagnosticEvent.Kind.DEVICE_CONTROL_ACCEPTED));
        assertThat(events).isNotEmpty();
        for (DiagnosticEvent e : events) {
            assertThat(e.detail()).doesNotContain("Hunter2xyz").doesNotContain("Tr0ub4dor");
        }
    }

    // ---- communication states -----------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-DCC-001", "REQ-DCC-002"})
    void disableInitiationAnswersRequestsButInitiatesNothing() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()));
        sendConfirmed(1, ServiceChoice.SUBSCRIBE_COV, subscribeCov(7, AI1));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, ServiceChoice.SUBSCRIBE_COV));
        assertThat(probe.next()).isInstanceOf(Apdu.UnconfirmedRequest.class); // initial notification

        sendConfirmed(2, DCC, dcc(-1, CommunicationState.INITIATION_DISABLED, null)); // KB DM-001
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(2, DCC));
        await(() -> server.communicationState() == CommunicationState.INITIATION_DISABLED);

        // Requests are still answered, Who-Is with I-Am included.
        sendConfirmed(3, ServiceChoice.READ_PROPERTY, readName());
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
        sendUnconfirmed(ServiceChoice.WHO_IS, DiscoveryCodec.encodeWhoIs(-1, -1));
        Apdu iAm = probe.next();
        assertThat(((Apdu.UnconfirmedRequest) iAm).serviceChoice()).isEqualTo(ServiceChoice.I_AM);
        // Nothing initiated: no COV notification on a change, no I-Have.
        long sent = server.statistics().covNotificationsSent();
        server.updatePresentValue(AI1, new BACnetValue.Real(40f));
        sendUnconfirmed(ServiceChoice.WHO_HAS, DiscoveryCodec.encodeWhoHas(AI1, null, 64));
        probe.assertSilent(QUIET);
        // A new subscription is accepted, without its initial notification.
        sendConfirmed(4, ServiceChoice.SUBSCRIBE_COV, subscribeCov(8, AI1));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(4, ServiceChoice.SUBSCRIBE_COV));
        probe.assertSilent(QUIET);
        assertThat(server.statistics().covNotificationsSent()).isEqualTo(sent);

        // Enable again: changes are notified.
        sendConfirmed(5, DCC, dcc(-1, CommunicationState.ENABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(5, DCC));
        await(() -> server.communicationState() == CommunicationState.ENABLED);
        server.updatePresentValue(AI1, new BACnetValue.Real(50f));
        assertThat(probe.next()).isInstanceOf(Apdu.UnconfirmedRequest.class);
    }

    @Test
    @Requirement({"REQ-DCC-003", "REQ-DCC-004"})
    void disableDropsEverythingButDeviceControl() throws Exception {
        List<RemoteDeviceControl.Reinitialize> restarts = new CopyOnWriteArrayList<>();
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).reinitializeHandler(restarts::add));
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.DISABLED, null)); // KB DM-002
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
        await(() -> server.communicationState() == CommunicationState.DISABLED);

        long dropped = server.statistics().datagramsDropped();
        sendConfirmed(2, ServiceChoice.READ_PROPERTY, readName());
        sendUnconfirmed(ServiceChoice.WHO_IS, DiscoveryCodec.encodeWhoIs(-1, -1));
        probe.send(new byte[] {(byte) 0x81, Bvlc.READ_BDT, 0x00, 0x04}, target()); // no BVLC NAK either
        probe.assertSilent(QUIET);
        await(() -> server.statistics().datagramsDropped() >= dropped + 3);

        // ReinitializeDevice is processed while disabled.
        sendConfirmed(3, RD, rd(DeviceManagementCodec.RD_WARMSTART, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(3, RD));
        await(() -> restarts.size() == 1);
        // So is DeviceCommunicationControl enable (REQ-DCC-004).
        sendConfirmed(4, DCC, dcc(-1, CommunicationState.ENABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(4, DCC));
        await(() -> server.communicationState() == CommunicationState.ENABLED);
        sendConfirmed(5, ServiceChoice.READ_PROPERTY, readName());
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);
    }

    @Test
    @Requirement({"REQ-DCC-003", "REQ-DCC-004", "SEC-SRV-009"})
    void aRequestSentAsSoonAsTheEnableAckArrivesIsAnswered() throws Exception {
        // Found in the lab (KB DM-008): ENABLE took effect after its SimpleACK was sent, so a request sent the moment
        // the ACK arrived could still be dropped as "disabled". The hook holds the worker after each answer is sent,
        // which widens that window; no waiting on the server's state here.
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()));
        ((DefaultBACnetServer) server).onAnswerSent(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        int invoke = 1;
        for (int round = 0; round < 3; round++) {
            sendConfirmed(invoke, DCC, dcc(5, CommunicationState.DISABLED, null));
            assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(invoke, DCC));
            invoke++;
            sendConfirmed(invoke, DCC, dcc(-1, CommunicationState.ENABLED, null));
            assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(invoke, DCC));
            invoke++;
            sendConfirmed(invoke, ServiceChoice.READ_PROPERTY, readName());
            Apdu answer = probe.next();
            assertThat(answer).as("round " + round).isInstanceOf(Apdu.ComplexAck.class);
            assertThat(answer.invokeId()).isEqualTo(invoke);
            invoke = (invoke + 1) % 250;
        }
    }

    @Test
    @Requirement({"REQ-DCC-001", "REQ-DCC-004"})
    void theTimeDurationEndsTheDisabledState() throws Exception {
        // Minutes become 300 ms, so that a 1-minute duration (KB DM-001, DM-008) can be observed.
        scheduler = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                return unit == TimeUnit.MINUTES ? super.schedule(command, delay * 300, TimeUnit.MILLISECONDS)
                        : super.schedule(command, delay, unit);
            }
        };
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).scheduler(scheduler));
        sendConfirmed(1, DCC, dcc(1, CommunicationState.DISABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
        await(() -> server.communicationState() == CommunicationState.ENABLED);
        sendConfirmed(2, ServiceChoice.READ_PROPERTY, readName());
        assertThat(probe.next()).isInstanceOf(Apdu.ComplexAck.class);

        // A later request replaces the timer: disable for 1 minute, then disable-initiation without a duration.
        sendConfirmed(3, DCC, dcc(1, CommunicationState.INITIATION_DISABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(3, DCC));
        sendConfirmed(4, DCC, dcc(-1, CommunicationState.INITIATION_DISABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(4, DCC));
        TimeUnit.MILLISECONDS.sleep(700);
        assertThat(server.communicationState()).isEqualTo(CommunicationState.INITIATION_DISABLED);

        // The application can always re-enable locally.
        server.enableCommunication();
        assertThat(server.communicationState()).isEqualTo(CommunicationState.ENABLED);
    }

    @Test
    @Requirement({"SEC-SRV-005", "SEC-SRV-009"})
    void aRetransmittedDeviceControlIsExecutedOnce() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()));
        byte[] params = dcc(-1, CommunicationState.INITIATION_DISABLED, null);
        sendConfirmed(9, DCC, params);
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(9, DCC));
        sendConfirmed(9, DCC, params);
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(9, DCC));
        assertThat(server.statistics().deviceControlAccepted()).isEqualTo(1);
        assertThat(server.statistics().duplicateRequests()).isEqualTo(1);
    }

    @Test
    @Requirement({"SEC-SECRET-001", "SEC-SRV-009"})
    void requestPasswordsAreOverwrittenOnEveryPath() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll())
                .deviceControlPassword("filister".toCharArray()));
        DefaultBACnetServer impl = (DefaultBACnetServer) server;
        List<byte[]> overwritten = new CopyOnWriteArrayList<>();
        impl.onParametersOverwritten(overwritten::add);

        sendConfirmed(11, DCC, dcc(-1, CommunicationState.INITIATION_DISABLED, "filister")); // executed
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(11, DCC));
        sendConfirmed(11, DCC, dcc(-1, CommunicationState.INITIATION_DISABLED, "filister")); // replayed
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(11, DCC));
        sendConfirmed(12, RD, rd(ReinitializedState.WARMSTART.value(), "wrong")); // refused (no handler)
        assertThat(probe.next()).isInstanceOf(Apdu.Error.class);
        Apdu.ConfirmedRequest segmented = new Apdu.ConfirmedRequest(true, true, true, 0, 5, 13, 0, 4, DCC,
                dcc(-1, CommunicationState.ENABLED, "filister"));
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, segmented), target()); // first of two segments
        assertThat(probe.next()).isInstanceOf(Apdu.SegmentAck.class);
        await(() -> overwritten.size() == 4);
        assertThat(overwritten).allSatisfy(p -> assertThat(p).isNotEmpty().containsOnly((byte) 0));

        // The datagram handed over by the transport is overwritten too, once decoded.
        byte[] datagram = Frames.unicast(BACnetAddress.ip(target()), true, new Apdu.ConfirmedRequest(false, false,
                true, 0, 5, 14, 0, 0, RD, rd(ReinitializedState.COLDSTART.value(), "filister")));
        impl.onDatagram(datagram, datagram.length, new InetSocketAddress(InetAddress.getLoopbackAddress(),
                probe.port()));
        assertThat(datagram).containsOnly((byte) 0);
        assertThat(probe.next()).isInstanceOf(Apdu.Error.class); // no reinitialize handler
        await(() -> overwritten.size() == 5);
        assertThat(overwritten.get(4)).containsOnly((byte) 0);
    }

    // ---- ReinitializeDevice -------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-RD-001", "REQ-RD-002"})
    void reinitializeIsAcknowledgedBeforeTheHandlerRuns() throws Exception {
        List<RemoteDeviceControl.Reinitialize> restarts = new CopyOnWriteArrayList<>();
        AtomicLong sentWhenCalled = new AtomicLong(-1);
        CountDownLatch called = new CountDownLatch(1);
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()).reinitializeHandler(r -> {
            sentWhenCalled.set(server.statistics().datagramsSent());
            restarts.add(r);
            called.countDown();
        }));
        long sentBefore = server.statistics().datagramsSent();
        sendConfirmed(1, RD, rd(DeviceManagementCodec.RD_WARMSTART, null)); // KB DM-004
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, RD));
        assertThat(called.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(sentWhenCalled.get()).as("the SimpleACK was sent first").isGreaterThan(sentBefore);
        assertThat(restarts.get(0).state()).isEqualTo(ReinitializedState.WARMSTART);
        assertThat(restarts.get(0).peer().socketAddress().getPort()).isEqualTo(probe.port());

        // An undefined state is rejected (KB DM-005); backup and restore states are not supported.
        sendConfirmed(2, RD, rd(99, null));
        assertThat(probe.next()).isEqualTo(new Apdu.Reject(2, (int) RejectReason.PARAMETER_OUT_OF_RANGE.value()));
        for (int state = 2; state <= 6; state++) {
            sendConfirmed(10 + state, RD, rd(state, null));
            assertThat(error(probe.next(), RD)).isEqualTo(new BACnetError(ErrorClass.SERVICES,
                    ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED));
        }
        sendConfirmed(20, RD, rd(DeviceManagementCodec.RD_ACTIVATE_CHANGES, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(20, RD));
        sendConfirmed(21, RD, rd(DeviceManagementCodec.RD_COLDSTART, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(21, RD));
        await(() -> restarts.size() == 3);
        assertThat(restarts).extracting(RemoteDeviceControl.Reinitialize::state).containsExactly(
                ReinitializedState.WARMSTART,
                ReinitializedState.ACTIVATE_CHANGES,
                ReinitializedState.COLDSTART);
        // Nothing restarted by the library itself.
        assertThat(server.isRunning()).isTrue();
    }

    @Test
    @Requirement("SEC-SRV-009")
    void reinitializeWithoutAHandlerIsRefused() throws Exception {
        start(b -> b.deviceControlPolicy(DeviceControlPolicy.allowAll()));
        sendConfirmed(1, RD, rd(DeviceManagementCodec.RD_COLDSTART, null));
        assertThat(error(probe.next(), RD)).isEqualTo(DENIED);
    }

    // ---- time synchronisation -----------------------------------------------------------------------------------

    private List<Integer> servicesSupported() throws Exception {
        sendConfirmed(99, ServiceChoice.READ_PROPERTY, PropertyCodec.encodeReadProperty(DEVICE_OID,
                PropertyReference.of(PropertyIdentifier.PROTOCOL_SERVICES_SUPPORTED), 64));
        Apdu.ComplexAck ack = (Apdu.ComplexAck) probe.next();
        BACnetValue.BitString bits = (BACnetValue.BitString) PropertyCodec.decodeReadPropertyAck(ack.parameters(),
                DecodeLimits.DEFAULT).values().get(0);
        List<Integer> set = new ArrayList<>();
        for (int i = 0; i < bits.length(); i++) {
            if (bits.get(i)) {
                set.add(i);
            }
        }
        return set;
    }

    @Test
    @Requirement({"REQ-TS-001", "REQ-DEV-CAP"})
    void timeSynchronizationIsSilentAndReachesTheListener() throws Exception {
        List<TimeSynchronization> received = new CopyOnWriteArrayList<>();
        start(b -> b.timeSyncListener(received::add).deviceControlPolicy(DeviceControlPolicy.allowAll()));
        BACnetValue.Date date = new BACnetValue.Date(2026, 12, 4, 5);
        BACnetValue.Time time = new BACnetValue.Time(10, 30, 0, 0);
        sendUnconfirmed(ServiceChoice.TIME_SYNCHRONIZATION, DeviceManagementCodec.encodeTimeSynchronization(date, time)); // DM-006
        sendUnconfirmed(ServiceChoice.UTC_TIME_SYNCHRONIZATION, DeviceManagementCodec.encodeTimeSynchronization(date, time));
        probe.assertSilent(Duration.ofSeconds(1)); // unconfirmed: no reply
        await(() -> received.size() == 2);
        assertThat(received).extracting(TimeSynchronization::utc).containsExactly(false, true);
        assertThat(received.get(0).date()).isEqualTo(date);
        assertThat(received.get(0).time()).isEqualTo(time);
        assertThat(server.statistics().timeSynchronizations()).isEqualTo(2);
        assertThat(servicesSupported()).contains(17, 20, 32, 36);

        // A malformed one is dropped silently too.
        sendUnconfirmed(ServiceChoice.TIME_SYNCHRONIZATION, new byte[] {0x21, 0x01});
        probe.assertSilent(QUIET);
        assertThat(received).hasSize(2);

        // While communication is disabled, time synchronisation is dropped with everything else.
        sendConfirmed(1, DCC, dcc(-1, CommunicationState.DISABLED, null));
        assertThat(probe.next()).isEqualTo(new Apdu.SimpleAck(1, DCC));
        await(() -> server.communicationState() == CommunicationState.DISABLED);
        sendUnconfirmed(ServiceChoice.UTC_TIME_SYNCHRONIZATION, DeviceManagementCodec.encodeTimeSynchronization(date, time));
        probe.assertSilent(QUIET);
        assertThat(server.statistics().timeSynchronizations()).isEqualTo(2);
    }

    @Test
    @Requirement({"REQ-TS-001", "REQ-DEV-CAP"})
    void withoutAListenerTimeSynchronizationIsCountedOnly() throws Exception {
        start(b -> { });
        BACnetValue.Date date = new BACnetValue.Date(2026, 12, 4, 5);
        BACnetValue.Time time = new BACnetValue.Time(10, 30, 0, 0);
        sendUnconfirmed(ServiceChoice.UTC_TIME_SYNCHRONIZATION, DeviceManagementCodec.encodeTimeSynchronization(date, time)); // DM-007
        probe.assertSilent(Duration.ofSeconds(1));
        await(() -> server.statistics().timeSynchronizations() == 1);
        assertThat(servicesSupported()).doesNotContain(32, 36).contains(17, 20);
    }
}
