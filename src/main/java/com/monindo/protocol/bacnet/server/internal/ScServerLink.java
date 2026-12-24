package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.transport.Link;
import com.monindo.protocol.bacnet.transport.sc.ScLink;
import com.monindo.protocol.bacnet.transport.sc.ScSettings;
import com.monindo.protocol.bacnet.transport.sc.ScTls;
import com.monindo.protocol.bacnet.server.ScDirectAccept;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.internal.sc.DirectListener;
import com.monindo.protocol.bacnet.server.internal.sc.HubFunction;
import com.monindo.protocol.bacnet.SecureConnect;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadFactory;

/**
 * What a server adds to the node's BACnet/SC link: the hub function, the direct-connection listener, the Network
 * Port's live values and its certificate files.
 */
final class ScServerLink {

    private final ServerConfig config;
    private final DefaultBACnetNode node;
    private final ObjectDatabase database;
    private final Counters stats;
    private final ThreadFactory threadFactory;
    private static final SecureRandom VMAC_RANDOM = new SecureRandom();

    private volatile HubFunction hub;

    private volatile DirectListener directListener;

    private volatile ScLink scLink;

    ScServerLink(ServerContext context, DefaultBACnetNode node) {
        this.config = context.config();
        this.node = node;
        this.database = context.database();
        this.stats = context.stats();
        this.threadFactory = node.threadFactory();
    }

    /** The live view of the link, for the Network Port. */
    PortSources portSources() {
        return new LivePortSources();
    }

    /** Where the hub function listens, or {@code null}. */
    InetSocketAddress hubAddress() {
        HubFunction h = hub;
        return h == null ? null : h.localAddress();
    }

