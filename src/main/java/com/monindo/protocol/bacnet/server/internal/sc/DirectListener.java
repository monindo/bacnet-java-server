package com.monindo.protocol.bacnet.server.internal.sc;

import com.monindo.protocol.bacnet.transport.sc.ScErrors;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScHostPort;
import com.monindo.protocol.bacnet.transport.sc.ScLink;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.concurrent.ThreadFactory;
import javax.net.ssl.SSLContext;

/**
 * The direct-connection listener of a server node (Annex AB.4): a TLS 1.3 listener with mutual authentication, the
 * bounded HTTP upgrade for the {@code dc.bsc.bacnet.org} sub-protocol only, and one thread per connection, which the
 * node's switch ({@link ScLink#direct()}) then serves with the accepting peer's cases A, B and C. A connection beyond the
 * limit, or from a peer the filter refuses, is closed before the TLS handshake.
 */
public final class DirectListener implements AutoCloseable {

    private final WsServer server;

    /**
     * Opens the listener.
     *
     * @param tls           the node's TLS context (its certificate, the site CAs)
     * @param maxBvlc       the largest BVLC message the node accepts, also what it tells its peers
     * @param link          the node the connections belong to; a connection that arrives before it exists is closed
     * @param handshakeMillis time for the TLS handshake and the HTTP upgrade
     */
    public DirectListener(SSLContext tls, InetAddress bind, int port, int maxConnections, int maxBvlc,
                          int handshakeMillis, Predicate<InetSocketAddress> peerFilter, ThreadFactory threads,
                          Supplier<ScLink> link) throws IOException {
        this.server = new WsServer(tls, bind, port, maxConnections, maxBvlc, handshakeMillis, peerFilter, threads,
                WsHandshake.DIRECT_SUBPROTOCOL, (ws, socket, peer) -> {
                    ScLink l = link.get();
                    if (l == null) {
                        socket.close();
                        return;
                    }
                    l.direct().accept(ws, socket);
                }, (peer, code, details) -> {
                    ScLink l = link.get();
                    if (l != null) {
                        l.directFailedRequests().record(new ScFailedRequest(System.currentTimeMillis(),
                                ScHostPort.of(peer), null, null, ScErrors.normalise(code), details));
                    }
                });
    }

    /** The bound address. */
    public InetSocketAddress localAddress() {
        return server.localAddress();
    }

    /** Connections refused for the limit or the peer filter. */
    public int refused() {
        return server.refused();
    }

    @Override
    public void close() {
        server.close();
    }
}
