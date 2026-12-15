package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ApduCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.ByteReader;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Hex;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.kb.MiniJson;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.network.Npdu;
import com.monindo.protocol.bacnet.network.NpduCodec;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.transport.Bvlc;
import com.monindo.protocol.bacnet.transport.BvlcCodec;
import com.monindo.protocol.bacnet.transport.UdpTransport;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Replays the 54 KB fuzz cases ({@code regression/fuzz-cases.json}) as datagrams to a running server on 127.0.0.1.
 * They are mutated requests (ReadProperty, ReadPropertyMultiple, WriteProperty, SubscribeCOV, Who-Is, Who-Has), so the
 * server is their natural target. The expected outcome is derived from each frame, not listed per case:
 * <ul>
 *   <li>larger than a BACnet/IP datagram ({@link UdpTransport#MAX_DATAGRAM}): dropped, no reply;</li>
 *   <li>BVLC length different from the datagram length: dropped, no reply (REQ-BVLL-005);</li>
 *   <li>a BBMD function (the server is not a BBMD): a BVLC-Result NAK and nothing else (REQ-BVLL-001..004);</li>
 *   <li>a datagram whose NPDU decodes and carries a confirmed request: exactly one Reject or Abort
 *       for this device (not for a remote network): exactly one Reject or Abort (REQ-APDU-011); one whose NPDU
 *       does not decode, or is for a remote network: dropped;</li>
 *   <li>in every case never executed: no SimpleACK, no ComplexACK (REQ-APDU-011, REQ-SEC-002), and no Who-Is or
 *       Who-Has originated by the server.</li>
 * </ul>
 * Writes are allowed, so a WriteProperty decoded leniently would show as an execution; error replies are not rate
 * limited here, so every reply is observed. Afterwards no COV subscription exists, the defensive "unexpected
 * exception" path was never taken, and the server still answers. The frame-level rules (REQ-BVLL-005, REQ-SEC-002,
 * SEC-IN-001, SEC-IN-003) are bacnet-common's requirements; this test checks them as the server applies them.
 */
@Requirement({"REQ-APDU-011", "SEC-SRV-003"})
@Timeout(120)
class ServerFuzzCasesTest {

    @Test
    void serverSurvivesAndNeverExecutesMalformedFrames() throws Exception {
        List<Map<String, Object>> cases = Kb.array(Kb.object("regression/fuzz-cases.json"), "cases").stream()
                .map(MiniJson::object).toList();
        assertThat(cases).hasSize(54);
        List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();
        try (DatagramSocket peer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             BACnetServer server = startServer(peer, events)) {
            InetSocketAddress target = server.localAddress();
            List<String> violations = new ArrayList<>();
            List<String> outcomes = new ArrayList<>();
            for (Map<String, Object> c : cases) {
                byte[] frame = Hex.bytes((String) c.get("hex"));
                peer.send(new DatagramPacket(frame, frame.length, target));
                List<String> replies = new ArrayList<>();
                for (byte[] reply : drain(peer, 150)) {
                    replies.add(kind(reply));
                }
                String id = c.get("mutation") + " [" + frame.length + " octets]";
                outcomes.add(id + " -> " + replies);
                boolean oversize = frame.length > UdpTransport.MAX_DATAGRAM;
                boolean lengthMismatch = frame.length >= 4 && (frame[0] & 0xFF) == 0x81
                        && ((frame[2] & 0xFF) << 8 | (frame[3] & 0xFF)) != frame.length;
                boolean bbmdFunction = frame.length >= 2 && (frame[0] & 0xFF) == 0x81
                        && (frame[1] & 0xFF) == Bvlc.DISTRIBUTE_BROADCAST_TO_NETWORK;
                if ((oversize || lengthMismatch) && !replies.isEmpty()) {
                    violations.add(id + ": reply to a datagram that must be dropped " + replies);
                } else if (bbmdFunction && !replies.equals(List.of("bvlc-nak"))) {
                    violations.add(id + ": BBMD function answered other than by one NAK " + replies);
                } else if (!oversize && !lengthMismatch && !bbmdFunction && carriesConfirmedRequest(frame)
                        && !(replies.equals(List.of("reject")) || replies.equals(List.of("abort")))) {
                    violations.add(id + ": malformed confirmed request not answered by one Reject/Abort " + replies);
                }
                for (String kind : replies) {
                    if (kind.equals("simple-ack") || kind.equals("complex-ack")) {
                        violations.add(id + ": executed (" + kind + ")");
                    }
                    if (kind.equals("who-is") || kind.equals("who-has")) {
                        violations.add(id + ": server-originated discovery (" + kind + ")");
                    }
                }
            }
            assertThat(violations).as("outcomes:%n  %s", String.join("%n  ", outcomes)).isEmpty();
            assertThat(events).noneMatch(e -> e.detail() != null && e.detail().startsWith("unexpected "));
            assertThat(server.statistics().activeSubscriptions()).as("no COV subscription created").isZero();
            assertThat(server.statistics().writesAccepted()).as("no write executed").isZero();
            assertThat(server.statistics().objectManagementAccepted()).as("no object created or deleted").isZero();
            assertThat(server.statistics().fileWritesAccepted()).as("no file written").isZero();
            assertThat(server.statistics().alarmAcknowledgementsAccepted()).as("no alarm acknowledged").isZero();

            // Still working: a valid ReadProperty gets a ComplexACK.
            byte[] params = PropertyCodec.encodeReadProperty(ServerLoopbackTest.AI1,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), 64);
            Apdu.ConfirmedRequest rp = new Apdu.ConfirmedRequest(false, false, true, 0, 5, 1, 0, 0,
                    ServiceChoice.READ_PROPERTY, params);
            byte[] request = Frames.unicast(BACnetAddress.ip(target), true, rp);
            peer.send(new DatagramPacket(request, request.length, target));
            assertThat(drain(peer, 1_000).stream().map(ServerFuzzCasesTest::kind)).contains("complex-ack");
        }
    }

    /**
     * A confirmed request whose APDU header ends before the service choice is dropped without a reply, as the three
     * reference servers do (bacnet-stack, bacpypes3 and bacnet4j were all silent on these five datagrams in the
     * bacnet-specs lab, run 2026-12-04-fuzz-bns): with no service choice there is no request to reject, and
     * REQ-APDU-011 covers requests whose parameters cannot be decoded. The control case, a complete header with
     * missing parameters, gets exactly one Reject (bacnet-stack and bacnet4j give the same Reject
     * missing-required-parameter).
     */
    @Test
    void confirmedRequestCutBeforeItsServiceChoiceIsDroppedLikeTheReferenceServers() throws Exception {
        List<String> headerCut = List.of(
                "810a00090104000501",   // invoke id 1, no service choice
                "810a0009010400052a",   // invoke id 42, no service choice
                "810a00090104020501",   // segmented-response-accepted set, no service choice
                "810a000801040005",     // no invoke id
                "810a00090104080501");  // segmented flag, header cut
        List<DiagnosticEvent> events = new CopyOnWriteArrayList<>();
        try (DatagramSocket peer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             BACnetServer server = startServer(peer, events)) {
            InetSocketAddress target = server.localAddress();
            for (String hex : headerCut) {
                byte[] frame = Hex.bytes(hex);
                peer.send(new DatagramPacket(frame, frame.length, target));
                assertThat(drain(peer, 300)).as("reply to %s", hex).isEmpty();
            }
            byte[] noParameters = Hex.bytes("810a000a01040005010c"); // ReadProperty, no parameters
            peer.send(new DatagramPacket(noParameters, noParameters.length, target));
            assertThat(drain(peer, 1_000).stream().map(ServerFuzzCasesTest::kind)).containsExactly("reject");
            assertThat(events).noneMatch(e -> e.detail() != null && e.detail().startsWith("unexpected "));
        }
    }

    /** A started server on 127.0.0.1 with writes allowed and error replies not rate limited. */
    private static BACnetServer startServer(DatagramSocket peer, List<DiagnosticEvent> events) throws Exception {
        BACnetServer server = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "Fuzz target")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(peer.getLocalPort())
                .announceOnStart(false)
                .iAmReply(BACnetServer.IAmReply.UNICAST)
                .writePolicy(WritePolicy.allowAll())
                .objectManagementPolicy(ObjectManagementPolicy.allowAll())
                .fileWritePolicy(FileWritePolicy.allowAll())
                .alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll())
                .limits(ServerLimits.builder().maxErrorRepliesPerSecond(10_000).build())
                .diagnosticListener(events::add)
                .build();
        try {
            ServerLoopbackTest.populate(server);
            server.start();
            return server;
        } catch (Exception | Error e) {
            server.close();
            throw e;
        }
    }

    /** Every datagram received within {@code millis}. */
    private static List<byte[]> drain(DatagramSocket socket, long millis) throws Exception {
        List<byte[]> out = new ArrayList<>();
        long end = System.nanoTime() + millis * 1_000_000;
        byte[] buf = new byte[2000];
        while (true) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) {
                return out;
            }
            socket.setSoTimeout((int) left);
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
            } catch (SocketTimeoutException e) {
                return out;
            }
            out.add(Arrays.copyOf(buf, p.getLength()));
        }
    }

    /**
     * True when the BVLC and the NPDU decode, the NPDU is addressed to this device (no destination, or the global
     * broadcast: the server is not a router and ignores traffic for a remote network) and the APDU is a confirmed
     * request (PDU type 0).
     */
    private static boolean carriesConfirmedRequest(byte[] datagram) {
        try {
            Bvlc bvlc = BvlcCodec.decode(datagram, datagram.length);
            if (!bvlc.carriesNpdu()) {
                return false;
            }
            ByteReader r = new ByteReader(datagram, bvlc.npduOffset(), bvlc.npduLength());
            Npdu npdu = NpduCodec.decode(r);
            if (npdu.isNetworkMessage() || r.remaining() == 0
                    || npdu.hasDestination() && npdu.destinationNet() != Npdu.GLOBAL_BROADCAST) {
                return false;
            }
            return (datagram[r.position()] & 0xF0) == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String kind(byte[] datagram) {
        try {
            Bvlc bvlc = BvlcCodec.decode(datagram, datagram.length);
            if (!bvlc.carriesNpdu()) {
                return bvlc.function() == Bvlc.RESULT ? "bvlc-nak" : "bvlc-other";
            }
            ByteReader r = new ByteReader(datagram, bvlc.npduOffset(), bvlc.npduLength());
            NpduCodec.decode(r);
            return switch (ApduCodec.decode(r)) {
                case Apdu.SimpleAck a -> "simple-ack";
                case Apdu.ComplexAck a -> "complex-ack";
                case Apdu.Reject a -> "reject";
                case Apdu.Abort a -> "abort";
                case Apdu.Error a -> "error";
                case Apdu.UnconfirmedRequest u when u.serviceChoice() == ServiceChoice.WHO_IS -> "who-is";
                case Apdu.UnconfirmedRequest u when u.serviceChoice() == ServiceChoice.WHO_HAS -> "who-has";
                default -> "other";
            };
        } catch (Exception e) {
            return "undecodable";
        }
    }
}
