package com.monindo.protocol.bacnet.server.internal.sc;

import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.transport.sc.ScSockets;
import com.monindo.protocol.bacnet.transport.sc.ScTls;
import com.monindo.protocol.bacnet.transport.sc.WsConnection;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * The WebSocket server of the hub function: a TLS 1.3 listener (mutual authentication through the context's trust
 * manager), the bounded HTTP upgrade for one sub-protocol only (hub or direct connection), and one thread per
 * connection. A connection beyond
 * the limit, or from a peer the filter refuses, is closed before the TLS handshake. Nothing but binary frames is
 * accepted ({@link WsConnection} closes with 1003 on text).
 */
final class WsServer implements AutoCloseable {

    /** Serves one accepted WebSocket connection until it ends; the socket is closed afterwards. */
    interface Handler {
        void serve(WsConnection ws, SSLSocket socket, InetSocketAddress peer) throws IOException;
    }

    /** Told of a connection that failed in the TLS handshake or the HTTP upgrade (SC_Failed_Connection_Requests). */
    @FunctionalInterface
    interface FailureSink {
        void failed(InetSocketAddress peer, int errorCode, String details);
    }

    private final SSLServerSocket listener;
    private final FailureSink failures;
    private final Handler handler;
    private final Predicate<InetSocketAddress> peerFilter;
    private final ThreadFactory threads;
    private final int maxConnections;
    private final int maxMessage;
    private final int handshakeMillis;
    private final String subprotocol;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger refused = new AtomicInteger();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    /** Counted down by {@link #close()}: ends the wait after a failed accept. */
    private final CountDownLatch closing = new CountDownLatch(1);

    WsServer(SSLContext tls, InetAddress bind, int port, int maxConnections, int maxMessage, int handshakeMillis,
             Predicate<InetSocketAddress> peerFilter, ThreadFactory threads, String subprotocol, Handler handler)
            throws IOException {
        this(tls, bind, port, maxConnections, maxMessage, handshakeMillis, peerFilter, threads, subprotocol, handler,
                null);
    }

    WsServer(SSLContext tls, InetAddress bind, int port, int maxConnections, int maxMessage, int handshakeMillis,
             Predicate<InetSocketAddress> peerFilter, ThreadFactory threads, String subprotocol, Handler handler,
             FailureSink failures) throws IOException {
        this.failures = failures;
        this.subprotocol = subprotocol;
        this.maxConnections = maxConnections;
        this.maxMessage = maxMessage;
        this.handshakeMillis = handshakeMillis;
        this.peerFilter = peerFilter;
        this.threads = threads;
        this.handler = handler;
        if (!(tls.getServerSocketFactory().createServerSocket() instanceof SSLServerSocket l)) {
            throw new IOException("the TLS context does not create TLS server sockets");
        }
        try {
            l.setSSLParameters(ScTls.parameters(null, false));
            l.bind(new InetSocketAddress(bind, port), 128);
        } catch (IOException | RuntimeException e) {
            l.close();
            throw e;
        }
        this.listener = l;
        Thread t = threads.newThread(this::acceptLoop);
        if (t == null) {
            listener.close();
            throw new IllegalStateException("thread factory returned null");
        }
        t.start();
    }

    InetSocketAddress localAddress() {
        return (InetSocketAddress) listener.getLocalSocketAddress();
    }

    /** Connections refused for the limit or the peer filter. */
    int refused() {
        return refused.get();
    }

    int active() {
        return active.get();
    }

    private void acceptLoop() {
        int failures = 0;
        while (!closed) {
            try {
                Socket s = listener.accept();
                failures = 0;
                accepted(s);
            } catch (IOException e) {
                // a failed accept (for example out of descriptors) must not end the hub, nor keep a processor busy
                if (closedWithin(retryDelayMillis(++failures))) {
                    return;
                }
            }
        }
    }

    /** The wait after {@code failures} failed accepts in a row: from 10 ms, doubled each time, to 1 s. */
    static long retryDelayMillis(int failures) {
        return Math.min(1_000, 10L << Math.min(Math.max(failures - 1, 0), 7));
    }

    /** Waits; {@code true} as soon as the server is closed. */
    private boolean closedWithin(long millis) {
        try {
            return closing.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return closed; // only close() ends the accept loop
        }
    }

    /** Starts the thread of one connection. Whatever fails here ends this connection only. */
    private void accepted(Socket s) {
        InetSocketAddress peer = (InetSocketAddress) s.getRemoteSocketAddress();
        if (peer == null || active.get() >= maxConnections || !permitted(peer)) {
            refused.incrementAndGet();
            ScSockets.closeQuietly(s);
            return;
        }
        active.incrementAndGet();
        sockets.add(s);
        // close() may have gone over the sockets already
        if (closed || !start(threads, () -> run((SSLSocket) s, peer))) {
            active.decrementAndGet();
            sockets.remove(s);
            ScSockets.closeQuietly(s);
        }
    }

    /** The peer filter is application code: one that throws refuses the peer. */
    private boolean permitted(InetSocketAddress peer) {
        try {
            return peerFilter == null || peerFilter.test(peer);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Starts a thread; {@code false} when the factory or the system gives none. */
    static boolean start(ThreadFactory threads, Runnable task) {
        try {
            Thread t = threads.newThread(task);
            if (t == null) {
                return false;
            }
            t.start();
            return true;
        } catch (RuntimeException | OutOfMemoryError e) { // the error is "unable to create native thread"
            return false;
        }
    }

    private void run(SSLSocket s, InetSocketAddress peer) {
        try {
            s.setSoTimeout(handshakeMillis);
            try {
                s.startHandshake();
            } catch (SSLException e) {
                report(peer, ScTls.acceptCode(e));
                throw e;
            }
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            try {
                WsHandshake.server(in, s.getOutputStream(), subprotocol);
            } catch (IOException e) {
                report(peer, (int) ErrorCode.HTTP_NO_UPGRADE.value());
                throw e;
            }
            handler.serve(new WsConnection(in, s.getOutputStream(), false, maxMessage), s, peer);
        } catch (IOException | RuntimeException e) {
            // the connection ends; the handler already answered what the protocol asks for
        } finally {
            sockets.remove(s);
            active.decrementAndGet();
            ScSockets.closeQuietly(s);
        }
    }

    /** Only the code is reported: its registry name is the details, never the exception message (peer octets). */
    private void report(InetSocketAddress peer, int code) {
        if (failures != null) {
            failures.failed(peer, code, com.monindo.protocol.bacnet.transport.sc.ScErrors.detail(code));
        }
    }

    @Override
    public void close() {
        closed = true;
        closing.countDown();
        try {
            listener.close();
        } catch (IOException e) {
            // closed
        }
        for (Socket s : sockets) {
            ScSockets.closeQuietly(s);
        }
    }
}
