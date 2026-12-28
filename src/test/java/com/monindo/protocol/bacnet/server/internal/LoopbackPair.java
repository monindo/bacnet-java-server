package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The library's client and the library's server on 127.0.0.1, for the tests of the services added after
 * {@link ServerLoopbackTest}: the server holds {@link ServerLoopbackTest#populate the standard objects} plus those the
 * test adds in {@code objects}.
 */
final class LoopbackPair implements AutoCloseable {

    final BACnetServer server;
    final BACnetClient client;
    final List<DiagnosticEvent> events;
    /** Where the client receives. */
    final InetSocketAddress clientAddress;
    private ServerWireTest.Probe probe;

    private LoopbackPair(BACnetServer server, BACnetClient client, List<DiagnosticEvent> events,
                         int clientPort) {
        this.server = server;
        this.client = client;
        this.events = events;
        this.clientAddress = new InetSocketAddress(InetAddress.getLoopbackAddress(), clientPort);
    }

    static LoopbackPair start(Consumer<BACnetServer.Builder> serverCustom, Consumer<BACnetServer> objects)
            throws Exception {
        List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();
        int serverPort = TestPorts.udp();
        int clientPort = TestPorts.udp();
        BACnetClient client = BACnetClient.builder()
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(clientPort)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(serverPort)
                .apduTimeout(Duration.ofMillis(1_000))
                .retries(1)
                .build();
        BACnetServer server = null;
        try {
            client.connect();
            BACnetServer.Builder sb = BACnetServer.builder()
                    .device(ServerLoopbackTest.INSTANCE, "Services server")
                    .vendor(999, "bacnet-server tests")
                    .bindAddress(InetAddress.getLoopbackAddress())
                    .port(serverPort)
                    .broadcastAddress(InetAddress.getLoopbackAddress())
                    .announceOnStart(false)
                    .apduTimeout(Duration.ofMillis(500))
                    .retries(1)
                    .diagnosticListener(events::add);
            serverCustom.accept(sb);
            server = sb.build();
            ServerLoopbackTest.populate(server);
            objects.accept(server);
            server.start();
            client.registerDevice(ServerLoopbackTest.DEVICE, BACnetAddress.ip(server.localAddress()));
            return new LoopbackPair(server, client, events, clientPort);
        } catch (Exception | Error e) {
            client.close();
            if (server != null) {
                server.close();
            }
            throw e;
        }
    }

    static <T> T await(CompletionStage<T> stage) throws Exception {
        return ServerLoopbackTest.await(stage);
    }

    /** The Error PDU a request ends with. */
    static BACnetError errorOf(CompletionStage<?> stage) {
        try {
            await(stage);
        } catch (BACnetErrorException e) {
            return e.error();
        } catch (Exception e) {
            throw new AssertionError("expected an Error PDU, got " + e, e);
        }
        throw new AssertionError("expected an Error PDU, got success");
    }

    /** Waits until the server emitted {@code kind}. */
    void awaitEvent(DiagnosticEvent.Kind kind) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (events.stream().anyMatch(e -> e.kind() == kind)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no diagnostic event " + kind);
    }

    /**
     * Waits until the server emitted at least {@code count} events that match, at most 3 s, and returns the events that
     * match. The events come on the callback executor, after the request that caused them can already be answered.
     */
    List<DiagnosticEvent> awaitEvents(Predicate<DiagnosticEvent> match, int count) throws InterruptedException {
        for (int i = 0; i < 150; i++) {
            if (events.stream().filter(match).count() >= count) {
                break;
            }
            Thread.sleep(20);
        }
        return events.stream().filter(match).toList();
    }

    /** Max-APDU-accepted code 5: 1476 octets. */
    static final int MAX_APDU_1476 = 5;

    /** Sends a raw confirmed request from a separate socket and returns the server's answer. */
    Apdu raw(int invokeId, int service, byte[] params) throws Exception {
        return raw(invokeId, service, params, true, 0, MAX_APDU_1476);
    }

    Apdu raw(int invokeId, int service, byte[] params, boolean segmentedAccepted, int maxSegmentsCode,
             int maxApduCode) throws Exception {
        if (probe == null) {
            probe = new ServerWireTest.Probe();
        }
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, segmentedAccepted, maxSegmentsCode,
                maxApduCode, invokeId, 0, 0, service, params);
        probe.send(Frames.unicast(BACnetAddress.ip(server.localAddress()), true, c), server.localAddress());
        return probe.next();
    }

    @Override
    public void close() {
        client.close();
        server.close();
        if (probe != null) {
            probe.close();
        }
    }
}