    /**
     * BACnet/SC: starts the hub function when configured (credentials are read first, fail closed), then the node
     * and waits for its first hub connection.
     */
    Link openSecureConnect() throws BACnetTransportException {
        SecureConnect sc = config.sc().secureConnect();
        ScSettings settings;
        try {
            loadCertificateFiles(sc);
            settings = ScSettings.from(sc);
            if (config.sc().directAccept() != null) {
                settings = settings.withDirectAccept(config.sc().directAccept().advertisedUris(),
                        config.sc().directAccept().maxConnections());
            }
            if (config.sc().hub() != null) {
                startHub(sc);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            closeHub();
            stats.networkErrors.increment();
            throw new BACnetTransportException("cannot start BACnet/SC: " + e.getMessage(), e);
        }
        ScSettings loaded = settings;
        ScLink link;
        try {
            link = node.openSecureLink(loaded, l -> prepareSecureLink(l, loaded));
        } catch (BACnetTransportException | RuntimeException e) {
            scLink = null;
            closeHub();
            throw e;
        }
        return new Link() {
            @Override
            public void send(byte[] datagram, BACnetAddress destination) throws IOException {
                link.send(datagram, destination);
            }

            @Override
            public void broadcast(byte[] datagram) throws IOException {
                link.broadcast(datagram);
            }

            @Override
            public void close() {
                link.close();
                closeHub();
            }
        };
    }

    /** The direct listener needs the link, and must listen before the link announces itself. */
    void prepareSecureLink(ScLink link, ScSettings settings) throws BACnetTransportException {
        scLink = link;
        if (config.sc().directAccept() == null) {
            return;
        }
        try {
            startDirectListener(settings);
        } catch (IOException | RuntimeException e) {
            scLink = null;
            closeHub();
            stats.networkErrors.increment();
            throw new BACnetTransportException("cannot open the BACnet/SC direct-connection listener: "
                    + e.getMessage(), e);
        }
    }

    void startHub(SecureConnect sc) throws IOException, GeneralSecurityException {
        ScHub h = config.sc().hub();
        javax.net.ssl.SSLContext tls = ScTls.context(h.certificate(), h.privateKey(), h.caCertificates(),
                h.revocationList(), null);
        // W-28: the Connect-Accept carries the VMAC of the Network Port, i.e. the node's current VMAC; the value below
        // answers only a peer that connects before the node exists
        byte[] early = new byte[6];
        VMAC_RANDOM.nextBytes(early);
        early[0] = (byte) ((early[0] & 0xF0) | 0x02); // Random-48
        java.util.function.Supplier<byte[]> vmac = () -> {
            ScLink l = scLink;
            return l == null ? early.clone() : l.vmac();
        };
        java.nio.ByteBuffer uuid = java.nio.ByteBuffer.allocate(16);
        uuid.putLong(sc.deviceUuid().getMostSignificantBits()).putLong(sc.deviceUuid().getLeastSignificantBits());
        hub = new HubFunction(tls, ServerConfig.address(h.bindAddress()), h.port(), vmac, uuid.array(),
                h.maxConnections(), h.maxBvlc(), sc.maxNpdu(), (int) h.connectWait().toMillis(),
                (int) h.idleClose().toMillis(), () -> {
                    ScLink l = scLink;
                    return l == null ? 0 : l.hubStatus();
                }, config.peerFilter(), threadFactory);
    }

    void startDirectListener(ScSettings settings) throws IOException {
        ScDirectAccept d = config.sc().directAccept();
        directListener = new DirectListener(settings.tls(), ServerConfig.address(d.bindAddress()), d.port(),
                d.maxConnections(), settings.maxBvlc(), (int) d.connectWait().toMillis(), config.peerFilter(),
                threadFactory, () -> scLink);
    }

    /** The certificate files of the port start with the PEM the node was configured with (fail closed if too big). */
    void loadCertificateFiles(SecureConnect sc) throws IOException {
        database.networkPort().loadCertificateFile(0, java.nio.file.Files.readAllBytes(sc.certificate()));
        List<java.nio.file.Path> cas = sc.caCertificates();
        for (int i = 0; i < 2; i++) {
            database.networkPort().loadCertificateFile(1 + i, i < cas.size() ? java.nio.file.Files.readAllBytes(cas.get(i))
                    : new byte[0]);
        }
    }

    /** The live view of the node for the Network Port: snapshots only, no locks shared with the connections. */
    private final class LivePortSources implements PortSources {
        @Override
        public byte[] vmac() {
            ScLink l = scLink;
            return l == null ? new byte[6] : l.vmac();
        }

        @Override
        public int hubConnectorState() {
            ScLink l = scLink;
            return l == null ? 0 : l.hubStatus();
        }

        @Override
        public com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus primaryHub() {
            ScLink l = scLink;
            return l == null ? com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus.initial()
                    : l.primaryHubStatus();
        }

        @Override
        public com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus failoverHub() {
            ScLink l = scLink;
            return l == null || config.sc().secureConnect().failoverHub() == null ? null : l.failoverHubStatus();
        }

        @Override
        public List<com.monindo.protocol.bacnet.transport.sc.ScPeerStatus> hubFunctionConnections() {
            HubFunction h = hub;
            return h == null ? List.of() : h.connectionStatus();
        }

        @Override
        public List<com.monindo.protocol.bacnet.transport.sc.ScPeerStatus> directConnections() {
            ScLink l = scLink;
            return l == null ? List.of() : l.directConnectionStatus();
        }

        @Override
        public List<com.monindo.protocol.bacnet.transport.sc.ScFailedRequest> failedRequests() {
            List<com.monindo.protocol.bacnet.transport.sc.ScFailedRequest> all = new java.util.ArrayList<>();
            HubFunction h = hub;
            if (h != null) {
                all.addAll(h.failedRequests().snapshot());
            }
            ScLink l = scLink;
            if (l != null) {
                all.addAll(l.directFailedRequests().snapshot());
            }
            all.sort((a, b) -> Long.compare(b.atMillis(), a.atMillis()));
            return all.size() > 32 ? List.copyOf(all.subList(0, 32)) : List.copyOf(all);
        }

        @Override
        public InetSocketAddress hubAddress() {
            HubFunction h = hub;
            return h == null ? null : h.localAddress();
        }

        @Override
        public InetSocketAddress directAddress() {
            DirectListener d = directListener;
            return d == null ? null : d.localAddress();
        }
    }

    void closeHub() {
        DirectListener dl = directListener;
        directListener = null;
        if (dl != null) {
            ScLink l = scLink;
            if (l != null) {
                l.direct().stopAccepting();
            }
            dl.close();
        }
        HubFunction h = hub;
        hub = null;
        if (h != null) {
            h.close();
        }
    }
}
