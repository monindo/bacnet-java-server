package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.kb.Requirement;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;

/** Argument checks of the server API, and its secure defaults. */
class ServerApiValidationTest {

    @Test
    @Requirement("SEC-SRV-008")
    void builderNeedsExplicitIdentityAndBindAddress() throws Exception {
        assertThatThrownBy(() -> BACnetServer.builder().vendor(1, "v").bindAllInterfaces().build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("device");
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "d").bindAllInterfaces().build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("vendor");
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "d").vendor(1, "v").build())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BACnetServer.builder().device(4_194_303, "d"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().device(1, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().vendor(65_536, "v"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "d").vendor(1, "v")
                .bindAddress(InetAddress.getByName("::1")).broadcastPort(47808).build())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> BACnetServer.builder().device(1, "d").vendor(1, "v")
                .bindAddress(InetAddress.getByName("::")).build())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("one bindAddress");
        assertThatThrownBy(() -> BACnetServer.builder().multicastGroup(InetAddress.getByName("::1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().port(70_000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().retries(11)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BACnetServer.builder().writePolicy(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void theNotificationQueueHoldsAtLeastOneNotificationPerSubscription() {
        assertThat(DefaultBACnetServer.tsmLimits(ServerLimits.defaults()).maxQueuedTotal()).isEqualTo(4096);
        assertThat(DefaultBACnetServer.tsmLimits(ServerLimits.builder().maxCovSubscriptions(10_000).build())
                .maxQueuedTotal()).isEqualTo(10_000);
    }

    @Test
    @Requirement("SEC-SRV-001")
    void writePolicies() throws Exception {
        InetAddress allowed = InetAddress.getByName("192.0.2.10");
        RemoteWrite fromAllowed = write(allowed);
        RemoteWrite fromOther = write(InetAddress.getByName("192.0.2.11"));
        assertThat(WritePolicy.denyAll().permits(fromAllowed)).isFalse();
        assertThat(WritePolicy.allowAll().permits(fromOther)).isTrue();
        WritePolicy byAddress = WritePolicy.fromAddresses(Set.of(allowed));
        assertThat(byAddress.permits(fromAllowed)).isTrue();
        assertThat(byAddress.permits(fromOther)).isFalse();
        assertThat(byAddress.and(WritePolicy.denyAll()).permits(fromAllowed)).isFalse();
        assertThat(byAddress.and(WritePolicy.allowAll()).permits(fromAllowed)).isTrue();
    }

    private static RemoteWrite write(InetAddress from) {
        return new RemoteWrite(Instant.now(), BACnetAddress.ip(new InetSocketAddress(from, 47808)),
                ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1), PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Real(1f), Priority.LOWEST);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void limitsDefaultsAndRanges() {
        ServerLimits d = ServerLimits.defaults();
        assertThat(d.maxObjects()).isEqualTo(10_000);
        assertThat(d.maxCovSubscriptions()).isEqualTo(256);
        assertThat(d.maxCovSubscriptionsPerPeer()).isEqualTo(32);
        assertThat(d.maxCovLifetime()).isEqualTo(Duration.ofHours(24));
        assertThat(d.maxSegmentsPerResponse()).isEqualTo(64);
        assertThat(d.maxIAmPerSecond()).isEqualTo(10);
        assertThat(d.maxRequestsPerSecond()).isEqualTo(1000);
        assertThat(d.maxErrorRepliesPerSecond()).isEqualTo(20);
        assertThat(d.proposedWindowSize()).isEqualTo(16);
        assertThat(d.maxFileSize()).isEqualTo(1 << 20);
        assertThat(d.maxLogBufferSize()).isEqualTo(10_000);
        assertThatThrownBy(() -> ServerLimits.builder().maxSegmentsPerResponse(3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().maxCovLifetime(Duration.ofDays(31)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().proposedWindowSize(128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().maxObjects(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void everyLimitCanBeSetAndIsRangeChecked() {
        ServerLimits l = ServerLimits.builder().maxObjects(10).maxQueuedRequests(11).maxRequestsPerSecond(12)
                .maxErrorRepliesPerSecond(13).maxIAmPerSecond(14).maxCovSubscriptions(15)
                .maxCovSubscriptionsPerPeer(16).maxCovLifetime(Duration.ofHours(9)).maxSegmentsPerResponse(8)
                .maxSegmentedResponses(17).maxSegmentedResponsesPerPeer(18).proposedWindowSize(19)
                .duplicateCacheSize(0).maxNestingDepth(20).maxDecodedValues(21).maxDiagnosticEventsPerSecond(22)
                .build();
        assertThat(List.of(l.maxObjects(), l.maxQueuedRequests(), l.maxRequestsPerSecond(),
                l.maxErrorRepliesPerSecond(), l.maxIAmPerSecond(), l.maxCovSubscriptions(),
                l.maxCovSubscriptionsPerPeer(), l.maxSegmentsPerResponse(), l.maxSegmentedResponses(),
                l.maxSegmentedResponsesPerPeer(), l.proposedWindowSize(), l.duplicateCacheSize(), l.maxNestingDepth(),
                l.maxDecodedValues(), l.maxDiagnosticEventsPerSecond()))
                .containsExactly(10, 11, 12, 13, 14, 15, 16, 8, 17, 18, 19, 0, 20, 21, 22);
        assertThat(l.maxCovLifetime()).isEqualTo(Duration.ofHours(9));
        ServerLimits files = ServerLimits.builder().maxFileSize(0).maxLogBufferSize(1).build();
        assertThat(files.maxFileSize()).isZero();
        assertThat(files.maxLogBufferSize()).isEqualTo(1);
        assertThat(ServerLimits.builder().maxFileSize(64 << 20).maxLogBufferSize(1_000_000).build().maxFileSize())
                .isEqualTo(64 << 20);
        ServerLimits.Builder b = ServerLimits.builder();
        List<Runnable> bad = List.of(() -> b.maxQueuedRequests(0), () -> b.maxErrorRepliesPerSecond(0),
                () -> b.maxSegmentedResponsesPerPeer(-1), () -> b.duplicateCacheSize(-1), () -> b.maxNestingDepth(0),
                () -> b.maxDecodedValues(0), () -> b.maxDiagnosticEventsPerSecond(0),
                () -> b.maxCovLifetime(Duration.ofHours(7)), () -> b.maxFileSize(-1),
                () -> b.maxFileSize((64 << 20) + 1), () -> b.maxLogBufferSize(0),
                () -> b.maxLogBufferSize(1_000_001));
        for (Runnable r : bad) {
            assertThatThrownBy(r::run).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> b.maxCovLifetime(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @Requirement("SEC-SRV-008")
    void optionalSettingsAreCheckedAndSuppliedExecutorsAreUsed() throws Exception {
        BACnetServer.Builder b = BACnetServer.builder();
        assertThatThrownBy(() -> b.modelName("x".repeat(LocalObject.MAX_TEXT + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.broadcastAddress(InetAddress.getByName("::1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.broadcastPort(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.segmentTimeout(Duration.ofMillis(10))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.callbackExecutor(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> b.scheduler(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> b.threadFactory(null)).isInstanceOf(NullPointerException.class);

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        ExecutorService callbacks = Executors.newSingleThreadExecutor();
        try {
            BACnetServer s = BACnetServer.builder().device(6, "opt").vendor(999, "t")
                    .modelName("Model").firmwareRevision("1.0").applicationSoftwareVersion("0.1")
                    .description("Test server").location("Lab")
                    .bindAddress(InetAddress.getLoopbackAddress()).port(0)
                    .broadcastAddress(InetAddress.getLoopbackAddress()).broadcastPort(47999)
                    .segmentTimeout(Duration.ofSeconds(2)).announceOnStart(false)
                    .callbackExecutor(callbacks).scheduler(scheduler)
                    .threadFactory(Thread.ofPlatform().daemon().factory())
                    .build();
            s.start();
            assertThat(s.device().instance()).isEqualTo(6);
            s.close();
            // Executors supplied by the application are not shut down by close().
            assertThat(scheduler.isShutdown()).isFalse();
            assertThat(callbacks.isShutdown()).isFalse();
        } finally {
            scheduler.shutdownNow();
            callbacks.shutdownNow();
        }
    }

    @Test
    void localObjectChecks() {
        assertThatThrownBy(() -> LocalObject.analogValue(1, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "x".repeat(LocalObject.MAX_TEXT + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogInput(1, "a").writable())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").reversePolarity())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").range(5f, 1f))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").covIncrement(Float.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.multiStateValue(1, "m", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.multiStateValue(1, "m", 2).stateText(List.of("one")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").range(0f, 10f).presentValue(11f).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").relinquishDefault(new BACnetValue.Real(0f)).build())
                .isInstanceOf(IllegalArgumentException.class);
        LocalObject ok = LocalObject.multiStateValue(1, "m", 2).presentValue(2).build();
        assertThat(ok.checkPresentValue(new BACnetValue.Unsigned(3))).isEqualTo("range");
        assertThat(ok.checkPresentValue(new BACnetValue.Real(1f))).isEqualTo("datatype");
        assertThat(ok.checkPresentValue(new BACnetValue.Unsigned(1))).isNull();
        assertThat(LocalObject.analogOutput(1, "o").build().access()).isEqualTo(LocalObject.Access.COMMANDABLE);
        assertThat(LocalObject.binaryInput(1, "i").build().access()).isEqualTo(LocalObject.Access.READ_ONLY);
    }

    @Test
    void lifecycleAndLocalApi() throws Exception {
        BACnetServer s = BACnetServer.builder().device(5, "lc").vendor(999, "t")
                .bindAddress(InetAddress.getLoopbackAddress()).port(0).announceOnStart(false).build();
        ObjectIdentifier av = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
        ObjectIdentifier ao = ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1);
        s.addObject(LocalObject.analogValue(1, "v").build());
        s.addObject(LocalObject.analogOutput(1, "o").build());
        assertThat(s.isRunning()).isFalse();
        assertThatThrownBy(() -> s.addObject(LocalObject.analogValue(1, "other").build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.addObject(LocalObject.analogValue(2, "o").build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.updatePresentValue(ao, new BACnetValue.Real(1f)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> s.command(av, new BACnetValue.Real(1f), Priority.LOWEST))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> s.updatePresentValue(av, new BACnetValue.Bool(true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.presentValue(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 9)))
                .isInstanceOf(IllegalArgumentException.class);
        s.start();
        try {
            assertThat(s.isRunning()).isTrue();
            assertThat(s.localAddress().getPort()).isPositive();
            assertThatThrownBy(s::start).isInstanceOf(IllegalStateException.class);
            assertThat(s.objects()).contains(av, ao);
            assertThat(s.statistics().objects()).isEqualTo(3);
        } finally {
            s.close();
        }
        assertThat(s.isRunning()).isFalse();
        s.close(); // idempotent
        assertThatThrownBy(s::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @Requirement("SEC-SRV-004")
    void objectCountIsBounded() {
        BACnetServer s = BACnetServer.builder().device(5, "lc").vendor(999, "t")
                .bindAddress(InetAddress.getLoopbackAddress())
                .limits(ServerLimits.builder().maxObjects(2).build()).build();
        s.addObject(LocalObject.analogValue(1, "a").build());
        s.addObject(LocalObject.analogValue(2, "b").build());
        assertThatThrownBy(() -> s.addObject(LocalObject.analogValue(3, "c").build()))
                .isInstanceOf(IllegalStateException.class);
        s.close();
    }

    @Test
    @Requirement({"SEC-SRV-009", "SEC-SECRET-001"})
    void deviceControlSettingsAreChecked() {
        BACnetServer.Builder b = BACnetServer.builder();
        assertThatThrownBy(() -> b.deviceControlPolicy(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> b.deviceControlPassword(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> b.deviceControlPassword(new char[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.deviceControlPassword("123456789012345678901".toCharArray()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.reinitializeHandler(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> b.timeSyncListener(null)).isInstanceOf(NullPointerException.class);
        // The caller's array is copied, not taken: it stays the caller's to clear.
        char[] mine = "12345678901234567890".toCharArray();
        b.deviceControlPassword(mine);
        assertThat(new String(mine)).isEqualTo("12345678901234567890");

        BACnetServer s = b.device(6, "dm").vendor(999, "t").bindAddress(InetAddress.getLoopbackAddress()).build();
        assertThat(s.communicationState()).isEqualTo(CommunicationState.ENABLED);
        s.enableCommunication();
        assertThat(s.communicationState()).isEqualTo(CommunicationState.ENABLED);
        s.close();
    }

    @Test
    void deviceControlRecordsCheckTheirArguments() {
        BACnetAddress peer = BACnetAddress.ip(new InetSocketAddress(InetAddress.getLoopbackAddress(), 47808));
        Instant now = Instant.now();
        assertThatThrownBy(() -> new RemoteDeviceControl.CommunicationControl(null, peer,
                CommunicationState.ENABLED, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RemoteDeviceControl.CommunicationControl(now, null,
                CommunicationState.ENABLED, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RemoteDeviceControl.CommunicationControl(now, peer, null, null))
                .isInstanceOf(NullPointerException.class);
        assertThat(new RemoteDeviceControl.CommunicationControl(now, peer, CommunicationState.ENABLED,
                null).optionalDuration()).isEmpty();
        assertThatThrownBy(() -> new RemoteDeviceControl.Reinitialize(now, peer, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RemoteDeviceControl.Reinitialize(null, peer,
                ReinitializedState.COLDSTART)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RemoteDeviceControl.Reinitialize(now, null,
                ReinitializedState.COLDSTART)).isInstanceOf(NullPointerException.class);
        BACnetValue.Date d = new BACnetValue.Date(2026, 1, 1, 4);
        BACnetValue.Time t = new BACnetValue.Time(0, 0, 0, 0);
        assertThatThrownBy(() -> new TimeSynchronization(null, peer, d, t, true)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new TimeSynchronization(now, null, d, t, true)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new TimeSynchronization(now, peer, null, t, true)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new TimeSynchronization(now, peer, d, null, true)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> DeviceControlPolicy.denyAll().and(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @Requirement({"SEC-SRV-004", "SEC-SECRET-001"})
    void theDuplicateCacheForgetsExpiredRequests() {
        BACnetAddress peer = BACnetAddress.ip(new InetSocketAddress(InetAddress.getLoopbackAddress(), 47808));
        ResponseCache cache = new ResponseCache(8, 1_000);
        byte[] params = {1, 2, 3};
        assertThat(cache.check(peer, 1, 17, params, 0).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(peer, 2, 17, params, 500).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(params).containsExactly(1, 2, 3); // the caller's array is copied, not wiped
        cache.sweep(1_200);
        assertThat(cache.size()).isEqualTo(1);
        // A new request purges the expired ones too.
        assertThat(cache.check(peer, 3, 17, params, 2_000).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.size()).isEqualTo(1);
        cache.forget(peer, 3);
        assertThat(cache.size()).isZero();
        cache.check(peer, 4, 17, params, 3_000);
        cache.clear();
        assertThat(cache.size()).isZero();
    }
}
