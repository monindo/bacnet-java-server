package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * A plain server (no gateway) reached from the loopback, directly and through a router that the test socket plays:
 * the address policies and the peer filter decide on the original requester, and a routed request has none.
 */
class RoutedRequesterTest {

    private static final HexFormat HEX = HexFormat.of();
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    /** WriteProperty AV1 Present_Value REAL 5.0, invoke id 1. */
    private static final String WRITE = "0005010f0c0080000119553e4440a000003f";

    private static String answer(BACnetServer server, String npdu) throws Exception {
        try (DatagramSocket s = new DatagramSocket(0, LOOPBACK)) {
            return answer(s, server, npdu);
        }
    }

    /** Sends one NPDU from {@code s} as Original-Unicast-NPDU: the answer, or an empty string. */
    private static String answer(DatagramSocket s, BACnetServer server, String npdu) throws Exception {
        return answer(s, server, "0a", npdu);
    }

    /** Sends one NPDU from {@code s} with the BVLC function {@code function}: the answer, or an empty string. */
    private static String answer(DatagramSocket s, BACnetServer server, String function, String npdu)
            throws Exception {
        s.setSoTimeout(1000);
        byte[] b = HEX.parseHex("81" + function + String.format("%04x", 4 + npdu.length() / 2) + npdu);
        InetSocketAddress at = server.localAddress();
        s.send(new DatagramPacket(b, b.length, at));
        DatagramPacket p = new DatagramPacket(new byte[1600], 1600);
        try {
            s.receive(p);
        } catch (SocketTimeoutException e) {
            return "";
        }
        return HEX.formatHex(Arrays.copyOf(p.getData(), p.getLength()));
    }

    private final LinkedBlockingQueue<DiagnosticEvent> events = new LinkedBlockingQueue<>();

    private BACnetServer server(WritePolicy policy, boolean filter) throws Exception {
        return server(policy, filter ? a -> a.getAddress().isLoopbackAddress() : null);
    }

    private BACnetServer server(WritePolicy policy, Predicate<InetSocketAddress> filter) throws Exception {
        BACnetServer.Builder b = BACnetServer.builder().device(3001, "plain").vendor(999, "bacnet-server tests")
                .bindAddress(LOOPBACK).port(TestPorts.udp()).writePolicy(policy).announceOnStart(false)
                .diagnosticListener(events::add);
        if (filter != null) {
            b.peerFilter(filter);
        }
        BACnetServer server = b.build();
        server.addObject(LocalObject.analogValue(1, "AV1").writable().build());
        server.start();
        return server;
    }

    @Test
    @Requirement("REQ-VDEV-010")
    void anAddressPolicyRefusesARoutedRequestOnAPlainServer() throws Exception {
        BACnetServer server = server(WritePolicy.fromAddresses(List.of(LOOPBACK)), false);
        try {
            assertThat(answer(server, "0104" + WRITE)).contains("20010f"); // local: Simple-ACK
            String routed = answer(server, "010c012c012a" + WRITE); // SNET 300, SADR 2a, same socket
            assertThat(routed).contains("012a").contains("50010f91049128"); // write-access-denied
        } finally {
            server.close();
        }
    }

    /** The detail of the next event of {@code kind}, within 2 seconds; others are skipped. */
    private String next(DiagnosticEvent.Kind kind) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < end) {
            DiagnosticEvent e = events.poll(100, TimeUnit.MILLISECONDS);
            if (e != null && e.kind() == kind) {
                return e.detail();
            }
        }
        throw new AssertionError("no " + kind + " event");
    }

    @Test
    void aRefusedWriteSaysWhy() throws Exception {
        BACnetServer server = server(WritePolicy.fromAddresses(List.of(LOOPBACK)), false);
        try {
            answer(server, "010c012c012a" + WRITE);
            assertThat(next(DiagnosticEvent.Kind.WRITE_DENIED)).endsWith(": refused by the write policy; the "
                    + "requester is unknown (routed from network 300), and fromAddresses(..) refuses an unknown "
                    + "requester");
        } finally {
            server.close();
        }
        server = server(WritePolicy.denyAll(), false);
        try {
            answer(server, "0104" + WRITE);
            assertThat(next(DiagnosticEvent.Kind.WRITE_DENIED))
                    .endsWith(": refused by denyAll(), the default write policy");
        } finally {
            server.close();
        }
        server = server(w -> {
            throw new IllegalStateException("policy bug");
        }, false);
        try {
            answer(server, "0104" + WRITE);
            assertThat(next(DiagnosticEvent.Kind.WRITE_DENIED))
                    .endsWith(": the write policy threw IllegalStateException");
        } finally {
            server.close();
        }
        server = server(w -> w.priority() != null, false);
        try {
            answer(server, "0104" + WRITE);
            assertThat(next(DiagnosticEvent.Kind.WRITE_DENIED)).endsWith(": refused by the write policy");
        } finally {
            server.close();
        }
    }

    @Test
    void thePeerFilterSaysWhyItDropsARequestOncePerPeerAndMinute() throws Exception {
        BACnetServer server = server(WritePolicy.allowAll(), true);
        try (DatagramSocket router = new DatagramSocket(0, LOOPBACK)) {
            assertThat(answer(router, server, "010c012c012a" + WRITE)).isEmpty();
            assertThat(answer(router, server, "010c012c012a" + WRITE)).isEmpty();
            assertThat(next(DiagnosticEvent.Kind.PEER_REFUSED))
                    .isEqualTo("routed from network 300: no requester address, so the peer filter refuses it");
            Thread.sleep(300);
            assertThat(events).noneMatch(e -> e.kind() == DiagnosticEvent.Kind.PEER_REFUSED);
            assertThat(server.statistics().datagramsDropped()).isGreaterThanOrEqualTo(2);
        } finally {
            server.close();
        }
        server = server(WritePolicy.allowAll(), a -> false);
        try (DatagramSocket other = new DatagramSocket(0, LOOPBACK)) {
            // a broadcast Who-Is is counted, not reported: the filter decides before any decoding
            assertThat(answer(other, server, "0b", "0120ffff00ff" + "1008")).isEmpty();
            assertThat(answer(server, "0104" + WRITE)).isEmpty();
            assertThat(next(DiagnosticEvent.Kind.PEER_REFUSED)).isEqualTo("address not allowed by the peer filter");
            Thread.sleep(300);
            assertThat(events).noneMatch(e -> e.kind() == DiagnosticEvent.Kind.PEER_REFUSED);
        } finally {
            server.close();
        }
    }

    @Test
    @Requirement("REQ-VDEV-010")
    void thePeerFilterDropsARoutedRequestOnAPlainServer() throws Exception {
        BACnetServer server = server(WritePolicy.allowAll(), true);
        try {
            assertThat(answer(server, "0104" + WRITE)).contains("20010f");
            assertThat(answer(server, "010c012c012a" + WRITE)).isEmpty();
            // a routed source with a 6-octet SADR is no better: SNET is not a network of this device
            assertThat(answer(server, "010c012c067f000001bac0" + WRITE)).isEmpty();
        } finally {
            server.close();
        }
    }
}
