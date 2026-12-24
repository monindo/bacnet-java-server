package com.monindo.protocol.bacnet.server.internal.sc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.transport.sc.HeaderOption;
import com.monindo.protocol.bacnet.transport.sc.ScCodec;
import com.monindo.protocol.bacnet.transport.sc.ScMessage;
import com.monindo.protocol.bacnet.transport.sc.ScTls;
import com.monindo.protocol.bacnet.transport.sc.WsClosedException;
import com.monindo.protocol.bacnet.transport.sc.WsConnection;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The hub function over real TLS and WebSocket on 127.0.0.1, with raw nodes that speak BVLC-SC. */
@Timeout(60)
class HubFunctionTest {

    private static final TestPki PKI = TestPki.shared();
    private static final byte[] HUB_VMAC = {2, 9, 9, 9, 9, 9};
    private final List<AutoCloseable> toClose = new ArrayList<>();
    private HubFunction hub;

    @AfterEach
    void tearDown() {
        for (int i = toClose.size() - 1; i >= 0; i--) {
            try {
                toClose.get(i).close();
            } catch (Exception e) {
                // best effort
            }
        }
        if (hub != null) {
            hub.close();
        }
    }

    private HubFunction startHub(int maxConnections, int maxBvlc, int idleMillis,
                                 Predicate<InetSocketAddress> filter) throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        SSLContext tls = ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null);
        hub = new HubFunction(tls, InetAddress.getLoopbackAddress(), 0, HUB_VMAC, new byte[16], maxConnections,
                maxBvlc, 1497, 5000, idleMillis, () -> 1, filter, Thread.ofPlatform().daemon().factory());
        return hub;
    }

    private HubFunction startHub() throws Exception {
        return startHub(64, 8192, 600_000, null);
    }

    /** A raw node: TLS, upgrade and (optionally) the Connect exchange. */
    private final class Node implements AutoCloseable {
        final SSLSocket socket;
        final WsConnection ws;
        final byte[] vmac;
        final byte[] uuid;

        Node(TestPki.Identity identity, byte[] vmac, byte[] uuid) throws Exception {
            SSLContext tls = ScTls.context(identity.cert(), identity.key(), List.of(PKI.ca()), null, null);
            socket = (SSLSocket) tls.getSocketFactory().createSocket("127.0.0.1", hub.localAddress().getPort());
            toClose.add(this);
            socket.setSSLParameters(ScTls.parameters("127.0.0.1", true));
            socket.setSoTimeout(3000);
            socket.startHandshake();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            WsHandshake.client(in, socket.getOutputStream(), "127.0.0.1", "/", WsHandshake.HUB_SUBPROTOCOL);
            ws = new WsConnection(in, socket.getOutputStream(), true, 65535);
            this.vmac = vmac;
            this.uuid = uuid;
        }

        /** Sends the Connect-Request and returns the answer. */
        ScMessage connect() throws Exception {
            send(ScMessage.of(ScMessage.CONNECT_REQUEST, 1, null, null,
                    new ScCodec.Connect(vmac, uuid, 8192, 1497).encode()));
            return receive();
        }

        void send(ScMessage m) throws IOException {
            ws.sendBinary(ScCodec.encode(m));
        }

        ScMessage receive() throws Exception {
            return ScCodec.decode(ws.receive());
        }

        /** The next message, or {@code null} when none arrives within 400 ms. */
        ScMessage poll() throws Exception {
            socket.setSoTimeout(400);
            try {
                return ScCodec.decode(ws.receive());
            } catch (SocketTimeoutException e) {
                return null;
            } finally {
                socket.setSoTimeout(3000);
            }
        }

        void unicast(byte[] to, int id, byte[] npdu) throws IOException {
            send(ScMessage.of(ScMessage.ENCAPSULATED_NPDU, id, null, to, npdu));
        }

        @Override
        public void close() {
            ws.close();
            try {
                socket.close();
            } catch (IOException e) {
                // closed
            }
        }
    }

    private Node node(String name, int n) throws Exception {
        byte[] uuid = new byte[16];
        uuid[15] = (byte) n;
        return new Node(PKI.valid(name), new byte[] {2, 0, 0, 0, 0, (byte) n}, uuid);
    }

    private Node connected(String name, int n) throws Exception {
        Node nd = node(name, n);
        assertThat(nd.connect().function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        return nd;
    }

    private static int resultCode(ScMessage m) {
        return ScCodec.result(m).errorCode();
    }

    // ---- accepting side -----------------------------------------------------------------------------------------

    @Test
    @Requirement("REQ-SC-022")
    void connectAcceptCarriesTheHubVmacAndTheConnectionIsRegistered() throws Exception {
        startHub();
        Node a = node("a", 1);
        ScMessage accept = a.connect();
        assertThat(accept.function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        assertThat(accept.messageId()).isEqualTo(1);
        ScCodec.Connect c = ScCodec.connect(accept);
        assertThat(c.vmac()).isEqualTo(HUB_VMAC);
        assertThat(c.maxBvlc()).isEqualTo(8192);
        assertThat(hub.awaitConnections(1, 3000)).isTrue();
    }

    @Test
    @Requirement("REQ-SC-022")
    void connectAcceptFollowsTheVmacOfTheHostingNodeAndTheNodeItselfIsNotItsDuplicate() throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        SSLContext tls = ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null);
        java.util.concurrent.atomic.AtomicReference<byte[]> nodeVmac =
                new java.util.concurrent.atomic.AtomicReference<>(new byte[] {2, 9, 9, 9, 9, 1});
        hub = new HubFunction(tls, InetAddress.getLoopbackAddress(), 0, () -> nodeVmac.get().clone(), new byte[16],
                64, 8192, 1497, 5000, 600_000, () -> 1, null, Thread.ofPlatform().daemon().factory());
        Node a = node("a", 1);
        assertThat(ScCodec.connect(a.connect()).vmac()).isEqualTo(new byte[] {2, 9, 9, 9, 9, 1});
        nodeVmac.set(new byte[] {2, 9, 9, 9, 9, 2}); // the node picked a new VMAC after a duplicate
        Node b = node("b", 2);
        assertThat(ScCodec.connect(b.connect()).vmac()).isEqualTo(new byte[] {2, 9, 9, 9, 9, 2});
        // another node that presents the hosting node's VMAC is a duplicate (AB.6.2.1)
        Node intruder = new Node(PKI.valid("c"), new byte[] {2, 9, 9, 9, 9, 2}, new byte[] {0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 7, 7});
        assertThat(ScCodec.result(intruder.connect()).errorCode()).isEqualTo(151);
        // the hosting node itself (the device UUID) connects with that very VMAC and is accepted with it
        Node self = new Node(PKI.valid("d"), new byte[] {2, 9, 9, 9, 9, 2}, new byte[16]);
        ScMessage accept = self.connect();
        assertThat(accept.function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        assertThat(ScCodec.connect(accept).vmac()).isEqualTo(new byte[] {2, 9, 9, 9, 9, 2});
    }

    @Test
    @Requirement({"REQ-SC-005", "REQ-SC-026"})
    void aDuplicateVmacUnderAnotherUuidIsRefusedAndOnlyThatConnectionCloses() throws Exception {
        startHub();
        Node holder = connected("a", 1);
        byte[] otherUuid = new byte[16];
        otherUuid[0] = 9;
        Node intruder = new Node(PKI.valid("b"), holder.vmac, otherUuid);
        ScMessage answer = intruder.connect();
        assertThat(answer.function()).isEqualTo(ScMessage.BVLC_RESULT);
        ScCodec.Result r = ScCodec.result(answer);
        assertThat(r.nak()).isTrue();
        assertThat(r.errorCode()).isEqualTo(151);
        assertThat(r.resultFor()).isEqualTo(ScMessage.CONNECT_REQUEST);
        assertThat(hub.naks()).isEqualTo(1);
        // the holder is untouched and the listener still accepts
        holder.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 7, null, null, new byte[0]));
        assertThat(holder.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(hub.connections()).isEqualTo(1);
        connected("c", 3);
        assertThat(hub.awaitConnections(2, 3000)).isTrue();
    }

    @Test
    @Requirement("REQ-SC-022")
    void theHubVmacItselfIsRefusedAsDuplicate() throws Exception {
        startHub();
        byte[] foreign = new byte[16];
        foreign[0] = 5; // another device: only the hosting node itself (the hub's UUID) may use the hub's VMAC
        Node n = new Node(PKI.valid("a"), HUB_VMAC, foreign);
        assertThat(resultCode(n.connect())).isEqualTo(151);
    }

    @Test
    @Requirement("REQ-SC-022")
    void sameUuidReplacesTheOldConnectionEvenWithAnotherVmac() throws Exception {
        startHub();
        Node old = connected("a", 1);
        byte[] uuid = old.uuid;
        Node fresh = new Node(PKI.valid("a"), new byte[] {2, 0, 0, 0, 0, 55}, uuid);
        assertThat(fresh.connect().function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        ScMessage bye = old.receive();
        assertThat(bye.function()).isEqualTo(ScMessage.DISCONNECT_REQUEST);
        assertThat(hub.awaitConnections(1, 3000)).isTrue();
        assertThat(hub.connectedVmacs()).containsExactly("020000000037");
    }

    @Test
    @Requirement("REQ-SC-005")
    void sameUuidAndSameVmacReplacesTheOldConnectionAndTheNewOneWorks() throws Exception {
        startHub();
        Node old = connected("a", 1);
        Node fresh = new Node(PKI.valid("a"), old.vmac, old.uuid);
        assertThat(fresh.connect().function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        assertThat(old.receive().function()).isEqualTo(ScMessage.DISCONNECT_REQUEST);
        old.send(ScMessage.of(ScMessage.DISCONNECT_ACK, 1, null, null, new byte[0]));
        fresh.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 80, null, null, new byte[0]));
        assertThat(fresh.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(hub.connections()).isEqualTo(1);
    }

    @Test
    @Requirement("REQ-SC-022")
    void aKnownUuidWithTheVmacOfAnotherConnectionIsRefusedAndBothStay() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        Node edge = new Node(PKI.valid("c"), b.vmac, a.uuid); // UUID of a, VMAC of b
        assertThat(resultCode(edge.connect())).isEqualTo(151);
        assertThat(hub.connections()).isEqualTo(2);
    }

    @Test
    @Requirement("REQ-SC-022")
    void aFirstMessageThatIsNotAConnectRequestClosesTheConnection() throws Exception {
        startHub();
        Node n = node("a", 1);
        n.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 1, null, null, new byte[0]));
        assertThatThrownBy(n::receive).isInstanceOf(IOException.class);
        assertThat(hub.connections()).isZero();
    }

    // ---- forwarding ---------------------------------------------------------------------------------------------

    @Test
    @Requirement("REQ-SC-023")
    void unicastIsForwardedWithTheOriginatingVmacInsertedAndTheDestinationRemoved() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        a.unicast(b.vmac, 77, new byte[] {1, 2, 3});
        ScMessage got = b.receive();
        assertThat(got.function()).isEqualTo(ScMessage.ENCAPSULATED_NPDU);
        assertThat(got.messageId()).isEqualTo(77);
        assertThat(got.originating()).isEqualTo(a.vmac);
        assertThat(got.destination()).isNull();
        assertThat(got.payload()).containsExactly(1, 2, 3);
        assertThat(a.poll()).isNull();
    }

    @Test
    @Requirement("REQ-SC-023")
    void aUnicastToAnUnknownVmacIsDiscarded() throws Exception {
        startHub();
        Node a = connected("a", 1);
        a.unicast(new byte[] {2, 0, 0, 0, 0, 99}, 5, new byte[] {1});
        a.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 8, null, null, new byte[0]));
        assertThat(a.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK); // nothing else came first
        assertThat(hub.discarded()).isEqualTo(1);
        assertThat(hub.forwarded()).isZero();
    }

    @Test
    @Requirement("REQ-SC-027")
    void aHubServesItsOwnConnectionsOnlyAndNothingCrossesToANodeThatIsOnAnotherHub() throws Exception {
        // A failover hub whose own node is connected to the primary hub: that node is not a connection of this hub
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        byte[] nodeOnThePrimary = {2, 0, 0, 0, 0, 9};
        a.unicast(nodeOnThePrimary, 5, new byte[] {1});
        a.unicast(ScMessage.broadcastVmac(), 6, new byte[] {2});
        ScMessage got = b.receive();
        assertThat(got.destination()).isEqualTo(ScMessage.broadcastVmac());
        assertThat(got.payload()).containsExactly(2);
        assertThat(b.poll()).as("the unicast for the node on the primary hub is not forwarded").isNull();
        a.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 8, null, null, new byte[0]));
        assertThat(a.receive().function()).as("nothing is echoed or answered to the sender")
                .isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(hub.discarded()).isEqualTo(1);
    }

    @Test
    @Requirement("REQ-SC-027")
    void aNodeThatMovesToThisHubIsServedAndStopsBeingServedWhenItLeaves() throws Exception {
        // The own node of the failover hub, once the primary hub is gone: it is a connection like any other
        startHub();
        Node a = connected("a", 1);
        Node own = connected("b", 9);
        a.unicast(own.vmac, 5, new byte[] {1});
        assertThat(own.receive().originating()).isEqualTo(a.vmac);
        a.unicast(ScMessage.broadcastVmac(), 6, new byte[] {2});
        assertThat(own.receive().destination()).isEqualTo(ScMessage.broadcastVmac());
        own.close(); // back on the primary hub
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        int id = 10;
        while (hub.discarded() == 0 && System.nanoTime() < end) {
            a.unicast(own.vmac, id++, new byte[] {3});
            Thread.sleep(100);
        }
        assertThat(hub.discarded()).as("a unicast for the node that left is discarded, not forwarded").isPositive();
    }

    @Test
    @Requirement("REQ-SC-024")
    void aBroadcastReachesEveryOtherConnectionAndNeverTheSender() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        Node c = connected("c", 3);
        a.unicast(ScMessage.broadcastVmac(), 12, new byte[] {9, 9});
        for (Node n : List.of(b, c)) {
            ScMessage got = n.receive();
            assertThat(got.originating()).isEqualTo(a.vmac);
            assertThat(got.destination()).isEqualTo(ScMessage.broadcastVmac());
            assertThat(got.payload()).containsExactly(9, 9);
        }
        assertThat(a.poll()).isNull();
    }

    @Test
    @Requirement("REQ-SC-023")
    void aMessageThatAlreadyCarriesAnOriginatingVmacIsNakedAndNotForwarded() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        a.send(ScMessage.of(ScMessage.ENCAPSULATED_NPDU, 31, new byte[] {2, 6, 6, 6, 6, 6}, b.vmac, new byte[] {1}));
        ScMessage answer = a.receive();
        ScCodec.Result r = ScCodec.result(answer);
        assertThat(r.nak()).isTrue();
        assertThat(r.errorCode()).isEqualTo(7);
        assertThat(answer.messageId()).isEqualTo(31);
        assertThat(b.poll()).isNull();
    }

    @Test
    @Requirement("REQ-SC-025")
    void aHubCarries1497OctetsOfNpduAnd4192OctetsOfOptions() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        List<HeaderOption> options = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            options.add(new HeaderOption(HeaderOption.PROPRIETARY, false, new byte[1045])); // 3 + 1045 = 1048 each
        }
        byte[] npdu = new byte[1497];
        java.util.Arrays.fill(npdu, (byte) 0x5A);
        a.send(new ScMessage(ScMessage.ENCAPSULATED_NPDU, 3, null, b.vmac, List.of(), options, npdu));
        ScMessage got = b.receive();
        assertThat(got.payload()).isEqualTo(npdu);
        assertThat(got.dataOptions()).hasSize(4);
    }

    // ---- messages to the hub ------------------------------------------------------------------------------------

    @Test
    void heartbeatDisconnectAdvertisementAndAddressResolutionToTheHub() throws Exception {
        startHub();
        Node a = connected("a", 1);
        a.send(ScMessage.of(ScMessage.ADVERTISEMENT_SOLICITATION, 21, null, null, new byte[0]));
        ScMessage adv = a.receive();
        assertThat(adv.function()).isEqualTo(ScMessage.ADVERTISEMENT);
        assertThat(adv.messageId()).isEqualTo(21);
        ScCodec.Advertisement ad = ScCodec.advertisement(adv);
        assertThat(ad.hubStatus()).isEqualTo(1);
        assertThat(ad.acceptsDirect()).isFalse();
        a.send(ScMessage.of(ScMessage.ADDRESS_RESOLUTION, 22, null, null, new byte[0]));
        ScMessage nak = a.receive();
        ScCodec.Result r = ScCodec.result(nak);
        assertThat(r.nak()).isTrue();
        assertThat(r.errorCode()).isEqualTo(45);
        assertThat(r.resultFor()).isEqualTo(ScMessage.ADDRESS_RESOLUTION);
        assertThat(nak.messageId()).isEqualTo(22);
        a.send(ScMessage.of(ScMessage.DISCONNECT_REQUEST, 23, null, null, new byte[0]));
        assertThat(a.receive().function()).isEqualTo(ScMessage.DISCONNECT_ACK);
        assertThat(hub.awaitConnections(0, 3000)).isTrue();
    }

    @Test
    @Requirement("REQ-SC-022")
    void aMustUnderstandOptionAddressedToTheHubIsNakedAndASecondConnectIsRefused() throws Exception {
        startHub();
        Node a = connected("a", 1);
        a.send(new ScMessage(ScMessage.ADVERTISEMENT_SOLICITATION, 0x1235, null, null,
                List.of(new HeaderOption(HeaderOption.PROPRIETARY, true, new byte[] {0, 4, 0, 0, (byte) 0xFF, 1})),
                List.of(), new byte[0]));
        ScMessage nak = a.receive();
        assertThat(ScCodec.result(nak).nak()).isTrue();
        assertThat(ScCodec.result(nak).errorCode()).isEqualTo(146);
        assertThat(ScCodec.result(nak).errorHeaderMarker()).isEqualTo(0x7F);
        a.send(ScMessage.of(ScMessage.CONNECT_REQUEST, 5, null, null,
                new ScCodec.Connect(a.vmac, a.uuid, 8192, 1497).encode()));
        ScMessage again = a.receive();
        assertThat(ScCodec.result(again).errorCode()).isEqualTo(7);
        assertThat(hub.connections()).isEqualTo(1);
    }

    // ---- robustness ---------------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-SC-022", "REQ-SC-026"})
    void aTextFrameClosesThatConnectionWith1003AndOthersKeepWorking() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        byte[] text = {(byte) 0x81, (byte) 0x84, 1, 2, 3, 4, 'a' ^ 1, 'b' ^ 2, 'c' ^ 3, 'd' ^ 4};
        a.socket.getOutputStream().write(text);
        a.socket.getOutputStream().flush();
        assertThatThrownBy(a::receive).isInstanceOfSatisfying(WsClosedException.class,
                e -> assertThat(e.status()).isEqualTo(1003));
        b.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 1, null, null, new byte[0]));
        assertThat(b.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(hub.awaitConnections(1, 3000)).isTrue();
    }

    @Test
    @Requirement("REQ-SC-026")
    void anOversizeMessageIsDiscardedAndAGiantOneClosesTheConnection() throws Exception {
        startHub(64, 2000, 600_000, null);
        Node a = connected("a", 1);
        Node b = connected("b", 2);
        a.unicast(b.vmac, 1, new byte[3000]); // above the hub's maximum: discarded, the connection stays
        a.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 2, null, null, new byte[0]));
        assertThat(a.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(b.poll()).isNull();
        // A masked binary frame of 70000 octets, above any plausible BVLC: 1009. Only the header is sent: the hub closes
        // as soon as it has read the length, so a payload still being written could fail with a broken pipe.
        a.socket.getOutputStream().write(new byte[] {(byte) 0x82, (byte) 0xFF, 0, 0, 0, 0, 0, 1, 0x11, 0x70});
        a.socket.getOutputStream().flush();
        assertThatThrownBy(() -> {
            while (true) {
                a.receive();
            }
        }).isInstanceOfSatisfying(WsClosedException.class, e -> assertThat(e.status()).isEqualTo(1009));
        assertThat(hub.awaitConnections(1, 3000)).isTrue();
    }

    @Test
    @Requirement("REQ-SC-026")
    void aMalformedMessageGetsANakAndTheConnectionContinues() throws Exception {
        startHub();
        Node a = connected("a", 1);
        a.ws.sendBinary(new byte[] {0x0C, 0x00, 0x00, 0x05, 0x01}); // proprietary, header too short for its vendor id
        ScMessage answer = a.receive();
        assertThat(ScCodec.result(answer).nak()).isTrue();
        a.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 4, null, null, new byte[0]));
        assertThat(a.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
    }

    @Test
    @Requirement("REQ-SC-026")
    void aNodeThatStaysSilentIsClosedAfterTheIdleTime() throws Exception {
        startHub(64, 8192, 700, null);
        Node a = connected("a", 1);
        assertThat(hub.awaitConnections(0, 5000)).isTrue();
        assertThatThrownBy(a::receive).isInstanceOf(IOException.class);
    }

    // ---- TLS and limits -----------------------------------------------------------------------------------------

    @Test
    @Requirement("REQ-SC-022")
    void aNodeWithoutATrustedCertificateNeverReachesTheWebSocket() throws Exception {
        startHub();
        for (TestPki.Identity bad : List.of(PKI.selfSigned(), PKI.signedByOtherCa())) {
            assertThatThrownBy(() -> {
                Node n = new Node(bad, new byte[] {2, 0, 0, 0, 0, 1}, new byte[16]);
                n.connect();
                n.receive();
            }).isInstanceOf(IOException.class);
        }
        assertThat(hub.connections()).isZero();
        connected("a", 1); // the listener is still there
    }

    @Test
    @Requirement("REQ-SC-022")
    void connectionsBeyondTheLimitAreRefusedBeforeTheHandshake() throws Exception {
        startHub(2, 8192, 600_000, null);
        connected("a", 1);
        connected("b", 2);
        assertThatThrownBy(() -> connected("c", 3)).isInstanceOf(IOException.class);
        assertThat(hub.refused()).isGreaterThanOrEqualTo(1);
        assertThat(hub.connections()).isEqualTo(2);
    }

    @Test
    @Requirement("REQ-SC-022")
    void thePeerFilterIsAppliedToTheTcpPeer() throws Exception {
        startHub(64, 8192, 600_000, peer -> false);
        assertThatThrownBy(() -> connected("a", 1)).isInstanceOf(IOException.class);
        assertThat(hub.refused()).isEqualTo(1);
        assertThat(hub.connections()).isZero();
    }

    @Test
    @Requirement("REQ-SC-022")
    void aSlowNodeDoesNotBlockForwardingToOthers() throws Exception {
        startHub();
        Node a = connected("a", 1);
        Node slow = connected("b", 2); // never reads
        Node c = connected("c", 3);
        byte[] big = new byte[4000];
        for (int i = 0; i < 600; i++) {
            a.unicast(slow.vmac, i, big);
        }
        a.unicast(c.vmac, 9000, new byte[] {1});
        ScMessage got = c.receive();
        assertThat(got.messageId()).isEqualTo(9000);
    }

    // ---- failures below the hub ---------------------------------------------------------------------------------

    /** A hub whose {@code failing}-th thread cannot be made: 1 is the accept loop, then two for each connection. */
    private void startHubWithoutThread(int failing) throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        SSLContext tls = ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null);
        java.util.concurrent.ThreadFactory daemon = Thread.ofPlatform().daemon().factory();
        java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();
        hub = new HubFunction(tls, InetAddress.getLoopbackAddress(), 0, HUB_VMAC, new byte[16], 64, 8192, 1497, 5000,
                600_000, () -> 1, null, r -> {
                    if (made.incrementAndGet() == failing) {
                        throw new IllegalStateException("no thread");
                    }
                    return daemon.newThread(r);
                });
    }

    @Test
    void aPeerFilterThatThrowsRefusesThatPeerOnly() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean(true);
        startHub(64, 8192, 600_000, peer -> {
            if (broken.getAndSet(false)) {
                throw new IllegalStateException("broken filter");
            }
            return true;
        });
        assertThatThrownBy(() -> node("a", 1)).isInstanceOf(IOException.class);
        assertThat(hub.refused()).isEqualTo(1);
        connected("b", 2);
    }

    @Test
    void aConnectionWithoutAThreadIsClosedAndTheHubGoesOn() throws Exception {
        startHubWithoutThread(2);
        assertThatThrownBy(() -> node("a", 1)).isInstanceOf(IOException.class);
        connected("b", 2);
    }

    @Test
    void aConnectionWithoutAWriterIsNotKept() throws Exception {
        startHubWithoutThread(3);
        Node a = node("a", 1);
        assertThat(a.connect().function()).isEqualTo(ScMessage.CONNECT_ACCEPT);
        assertThatThrownBy(a::receive).isInstanceOf(IOException.class);
        assertThat(hub.awaitConnections(0, 3000)).isTrue();
        connected("a", 1);
    }

    @Test
    void aReplacedConnectionEndsAtOnceWhenItsTimerCannotStart() throws Exception {
        startHubWithoutThread(6);
        Node old = connected("a", 1);
        connected("a", 1);
        assertEnds(old);
    }

    @Test
    void theNewConnectionWorksWhenTheTimerOfTheReplacedOneCannotStart() throws Exception {
        startHubWithoutThread(6);
        connected("a", 1);
        Node fresh = connected("a", 1);
        fresh.send(ScMessage.of(ScMessage.HEARTBEAT_REQUEST, 7, null, null, new byte[0]));
        assertThat(fresh.receive().function()).isEqualTo(ScMessage.HEARTBEAT_ACK);
        assertThat(hub.connections()).isEqualTo(1);
    }

    @Test
    void theReplacedConnectionEndsAlsoWhenTheNewOneHasNoWriter() throws Exception {
        startHubWithoutThread(5);
        Node old = connected("a", 1);
        Node fresh = connected("a", 1);
        assertEnds(old);
        assertEnds(fresh);
        assertThat(hub.awaitConnections(0, 3000)).isTrue();
        connected("a", 1);
    }

    /** The hub closes the connection; one Disconnect-Request can come first, which this node does not answer. */
    private static void assertEnds(Node n) throws Exception {
        n.socket.setSoTimeout(8_000); // the disconnect wait of the hub is 5 s
        assertThatThrownBy(() -> {
            assertThat(n.receive().function()).isEqualTo(ScMessage.DISCONNECT_REQUEST);
            n.receive();
        }).isInstanceOf(IOException.class).isNotInstanceOf(SocketTimeoutException.class);
    }

    @Test
    void theHubClosesInTimeWhenANodeDoesNotRead() throws Exception {
        startHub();
        Node stuck = connected("a", 1);
        Node sender = connected("b", 2);
        byte[] npdu = new byte[1400];
        for (int i = 0; hub.dropped() == 0; i++) {
            sender.unicast(stuck.vmac, i & 0xFFFF, npdu); // until the queue of the stuck node is full
        }
        long start = System.nanoTime();
        hub.close();
        assertThat(System.nanoTime() - start).isLessThan(5_000_000_000L);
    }

    @Test
    void failedAcceptsAreRetriedAtAGrowingBoundedPace() {
        assertThat(WsServer.retryDelayMillis(1)).isEqualTo(10);
        assertThat(WsServer.retryDelayMillis(2)).isEqualTo(20);
        assertThat(WsServer.retryDelayMillis(8)).isEqualTo(1_000);
        assertThat(WsServer.retryDelayMillis(Integer.MAX_VALUE)).isEqualTo(1_000);
    }
}
