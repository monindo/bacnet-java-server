package com.monindo.protocol.bacnet.server.internal.sc;

import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.transport.sc.ScCodec;
import com.monindo.protocol.bacnet.transport.sc.ScCodecException;
import com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus;
import com.monindo.protocol.bacnet.transport.sc.ScErrors;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequests;
import com.monindo.protocol.bacnet.transport.sc.ScHostPort;
import com.monindo.protocol.bacnet.transport.sc.ScMessage;
import com.monindo.protocol.bacnet.transport.sc.ScPeerStatus;
import com.monindo.protocol.bacnet.transport.sc.ScSockets;
import com.monindo.protocol.bacnet.transport.sc.WsClosedException;
import com.monindo.protocol.bacnet.transport.sc.WsConnection;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * The BACnet/SC hub function (Annex AB.5): the accepting side of
 * the connection state machine and the forwarding of unicast and broadcast messages between the connected nodes.
 *
 * <p>Behaviour (each point is a rule of Annex AB):
 * <ul>
 *   <li>case A (new UUID, free VMAC) and case B (a known UUID: the old connection gets a Disconnect-Request and is
 *       closed) are accepted; case C (new UUID, VMAC in use or the hub's own) and the mixed edge get a NAK
 *       NODE_DUPLICATE_VMAC and only the refused connection is closed;
 *   <li>unicast is forwarded with the originating VMAC inserted and the destination removed, broadcast to every other
 *       connection; an unknown destination is discarded; a message that already carries an originating VMAC is NAKed
 *       with INCONSISTENT_PARAMETERS and not forwarded;
 *   <li>Heartbeat, Disconnect and Advertisement-Solicitation to the hub are answered, Address-Resolution with a NAK
 *       OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED (the hub itself does not accept direct connections; the server's node does,
 *       see {@code ScDirectAccept});
 *   <li>a slow node never blocks the others: each connection has a bounded outbound queue and its own writer, and a
 *       message that does not fit is dropped and counted.
 * </ul>
 *
 * <p>Failover split horizon: the hub function forwards only between the connections made to it. The own
 * node of the device is such a connection only while it is connected to this hub (it connects over TLS like any other
 * node, there is no in-process path). A hub used as failover hub whose own node is on the primary hub therefore does
 * not bridge: its node receives none of the broadcasts of the nodes on this hub, and a unicast for a node that is on
 * the primary hub has no connection here and is discarded. When the node moves to this hub it is served like any other
 * connection, and it stops being served when it leaves. Anything that gave the own node a shortcut into the hub
 * would have to keep this rule, gated on the hub connector state.
 */
public final class HubFunction implements AutoCloseable {

    private static final int COMMUNICATION = 7;
    private static final int QUEUE = 256;
    /** Ended connections kept for SC_Hub_Function_Connection_Status. */
    static final int HISTORY_MAX = 32;
    private static final byte[] CLOSE = new byte[0];

    /** The VMAC of the hosting Network Port (the node's current one), read for every Connect-Accept. */
    private final java.util.function.Supplier<byte[]> hubVmac;
    private final byte[] hubUuid;
    private final int maxBvlc;
    private final int maxNpdu;
    private final int idleMillis;
    private final int disconnectWaitMillis;
    private final IntSupplier hostStatus;
    private final ThreadFactory threads;
    private final WsServer server;
    private final Object registry = new Object();
    private final Map<String, Peer> byVmac = new HashMap<>();
    private final Map<String, Peer> byUuid = new HashMap<>();
    private final AtomicInteger messageIds = new AtomicInteger(1);
    private final AtomicLong forwarded = new AtomicLong();
    private final AtomicLong discarded = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong naks = new AtomicLong();
    /** Failed connection requests of the hub function (SC_Failed_Connection_Requests), bounded. */
    private final ScFailedRequests failedRequests = new ScFailedRequests();
    /** Ended hub-function connections, newest kept (key: UUID), bounded; guarded by {@link #registry}. */
    private final Map<String, ScPeerStatus> history = new History();

    /** An access-ordered map that keeps the {@link #HISTORY_MAX} most recent entries. */
    private static final class History extends LinkedHashMap<String, ScPeerStatus> {
        private static final long serialVersionUID = 1L;

        History() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ScPeerStatus> eldest) {
            return size() > HISTORY_MAX;
        }
    }

    /**
     * Starts the hub.
     *
     * @param tls         context with the hub's credentials and the site trust anchors
     * @param hubVmac     the VMAC in the Connect-Accept (the Network Port's), 6 octets
     * @param hubUuid     the UUID in the Connect-Accept, 16 octets
     * @param hostStatus  hub connection status of the hosting node for an Advertisement (0 none, 1 primary, 2 failover)
     * @param peerFilter  applied to the TCP peer before the TLS handshake; {@code null} accepts all
     */
    public HubFunction(SSLContext tls, InetAddress bind, int port, byte[] hubVmac, byte[] hubUuid, int maxConnections,
                       int maxBvlc, int maxNpdu, int connectWaitMillis, int idleMillis, IntSupplier hostStatus,
                       Predicate<InetSocketAddress> peerFilter, ThreadFactory threads) throws IOException {
        this(tls, bind, port, fixed(hubVmac), hubUuid, maxConnections, maxBvlc, maxNpdu, connectWaitMillis,
                idleMillis, hostStatus, peerFilter, threads);
    }

    private static java.util.function.Supplier<byte[]> fixed(byte[] vmac) {
        byte[] copy = vmac.clone();
        return copy::clone;
    }

    /**
     * Starts the hub with the VMAC of the hosting node read at every Connect-Accept (W-28): the node's VMAC changes
     * when it retries after a duplicate, and the Network Port's MAC_Address is that VMAC. The node's own connection
     * (the peer whose UUID is {@code hubUuid}) is accepted with its own VMAC and is never a duplicate of the hub.
     *
     * @param hubVmac supplies the 6-octet VMAC of the Network Port hosting the hub function
     */
    public HubFunction(SSLContext tls, InetAddress bind, int port, java.util.function.Supplier<byte[]> hubVmac,
                       byte[] hubUuid, int maxConnections, int maxBvlc, int maxNpdu, int connectWaitMillis,
                       int idleMillis, IntSupplier hostStatus, Predicate<InetSocketAddress> peerFilter,
                       ThreadFactory threads) throws IOException {
        this.hubVmac = hubVmac;
        this.hubUuid = hubUuid.clone();
        this.maxBvlc = maxBvlc;
        this.maxNpdu = maxNpdu;
        this.idleMillis = idleMillis;
        this.disconnectWaitMillis = connectWaitMillis;
        this.hostStatus = hostStatus;
        this.threads = threads;
        this.server = new WsServer(tls, bind, port, maxConnections, maxBvlc, connectWaitMillis, peerFilter, threads,
                WsHandshake.HUB_SUBPROTOCOL, this::serve,
                (peer, code, details) -> failedRequest(peer, null, null, code, details));
    }

    /** Failed connection requests: TLS and upgrade failures, malformed first messages, duplicate-VMAC refusals. */
    public ScFailedRequests failedRequests() {
        return failedRequests;
    }

    /**
     * The status of the hub-function connections: the connected nodes, then the most recent ended ones (at most
     * {@value #HISTORY_MAX}). A snapshot.
     */
    public List<ScPeerStatus> connectionStatus() {
        List<ScPeerStatus> out = new ArrayList<>();
        synchronized (registry) {
            for (Peer p : byVmac.values()) {
                ScPeerStatus old = history.get(p.uuidHex);
                long disconnected = old == null ? ScConnectionStatus.NEVER : old.status().disconnectedAtMillis();
                out.add(new ScPeerStatus(new ScConnectionStatus(ScConnectionStatus.CONNECTED, p.connectedAtMillis,
                        disconnected, ScConnectionStatus.NO_ERROR, ""), null, p.address, p.vmac, p.uuid));
            }
            for (Map.Entry<String, ScPeerStatus> h : history.entrySet()) {
                if (!byUuid.containsKey(h.getKey())) {
                    out.add(h.getValue());
                }
            }
        }
        return out;
    }

    private void failedRequest(InetSocketAddress peer, byte[] vmac, byte[] uuid, int code, String details) {
        failedRequests.record(new ScFailedRequest(System.currentTimeMillis(), ScHostPort.of(peer), vmac, uuid,
                ScErrors.normalise(code), details));
    }

    /** The listening address. */
    public InetSocketAddress localAddress() {
        return server.localAddress();
    }

    /** Hub connections that completed the Connect handshake. */
    public int connections() {
        synchronized (registry) {
            return byVmac.size();
        }
    }

    /** VMACs (hex) of the connected nodes. */
    public List<String> connectedVmacs() {
        synchronized (registry) {
            return new ArrayList<>(byVmac.keySet());
        }
    }

    public long forwarded() {
        return forwarded.get();
    }

    /** Messages dropped because a node's queue was full, or because the message exceeded its maximum BVLC. */
    public long dropped() {
        return dropped.get();
    }

    /** Messages discarded by the rules (unknown destination, not forwardable). */
    public long discarded() {
        return discarded.get();
    }

    public long naks() {
        return naks.get();
    }

    /** Connections refused before the handshake (limit or peer filter). */
    public int refused() {
        return server.refused();
    }

    // ---- one connection -----------------------------------------------------------------------------------------

    private final class Peer {
        final byte[] vmac;
        final byte[] uuid;
        final String vmacHex;
        final String uuidHex;
        final int peerMaxBvlc;
        final WsConnection ws;
        final SSLSocket socket;
        final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE);
        ScHostPort address;
        long connectedAtMillis;
        Thread writer;

        Peer(ScCodec.Connect c, WsConnection ws, SSLSocket socket) {
            this.vmac = c.vmac();
            this.uuid = c.uuid();
            this.vmacHex = hex(vmac);
            this.uuidHex = hex(uuid);
            this.peerMaxBvlc = c.maxBvlc();
            this.ws = ws;
            this.socket = socket;
        }

        void startWriter() {
            Thread t = threads.newThread(this::writeLoop);
            if (t == null) {
                throw new IllegalStateException("thread factory returned null");
            }
            t.start();
            writer = t;
        }

        void send(byte[] frame) {
            if (!queue.offer(frame)) {
                dropped.incrementAndGet();
            }
        }

        /** Ends the connection after what is queued: closes the WebSocket (1000), then the socket. */
        void finish() {
            if (!queue.offer(CLOSE)) {
                abort();
            }
        }

        void awaitWriter() {
            try {
                writer.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] frame = queue.take();
                    if (frame == CLOSE) {
                        try {
                            ws.sendClose(1000);
                        } catch (IOException e) {
                            // the peer is gone
                        }
                        break;
                    }
                    ws.sendBinary(frame);
                }
            } catch (IOException e) {
                // a write failure ends the connection
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                ScSockets.closeQuietly(socket);
            }
        }

        /** Closes the socket at once, also when the writer is stuck because the node does not read. */
        void abort() {
            ScSockets.abort(socket);
        }
    }

    private void serve(WsConnection ws, SSLSocket socket, InetSocketAddress peerAddress) throws IOException {
        byte[] first = ws.receive();
        ScMessage request;
        ScCodec.Connect connect;
        try {
            request = ScCodec.decode(first);
            if (request.function() != ScMessage.CONNECT_REQUEST || request.destination() != null
                    || request.originating() != null) {
                failedRequest(peerAddress, null, null, -1, "no valid Connect-Request");
                return; // anything but a plain Connect-Request first: close
            }
            connect = ScCodec.connect(request);
        } catch (ScCodecException e) {
            failedRequest(peerAddress, null, null, -1, "no valid Connect-Request");
            ws.sendBinary(ScCodec.encode(ScCodec.nak(e, null)));
            return;
        }
        Peer me = new Peer(connect, ws, socket);
        me.address = ScHostPort.of(peerAddress);
        me.connectedAtMillis = System.currentTimeMillis();
        Peer replaced = null;
        boolean duplicate;
        boolean localNode = Arrays.equals(me.uuid, hubUuid);
        synchronized (registry) {
            Peer sameUuid = byUuid.get(me.uuidHex);
            Peer sameVmac = byVmac.get(me.vmacHex);
            // another node presenting the VMAC of the hosting node is a duplicate (AB.6.2.1); the node itself is not
            boolean hubOwn = !localNode && Arrays.equals(me.vmac, hubVmac.get());
            if (sameUuid != null) {
                // case B is decided on the UUID alone; the edge (VMAC of another connection) is refused
                duplicate = sameVmac != null && sameVmac != sameUuid;
                replaced = duplicate ? null : sameUuid;
            } else {
                duplicate = sameVmac != null || hubOwn;
            }
            if (!duplicate) {
                if (replaced != null) {
                    byVmac.remove(replaced.vmacHex);
                    byUuid.remove(replaced.uuidHex);
                }
                byVmac.put(me.vmacHex, me);
                byUuid.put(me.uuidHex, me);
            }
        }
        if (duplicate) {
            naks.incrementAndGet();
            failedRequest(peerAddress, me.vmac, me.uuid, (int) ErrorCode.NODE_DUPLICATE_VMAC.value(),
                    ScErrors.detail((int) ErrorCode.NODE_DUPLICATE_VMAC.value()));
            ScCodec.Result nak = new ScCodec.Result(ScMessage.CONNECT_REQUEST, true, 0, COMMUNICATION, 151, "");
            ws.sendBinary(ScCodec.encode(ScMessage.of(ScMessage.BVLC_RESULT, request.messageId(), null, null,
                    nak.encode())));
            return;
        }
        boolean started = false;
        try {
            ws.sendBinary(ScCodec.encode(ScMessage.of(ScMessage.CONNECT_ACCEPT, request.messageId(), null, null,
                    new ScCodec.Connect(localNode ? me.vmac : hubVmac.get(), hubUuid, maxBvlc,
                            maxNpdu).encode())));
            socket.setSoTimeout(idleMillis);
            me.startWriter();
            started = true;
        } finally {
            if (!started) {
                deregister(me);
            }
            if (replaced != null) {
                endReplaced(replaced); // also when the new connection failed: the old one is no longer registered
            }
        }
        boolean withError = false;
        int endCode = -1;
        try {
            loop(me, ws);
        } catch (WsClosedException e) {
            withError = e.status() != 1000; // a close by the node: orderly only with status 1000
            endCode = ScErrors.closeCode(e.status());
            throw e;
        } catch (IOException | RuntimeException e) {
            withError = true;
            endCode = (int) ErrorCode.TCP_CLOSED_OTHER.value();
            throw e;
        } finally {
            ended(me, withError, endCode);
            deregister(me);
            me.finish();
            me.awaitWriter();
        }
    }

    /**
     * The state machine's DISCONNECTING: the old connection ends on its Disconnect-ACK (its reader returns) or, at the
     * latest, when the disconnect wait timer expires.
     */
    private void endReplaced(Peer old) {
        old.send(ScCodec.encode(ScMessage.of(ScMessage.DISCONNECT_REQUEST, nextId(), null, null, new byte[0])));
        boolean timed = WsServer.start(threads, () -> {
            try {
                Thread.sleep(disconnectWaitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            old.abort();
        });
        if (!timed) {
            old.abort();
        }
    }

    /** Records how a connection ended, unless a newer connection of the same node replaced it. */
    private void ended(Peer me, boolean withError, int code) {
        ScConnectionStatus st = new ScConnectionStatus(ScConnectionStatus.CONNECTED, me.connectedAtMillis,
                ScConnectionStatus.NEVER, ScConnectionStatus.NO_ERROR, "");
        ScConnectionStatus ended = withError
                ? new ScConnectionStatus(ScConnectionStatus.DISCONNECTED_WITH_ERRORS, st.connectedAtMillis(),
                        System.currentTimeMillis(), ScErrors.normalise(code), ScErrors.detail(code))
                : new ScConnectionStatus(ScConnectionStatus.NOT_CONNECTED, st.connectedAtMillis(),
                        System.currentTimeMillis(), ScConnectionStatus.NO_ERROR, "");
        synchronized (registry) {
            history.put(me.uuidHex, new ScPeerStatus(ended, null, me.address, me.vmac, me.uuid));
        }
    }

    private void deregister(Peer me) {
        synchronized (registry) {
            if (byVmac.get(me.vmacHex) == me) {
                byVmac.remove(me.vmacHex);
            }
            if (byUuid.get(me.uuidHex) == me) {
                byUuid.remove(me.uuidHex);
            }
        }
    }

    private int nextId() {
        return messageIds.getAndUpdate(i -> (i + 1) & 0xFFFF);
    }

    private void loop(Peer me, WsConnection ws) throws IOException {
        while (true) {
            byte[] frame = ws.receive(); // ends with an exception on close, timeout or protocol violation
            ScMessage m;
            try {
                m = ScCodec.decode(frame);
            } catch (ScCodecException e) {
                if (!e.broadcast()) {
                    naks.incrementAndGet();
                    me.send(ScCodec.encode(ScCodec.nak(e, null)));
                }
                continue;
            }
            if (m.originating() != null) {
                nak(me, m, 7); // INCONSISTENT_PARAMETERS: a node must not set the originating VMAC
                continue;
            }
            if (m.destination() == null) {
                if (!toHub(me, m)) {
                    return;
                }
            } else {
                forward(me, m);
            }
        }
    }

    private void nak(Peer to, ScMessage request, int errorCode) {
        naks.incrementAndGet();
        ScCodec.Result r = new ScCodec.Result(request.function(), true, 0, COMMUNICATION, errorCode, "");
        to.send(ScCodec.encode(ScMessage.of(ScMessage.BVLC_RESULT, request.messageId(), null, null, r.encode())));
    }

    /** A message for the hub function itself; {@code false} ends the connection. */
    private boolean toHub(Peer me, ScMessage m) {
        ScCodecException unsupported = ScCodec.unsupportedOption(m);
        if (unsupported != null) {
            naks.incrementAndGet();
            me.send(ScCodec.encode(ScCodec.nak(unsupported, null))); // HEADER_NOT_UNDERSTOOD, naming the option
            return true;
        }
        switch (m.function()) {
            case ScMessage.HEARTBEAT_REQUEST -> me.send(ScCodec.encode(ScMessage.of(ScMessage.HEARTBEAT_ACK,
                    m.messageId(), null, null, new byte[0])));
            case ScMessage.DISCONNECT_REQUEST -> {
                me.send(ScCodec.encode(ScMessage.of(ScMessage.DISCONNECT_ACK, m.messageId(), null, null,
                        new byte[0])));
                return false;
            }
            case ScMessage.DISCONNECT_ACK -> {
                return false;
            }
            case ScMessage.ADVERTISEMENT_SOLICITATION -> me.send(ScCodec.encode(ScMessage.of(ScMessage.ADVERTISEMENT,
                    m.messageId(), null, null,
                    new ScCodec.Advertisement(hostStatus.getAsInt(), false, maxBvlc, maxNpdu).encode())));
            case ScMessage.ADDRESS_RESOLUTION, ScMessage.PROPRIETARY_MESSAGE -> nak(me, m, 45);
            case ScMessage.CONNECT_REQUEST -> nak(me, m, 7); // only valid while awaiting it: INCONSISTENT_PARAMETERS
            default -> discarded.incrementAndGet(); // a stray Result or ACK: nothing to answer
        }
        return true;
    }

    private void forward(Peer from, ScMessage m) {
        if (!forwardable(m)) {
            discarded.incrementAndGet();
            return;
        }
        byte[] dest = m.destination();
        boolean broadcast = m.isBroadcast();
        byte[] out = ScCodec.encode(new ScMessage(m.function(), m.messageId(), from.vmac, broadcast ? dest : null,
                m.destinationOptions(), m.dataOptions(), m.payload()));
        if (broadcast) {
            List<Peer> targets;
            synchronized (registry) {
                targets = new ArrayList<>(byVmac.values());
            }
            for (Peer p : targets) {
                if (p != from) {
                    deliver(p, out);
                }
            }
        } else {
            Peer p;
            synchronized (registry) {
                p = byVmac.get(hex(dest));
            }
            if (p == null || p == from) {
                discarded.incrementAndGet();
            } else {
                deliver(p, out);
            }
        }
    }

    private void deliver(Peer to, byte[] frame) {
        if (frame.length > to.peerMaxBvlc) {
            dropped.incrementAndGet();
            return;
        }
        forwarded.incrementAndGet();
        to.send(frame);
    }

    private static boolean forwardable(ScMessage m) {
        return switch (m.function()) {
            case ScMessage.ENCAPSULATED_NPDU, ScMessage.ADVERTISEMENT, ScMessage.ADVERTISEMENT_SOLICITATION,
                 ScMessage.PROPRIETARY_MESSAGE -> true;
            case ScMessage.BVLC_RESULT, ScMessage.ADDRESS_RESOLUTION, ScMessage.ADDRESS_RESOLUTION_ACK ->
                    !m.isBroadcast();
            default -> false;
        };
    }

    private static String hex(byte[] b) {
        return java.util.HexFormat.of().formatHex(b);
    }

    @Override
    public void close() {
        server.close();
        List<Peer> all;
        synchronized (registry) {
            all = new ArrayList<>(byVmac.values());
            byVmac.clear();
            byUuid.clear();
        }
        for (Peer p : all) {
            ScSockets.closeQuietly(p.socket);
        }
    }

    /** Waits until {@code connections()} reaches {@code n}, for tests. */
    public boolean awaitConnections(int n, long timeoutMillis) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (connections() != n) {
            if (System.nanoTime() > end) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }
}
