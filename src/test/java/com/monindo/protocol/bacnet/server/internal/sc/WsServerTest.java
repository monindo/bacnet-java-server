package com.monindo.protocol.bacnet.server.internal.sc;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.sctest.TestPki;
import com.monindo.protocol.bacnet.transport.sc.ScTls;
import com.monindo.protocol.bacnet.transport.sc.WsHandshake;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.security.KeyManagementException;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The accept loop while the system refuses to accept, for example because the process has no descriptor left. */
@Timeout(30)
class WsServerTest {

    private static final TestPki PKI = TestPki.shared();

    private final AtomicInteger attempts = new AtomicInteger();
    private volatile boolean failing = true;
    private SSLContext tls;

    @BeforeEach
    void credentials() throws Exception {
        TestPki.Identity id = PKI.valid("hub");
        tls = ScTls.context(id.cert(), id.key(), List.of(PKI.ca()), null, null);
    }

    private WsServer start(AtomicReference<Thread> acceptThread, CountDownLatch served) throws IOException {
        return new WsServer(new FailingContext(), InetAddress.getLoopbackAddress(), 0, 4, 8192, 5000, null, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            acceptThread.compareAndSet(null, t);
            return t;
        }, WsHandshake.HUB_SUBPROTOCOL, (ws, socket, peer) -> served.countDown());
    }

    @Test
    void failedAcceptsAreRetriedSlowlyAndTheServerThenAcceptsAgain() throws Exception {
        CountDownLatch served = new CountDownLatch(1);
        try (WsServer server = start(new AtomicReference<>(), served)) {
            Thread.sleep(400);
            assertThat(attempts.get()).isBetween(2, 8); // the waits: 10, 20, 40, 80, 160 and 320 ms
            failing = false;
            try (SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(),
                    server.localAddress().getPort())) {
                s.setSoTimeout(5000);
                s.startHandshake();
                WsHandshake.client(new BufferedInputStream(s.getInputStream()), s.getOutputStream(), "127.0.0.1", "/",
                        WsHandshake.HUB_SUBPROTOCOL);
                assertThat(served.await(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void closingEndsTheWaitAfterAFailedAccept() throws Exception {
        AtomicReference<Thread> acceptThread = new AtomicReference<>();
        WsServer server = start(acceptThread, new CountDownLatch(1));
        while (attempts.get() < 8) { // the loop now waits 1 s
            Thread.sleep(10);
        }
        server.close();
        acceptThread.get().join(500);
        assertThat(acceptThread.get().isAlive()).isFalse();
    }

    // ---- a TLS context whose listener fails to accept while {@code failing} ---------------------------------------

    private final class FailingContext extends SSLContext {
        FailingContext() {
            super(new FailingSpi(), tls.getProvider(), tls.getProtocol());
        }
    }

    private final class FailingSpi extends SSLContextSpi {
        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) throws KeyManagementException {
            throw new KeyManagementException("already initialised");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return tls.getSocketFactory();
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return new FailingFactory(tls.getServerSocketFactory());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return tls.createSSLEngine();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return tls.createSSLEngine(host, port);
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return tls.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return tls.getClientSessionContext();
        }
    }

    private final class FailingFactory extends SSLServerSocketFactory {
        private final SSLServerSocketFactory real;

        FailingFactory(SSLServerSocketFactory real) {
            this.real = real;
        }

        @Override
        public ServerSocket createServerSocket() throws IOException {
            return new FailingListener((SSLServerSocket) real.createServerSocket());
        }

        @Override
        public ServerSocket createServerSocket(int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog, InetAddress bind) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return real.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return real.getSupportedCipherSuites();
        }
    }

    private final class FailingListener extends SSLServerSocket {
        private final SSLServerSocket real;

        FailingListener(SSLServerSocket real) throws IOException {
            this.real = real;
        }

        @Override
        public Socket accept() throws IOException {
            attempts.incrementAndGet();
            if (failing) {
                throw new SocketException("Too many open files");
            }
            return real.accept();
        }

        @Override
        public void bind(SocketAddress address, int backlog) throws IOException {
            real.bind(address, backlog);
        }

        @Override
        public void close() throws IOException {
            real.close();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return real.getEnabledCipherSuites();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            real.setEnabledCipherSuites(suites);
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return real.getSupportedCipherSuites();
        }

        @Override
        public String[] getSupportedProtocols() {
            return real.getSupportedProtocols();
        }

        @Override
        public String[] getEnabledProtocols() {
            return real.getEnabledProtocols();
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            real.setEnabledProtocols(protocols);
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            real.setNeedClientAuth(need);
        }

        @Override
        public boolean getNeedClientAuth() {
            return real.getNeedClientAuth();
        }

        @Override
        public void setWantClientAuth(boolean want) {
            real.setWantClientAuth(want);
        }

        @Override
        public boolean getWantClientAuth() {
            return real.getWantClientAuth();
        }

        @Override
        public void setUseClientMode(boolean mode) {
            real.setUseClientMode(mode);
        }

        @Override
        public boolean getUseClientMode() {
            return real.getUseClientMode();
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            real.setEnableSessionCreation(flag);
        }

        @Override
        public boolean getEnableSessionCreation() {
            return real.getEnableSessionCreation();
        }

        @Override
        public SSLParameters getSSLParameters() {
            return real.getSSLParameters();
        }

        @Override
        public void setSSLParameters(SSLParameters parameters) {
            real.setSSLParameters(parameters);
        }

        @Override
        public SocketAddress getLocalSocketAddress() {
            return real.getLocalSocketAddress();
        }
    }
}
