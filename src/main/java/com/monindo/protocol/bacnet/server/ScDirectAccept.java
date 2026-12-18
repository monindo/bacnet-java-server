package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.transport.sc.Ascii;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Settings of the BACnet/SC direct-connection listener of a server (Annex AB.4): where it listens for other nodes that
 * want to connect to it directly instead of through the hub, and the {@code wss://} URIs it tells them. Immutable;
 * build
 * with {@link #builder(InetAddress, int)}. Give it to {@link BACnetServer.Builder#directConnect(ScDirectAccept)},
 * together with {@link BACnetServer.Builder#secureConnect}: the listener uses the node's credentials, so the same
 * certificate authorities and revocation list apply as for the hub connection. A server does not need a hub function to
 * accept direct connections.
 *
 * <p>A server with these settings advertises "direct connections accepted" and answers an Address-Resolution that
 * reaches it through the hub with {@code advertisedUris}, which the peer may not be able to reach from its own network
 * (they are what the operator configures, for example a name or address on the other side of a firewall). With no
 * URI configured it answers with an empty list: it accepts direct connections but cannot say where.
 *
 * <p>Defaults: at most 16 simultaneous direct connections (a connection beyond the limit is closed without an answer;
 * the
 * TCP peer filter of the server applies before the TLS handshake), the first message within 10 s. Without these
 * settings
 * the server accepts no direct connection and refuses an Address-Resolution with NAK
 * OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED.
 */
public final class ScDirectAccept {

    /** The most URIs advertised, and the longest one. */
    static final int MAX_URIS = 8;
    static final int MAX_URI_LENGTH = 512;

    private final String bindAddress;
    private final int port;
    private final List<URI> advertisedUris;
    private final int maxConnections;
    private final Duration connectWait;

    private ScDirectAccept(Builder b) {
        this.bindAddress = b.bindAddress;
        this.port = b.port;
        this.advertisedUris = List.copyOf(b.advertisedUris);
        if (advertisedUris.size() > MAX_URIS) {
            throw new IllegalArgumentException("at most " + MAX_URIS + " advertised URIs");
        }
        for (URI u : advertisedUris) {
            if (u == null || u.getHost() == null || !Ascii.equalsIgnoreCase("wss", String.valueOf(u.getScheme()))
                    || u.toString().length() > MAX_URI_LENGTH || u.toString().indexOf(' ') >= 0) {
                throw new IllegalArgumentException("an advertised URI must be wss://host[:port][/path], without "
                        + "spaces, at most " + MAX_URI_LENGTH + " characters: " + u);
            }
        }
        if (b.maxConnections < 1 || b.maxConnections > 256) {
            throw new IllegalArgumentException("maximum connections must be 1..256");
        }
        this.maxConnections = b.maxConnections;
        Objects.requireNonNull(b.connectWait, "connect wait");
        if (b.connectWait.compareTo(Duration.ofSeconds(5)) < 0 || b.connectWait.compareTo(Duration.ofSeconds(300)) > 0) {
            throw new IllegalArgumentException("connect wait must be 5..300 s");
        }
        this.connectWait = b.connectWait;
    }

    /**
     * Starts the settings of a direct-connection listener.
     *
     * @param bind the local address to listen on (choose it: there is no wildcard default)
     * @param port the TCP port, 1..65535 (the URIs to advertise name it, so an ephemeral port is not offered)
     * @return a new builder
     * @throws IllegalArgumentException if the port is out of range
     */
    public static Builder builder(InetAddress bind, int port) {
        Objects.requireNonNull(bind, "bind");
        if (port < 1 || port > 0xFFFF) {
            throw new IllegalArgumentException("port out of range 1..65535: " + port);
        }
        Builder b = new Builder();
        b.bindAddress = bind.getHostAddress();
        b.port = port;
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
     * The TCP port of the listener.
     *
     * @return the port, 1 to 65535
     */
    public int port() {
        return port;
    }

    /**
     * The {@code wss://} URIs returned to a node that asks for the address of this one; possibly none.
     *
     * @return the URIs, in an unmodifiable list
     */
    public List<URI> advertisedUris() {
        return advertisedUris;
    }

    /**
     * The largest number of direct connections at the same time.
     *
     * @return 1 to 256; default 16
     */
    public int maxConnections() {
        return maxConnections;
    }

    /**
     * The time that a new connection has to send its Connect-Request.
     *
     * @return 5 s to 300 s; default 10 s
     */
    public Duration connectWait() {
        return connectWait;
    }

    /** Builder of {@link ScDirectAccept}. */
    public static final class Builder {
        private String bindAddress;
        private int port;
        private List<URI> advertisedUris = List.of();
        private int maxConnections = 16;
        private Duration connectWait = Duration.ofSeconds(10);

        private Builder() {
        }

        /**
         * The {@code wss://} URIs to give in an Address-Resolution-ACK, at most 8; default none.
         *
         * @param uris the URIs, each {@code wss://host[:port][/path]}, at most 512 characters
         * @return this builder
         */
        public Builder advertisedUris(List<URI> uris) {
            this.advertisedUris = List.copyOf(Objects.requireNonNull(uris, "uris"));
            return this;
        }

        /**
         * Most simultaneous direct connections, 1..256, default 16.
         *
         * @param max the number, 1 to 256
         * @return this builder
         */
        public Builder maxConnections(int max) {
            this.maxConnections = max;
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
         * Makes the settings, and checks them.
         *
         * @return the settings
         * @throws IllegalArgumentException if there are more than 8 URIs, a URI is not valid, or a number is out of
         *                                  range
         */
        public ScDirectAccept build() {
            return new ScDirectAccept(this);
        }
    }
}
