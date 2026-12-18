package com.monindo.protocol.bacnet.server;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Settings of the BACnet/SC hub function of a server (Annex AB.5): where it listens, its credentials and its limits.
 * Immutable; build with {@link #builder(InetAddress, int, Path, Path, List)}. Give it to
 * {@link BACnetServer.Builder#hub(ScHub)}, together with {@link BACnetServer.Builder#secureConnect}: the server's own
 * node connects to the hub like any other node.
 *
 * <p>Secure defaults: TLS 1.3 only with mutual authentication; the trust anchor is the configured CA
 * certificates only; at most 64 simultaneous hub connections (a connection beyond the limit is closed before the
 * TLS handshake); a connection that stays silent is closed after 600 s (twice the 300 s upper bound of the nodes'
 * heartbeat timeout); the first message must arrive within 10 s. The hub accepts hub connections only: direct
 * connections are accepted by the server's own node on a separate listener ({@link ScDirectAccept}).
 *
 * <p>Failover use: to make this hub the failover hub of a network, point the failover URI of the server's
 * {@link com.monindo.protocol.bacnet.SecureConnect} node, or of other nodes, at it. No further setting is needed: the
 * hub serves its own
 * connections only, and the server's own node is one of them only while it is connected to this hub. While that node is
 * on the primary hub, nothing is bridged between the two networks.
 */
public final class ScHub {

    private final String bindAddress;
    private final int port;
    private final Path certificate;
    private final Path privateKey;
    private final List<Path> caCertificates;
    private final Path revocationList;
    private final int maxConnections;
    private final Duration idleClose;
    private final Duration connectWait;
    private final int maxBvlc;

    private ScHub(Builder b) {
        this.bindAddress = b.bindAddress;
        this.port = b.port;
        this.certificate = Objects.requireNonNull(b.certificate, "certificate");
        this.privateKey = Objects.requireNonNull(b.privateKey, "privateKey");
        if (b.caCertificates.isEmpty()) {
            throw new IllegalArgumentException("at least one CA certificate is required");
        }
        this.caCertificates = List.copyOf(b.caCertificates);
        this.revocationList = b.revocationList;
        if (b.maxConnections < 1 || b.maxConnections > 1024) {
            throw new IllegalArgumentException("maximum connections must be 1..1024");
        }
        this.maxConnections = b.maxConnections;
        this.idleClose = range("idle close", b.idleClose, 600, 86_400);
        this.connectWait = range("connect wait", b.connectWait, 5, 300);
        if (b.maxBvlc < 6000 || b.maxBvlc > 0xFFFF) {
            throw new IllegalArgumentException("maximum BVLC must be 6000..65535 (1497 octets of NPDU plus 4192 of options)");
        }
        this.maxBvlc = b.maxBvlc;
    }

    private static Duration range(String what, Duration d, int minSeconds, int maxSeconds) {
        Objects.requireNonNull(d, what);
        if (d.compareTo(Duration.ofSeconds(minSeconds)) < 0 || d.compareTo(Duration.ofSeconds(maxSeconds)) > 0) {
            throw new IllegalArgumentException(what + " must be " + minSeconds + ".." + maxSeconds + " s");
        }
        return d;
    }

    /**
     * Starts the settings of a hub function.
     *
     * @param bind        the local address to listen on (choose it: there is no wildcard default)
     * @param port        the TCP port, 0 for an ephemeral port (then read it from {@code BACnetServer.localAddress()})
     * @param certificate the hub's operational certificate (PEM)
     * @param privateKey  its private key (PEM, PKCS#8 or SEC1)
     * @param caCertificates the site CA certificates that may have signed the nodes' certificates
     * @return a new builder
     * @throws IllegalArgumentException if the port is out of range
     */
    public static Builder builder(InetAddress bind, int port, Path certificate, Path privateKey,
                                  List<Path> caCertificates) {
        Objects.requireNonNull(bind, "bind");
        if (port < 0 || port > 0xFFFF) {
            throw new IllegalArgumentException("port out of range 0..65535: " + port);
        }
        Builder b = new Builder();
        b.bindAddress = bind.getHostAddress();
        b.port = port;
        b.certificate = Objects.requireNonNull(certificate, "certificate");
        b.privateKey = Objects.requireNonNull(privateKey, "privateKey");
        b.caCertificates = List.copyOf(Objects.requireNonNull(caCertificates, "caCertificates"));
        return b;
    }

    /**
     * The local address to listen on, as an IP literal.
     *
     * @return the IP literal
     */
    public String bindAddress() {
        return bindAddress;
    }

    /**
     * The TCP port of the hub.
     *
     * @return the port, or 0 for a port that the system chooses
     */
    public int port() {
        return port;
    }

    /**
     * The operational certificate of the hub.
     *
     * @return the PEM file
     */
    public Path certificate() {
        return certificate;
    }

    /**
     * The private key of the hub.
     *
     * @return the PEM file, PKCS#8 or SEC1
     */
    public Path privateKey() {
        return privateKey;
    }

    /**
     * The CA certificates that can sign the certificates of the nodes.
     *
     * @return the PEM files, at least one
     */
    public List<Path> caCertificates() {
        return caCertificates;
    }

    /**
     * The certificate revocation list (PEM or DER), or {@code null}.
     *
     * @return the file, or {@code null}
     */
    public Path revocationList() {
        return revocationList;
    }

    /**
     * The largest number of hub connections at the same time.
     *
     * @return 1 to 1024; default 64
     */
    public int maxConnections() {
        return maxConnections;
    }

    /**
     * The silence after which the hub closes a connection.
     *
     * @return 600 s to 86400 s; default 600 s
     */
    public Duration idleClose() {
        return idleClose;
    }

    /**
     * The time that a new connection has to send its Connect-Request.
     *
     * @return 5 s to 300 s; default 10 s
     */
    public Duration connectWait() {
        return connectWait;
    }

    /**
     * The largest BVLC message that the hub accepts, in octets.
     *
     * @return 6000 to 65535; default 8192
     */
    public int maxBvlc() {
        return maxBvlc;
    }

    /** Builder of {@link ScHub}. */
    public static final class Builder {
        private String bindAddress;
        private int port;
        private Path certificate;
        private Path privateKey;
        private List<Path> caCertificates = List.of();
        private Path revocationList;
        private int maxConnections = 64;
        private Duration idleClose = Duration.ofSeconds(600);
        private Duration connectWait = Duration.ofSeconds(10);
        private int maxBvlc = 8192;

        private Builder() {
        }

        /**
         * A certificate revocation list; a revoked node certificate is refused at the TLS handshake.
         *
         * @param crl the file, PEM or DER
         * @return this builder
         */
        public Builder revocationList(Path crl) {
            this.revocationList = Objects.requireNonNull(crl, "crl");
            return this;
        }

        /**
         * Most simultaneous hub connections, 1..1024, default 64.
         *
         * @param max the number, 1 to 1024
         * @return this builder
         */
        public Builder maxConnections(int max) {
            this.maxConnections = max;
            return this;
        }

        /**
         * Closes a connection after this much silence, 600..86400 s, default 600 s.
         *
         * @param d the time, 600 s to 86400 s
         * @return this builder
         */
        public Builder idleClose(Duration d) {
            this.idleClose = d;
            return this;
        }

        /**
         * Time a new connection has to send its Connect-Request, 5..300 s, default 10 s.
         *
         * @param d the time, 5 s to 300 s
         * @return this builder
         */
        public Builder connectWait(Duration d) {
            this.connectWait = d;
            return this;
        }

        /**
         * Largest BVLC message the hub accepts, 6000..65535, default 8192.
         *
         * @param octets the size, 6000 to 65535 octets
         * @return this builder
         */
        public Builder maxBvlc(int octets) {
            this.maxBvlc = octets;
            return this;
        }

        /**
         * Makes the settings, and checks them.
         *
         * @return the settings
         * @throws IllegalArgumentException if no CA certificate is given, or a number is out of range
         */
        public ScHub build() {
            return new ScHub(this);
        }
    }
}
