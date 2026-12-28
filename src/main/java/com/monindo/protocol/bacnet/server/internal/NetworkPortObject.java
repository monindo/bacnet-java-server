package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.server.ScPortChanges;
import com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScPeerStatus;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The Network Port object of a BACnet/SC node (Network_Type SECURE_CONNECT, 135-2020cc clause 12.56). Every property is read-only unless the port has a store;
 * with one, the configurable properties accept writes that wait as pending (Changes_Pending) until activation. Live
 * values come from {@link PortSources}. Accessed under the {@link ObjectDatabase} lock; {@link #read} never throws,
 * because ReadPropertyMultiple calls it without a guard.
 */
final class NetworkPortObject implements ServedObject {

    static final int NETWORK_TYPE_SECURE_CONNECT = 11;
    static final int PROTOCOL_LEVEL_BACNET_APPLICATION = 2;
    static final int QUALITY_UNKNOWN = 0;
    static final int QUALITY_CONFIGURED = 3;
    static final int RELIABILITY_NO_FAULT_DETECTED = 0;
    static final int APDU_LENGTH = 1_476;
    /** Longest URI the port stores (as for the accept URIs of the node). */
    static final int MAX_URI_LENGTH = 512;

    // BACnetNetworkPortCommand
    static final int CMD_IDLE = 0;
    static final int CMD_DISCARD_CHANGES = 1;
    static final int CMD_GENERATE_CSR_FILE = 8;
    static final int CMD_VALIDATE_CHANGES = 9;
    private static final int CMD_LAST_KNOWN = 9;

    /** What a Command write asks the database to do after the port accepted it. */
    enum Action { DISCARD, VALIDATE, GENERATE_CSR }

    /** The configuration of the port (seconds for the timers); {@code failover} is "" for none. */
    record Cfg(String primary, String failover, int minReconnect, int maxReconnect, int connectWait,
               int disconnectWait, int heartbeat, boolean initiate, boolean accept, boolean hubEnable) {
    }

    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION,
            PropertyIdentifier.CURRENT_HEALTH, PropertyIdentifier.SC_PRIMARY_HUB_CONNECTION_STATUS,
            PropertyIdentifier.SC_FAILOVER_HUB_CONNECTION_STATUS);
    private static final Set<PropertyIdentifier> ARRAYS = Set.of(PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.ISSUER_CERTIFICATE_FILES, PropertyIdentifier.SC_HUB_FUNCTION_ACCEPT_URIS,
            PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_URIS);

    private final ServerConfig config;
    private final ScNetworkPort port;
    private final ObjectIdentifier identifier;
    private final ObjectIdentifier[] files;
    private final Supplier<LocalDateTime> clock;
    private final ZoneId zone;
    private final boolean hasStore;
    private final boolean hasFailover;
    private final List<PropertyIdentifier> properties;
    private final Set<PropertyIdentifier> writable;
    private final List<String> directAcceptUris;
    private volatile PortSources sources = PortSources.NONE;
    private Cfg effective;
    private Cfg pending;
    private volatile boolean changesPending;
    private BACnetValue validation;

    NetworkPortObject(ServerConfig config, ScNetworkPort port, ObjectIdentifier[] files,
                      Supplier<LocalDateTime> clock) {
        this.config = config;
        this.port = port;
        this.files = files.clone();
        this.clock = clock;
        this.zone = config.clock().getZone();
        this.identifier = ObjectIdentifier.of(ObjectType.NETWORK_PORT, port.instance());
        SecureConnect sc = config.sc().secureConnect();
        this.hasStore = port.store().isPresent();
        this.hasFailover = sc.failoverHub() != null;
        this.directAcceptUris = config.sc().directAccept() == null ? List.of()
                : config.sc().directAccept().advertisedUris().stream().map(URI::toString).toList();
        this.effective = new Cfg(sc.primaryHub().toString(), hasFailover ? sc.failoverHub().toString() : "",
                (int) sc.minimumReconnect().toSeconds(), (int) sc.maximumReconnect().toSeconds(),
                (int) sc.connectWait().toSeconds(), (int) sc.disconnectWait().toSeconds(),
                (int) sc.heartbeat().toSeconds(), sc.directConnectInitiate(), config.sc().directAccept() != null,
                config.sc().hub() != null);
        this.pending = effective;
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST));
        if (port.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        p.addAll(List.of(PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.RELIABILITY,
                PropertyIdentifier.OUT_OF_SERVICE, PropertyIdentifier.NETWORK_TYPE, PropertyIdentifier.PROTOCOL_LEVEL,
                PropertyIdentifier.CHANGES_PENDING));
        if (hasStore) {
            p.add(PropertyIdentifier.COMMAND);
            p.add(PropertyIdentifier.COMMAND_VALIDATION_RESULT);
        }
        p.addAll(List.of(PropertyIdentifier.CURRENT_HEALTH, PropertyIdentifier.NETWORK_NUMBER,
                PropertyIdentifier.NETWORK_NUMBER_QUALITY, PropertyIdentifier.APDU_LENGTH,
                PropertyIdentifier.MAC_ADDRESS, PropertyIdentifier.MAX_BVLC_LENGTH_ACCEPTED,
                PropertyIdentifier.MAX_NPDU_LENGTH_ACCEPTED, PropertyIdentifier.SC_PRIMARY_HUB_URI,
                PropertyIdentifier.SC_FAILOVER_HUB_URI, PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME,
                PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME, PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT,
                PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT, PropertyIdentifier.SC_HEARTBEAT_TIMEOUT,
                PropertyIdentifier.SC_HUB_CONNECTOR_STATE, PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE,
                PropertyIdentifier.ISSUER_CERTIFICATE_FILES, PropertyIdentifier.CERTIFICATE_SIGNING_REQUEST_FILE,
                PropertyIdentifier.SC_PRIMARY_HUB_CONNECTION_STATUS));
        if (hasFailover) {
            p.add(PropertyIdentifier.SC_FAILOVER_HUB_CONNECTION_STATUS);
        }
        if (config.sc().hub() != null) {
            p.addAll(List.of(PropertyIdentifier.SC_HUB_FUNCTION_ENABLE, PropertyIdentifier.SC_HUB_FUNCTION_ACCEPT_URIS,
                    PropertyIdentifier.SC_HUB_FUNCTION_BINDING, PropertyIdentifier.SC_HUB_FUNCTION_CONNECTION_STATUS));
        }
        p.add(PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE);
        if (config.sc().directAccept() != null) {
            p.addAll(List.of(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE,
                    PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_URIS, PropertyIdentifier.SC_DIRECT_CONNECT_BINDING));
        }
        p.add(PropertyIdentifier.SC_DIRECT_CONNECT_CONNECTION_STATUS);
        if (config.sc().hub() != null || config.sc().directAccept() != null) {
            p.add(PropertyIdentifier.SC_FAILED_CONNECTION_REQUESTS);
        }
        this.properties = Collections.unmodifiableList(p);
        Set<PropertyIdentifier> w = new java.util.HashSet<>();
        if (hasStore) {
            w.addAll(List.of(PropertyIdentifier.COMMAND, PropertyIdentifier.SC_PRIMARY_HUB_URI,
                    PropertyIdentifier.SC_FAILOVER_HUB_URI, PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME,
                    PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME, PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT,
                    PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT, PropertyIdentifier.SC_HEARTBEAT_TIMEOUT,
                    PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE));
            if (config.sc().hub() != null) {
                w.add(PropertyIdentifier.SC_HUB_FUNCTION_ENABLE);
            }
            if (config.sc().directAccept() != null) {
                w.add(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE);
            }
        }
        this.writable = Set.copyOf(w);
        this.validation = ScPortValues.health(nowMillis(), ErrorClass.OBJECT.value(), ErrorCode.SUCCESS.value(), -1,
                null, zone);
    }

    void attach(PortSources sources) {
        this.sources = sources;
    }

    boolean hasStore() {
        return hasStore;
    }

    ScNetworkPort port() {
        return port;
    }

    ObjectIdentifier file(int index) {
        return files[index];
    }

    // ---- ServedObject -------------------------------------------------------------------------------------------

    @Override
    public ObjectIdentifier identifier() {
        return identifier;
    }

    @Override
    public String name() {
        return port.name();
    }

    @Override
    public List<PropertyIdentifier> properties() {
        return properties;
    }

    @Override
    public boolean isOptional(PropertyIdentifier property) {
        return OPTIONAL.contains(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return ARRAYS.contains(property);
    }

    private long nowMillis() {
        return clock.get().atZone(zone).toInstant().toEpochMilli();
    }

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        PortSources s = sources;
        if (p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)) {
            return new BACnetValue.ObjectId(identifier);
        } else if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
            return BACnetValue.CharacterString.of(port.name());
        } else if (p.equals(PropertyIdentifier.OBJECT_TYPE)) {
            return new BACnetValue.Enumerated(ObjectType.NETWORK_PORT.value());
        } else if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties);
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(port.description().orElse(""));
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(new boolean[4]);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(RELIABILITY_NO_FAULT_DETECTED);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            return new BACnetValue.Bool(false);
        } else if (p.equals(PropertyIdentifier.NETWORK_TYPE)) {
            return new BACnetValue.Enumerated(NETWORK_TYPE_SECURE_CONNECT);
        } else if (p.equals(PropertyIdentifier.PROTOCOL_LEVEL)) {
            return new BACnetValue.Enumerated(PROTOCOL_LEVEL_BACNET_APPLICATION);
        } else if (p.equals(PropertyIdentifier.CHANGES_PENDING)) {
            return new BACnetValue.Bool(changesPending);
        } else if (p.equals(PropertyIdentifier.COMMAND)) {
            return new BACnetValue.Enumerated(CMD_IDLE); // every command completes within the write
        } else if (p.equals(PropertyIdentifier.COMMAND_VALIDATION_RESULT)) {
            return validation;
        } else if (p.equals(PropertyIdentifier.CURRENT_HEALTH)) {
            return currentHealth(s);
        } else if (p.equals(PropertyIdentifier.NETWORK_NUMBER)) {
            return new BACnetValue.Unsigned(port.networkNumber().orElse(0));
        } else if (p.equals(PropertyIdentifier.NETWORK_NUMBER_QUALITY)) {
            return new BACnetValue.Enumerated(port.networkNumber().isPresent() ? QUALITY_CONFIGURED : QUALITY_UNKNOWN);
        } else if (p.equals(PropertyIdentifier.APDU_LENGTH)) {
            return new BACnetValue.Unsigned(APDU_LENGTH);
        } else if (p.equals(PropertyIdentifier.MAC_ADDRESS)) {
            return new BACnetValue.OctetString(s.vmac());
        } else if (p.equals(PropertyIdentifier.MAX_BVLC_LENGTH_ACCEPTED)) {
            return new BACnetValue.Unsigned(config.sc().secureConnect().maxBvlc());
        } else if (p.equals(PropertyIdentifier.MAX_NPDU_LENGTH_ACCEPTED)) {
            return new BACnetValue.Unsigned(config.sc().secureConnect().maxNpdu());
        } else if (p.equals(PropertyIdentifier.SC_PRIMARY_HUB_URI)) {
            return BACnetValue.CharacterString.of(pending.primary());
        } else if (p.equals(PropertyIdentifier.SC_FAILOVER_HUB_URI)) {
            return BACnetValue.CharacterString.of(pending.failover());
        } else if (p.equals(PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME)) {
            return new BACnetValue.Unsigned(pending.minReconnect());
        } else if (p.equals(PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME)) {
            return new BACnetValue.Unsigned(pending.maxReconnect());
        } else if (p.equals(PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT)) {
            return new BACnetValue.Unsigned(pending.connectWait());
        } else if (p.equals(PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT)) {
            return new BACnetValue.Unsigned(pending.disconnectWait());
        } else if (p.equals(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)) {
            return new BACnetValue.Unsigned(pending.heartbeat());
        } else if (p.equals(PropertyIdentifier.SC_HUB_CONNECTOR_STATE)) {
            return new BACnetValue.Enumerated(s.hubConnectorState());
        } else if (p.equals(PropertyIdentifier.OPERATIONAL_CERTIFICATE_FILE)) {
            return new BACnetValue.ObjectId(files[0]);
        } else if (p.equals(PropertyIdentifier.ISSUER_CERTIFICATE_FILES)) {
            return new BACnetValue.ValueList(List.of(new BACnetValue.ObjectId(files[1]),
                    new BACnetValue.ObjectId(files[2])));
        } else if (p.equals(PropertyIdentifier.CERTIFICATE_SIGNING_REQUEST_FILE)) {
            return new BACnetValue.ObjectId(files[3]);
        } else if (p.equals(PropertyIdentifier.SC_PRIMARY_HUB_CONNECTION_STATUS)) {
            return ScPortValues.hubConnection(s.primaryHub(), zone);
        } else if (p.equals(PropertyIdentifier.SC_FAILOVER_HUB_CONNECTION_STATUS)) {
            ScConnectionStatus f = s.failoverHub();
            return ScPortValues.hubConnection(f == null ? ScConnectionStatus.initial() : f, zone);
        } else if (p.equals(PropertyIdentifier.SC_HUB_FUNCTION_ENABLE)) {
            return new BACnetValue.Bool(pending.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_HUB_FUNCTION_ACCEPT_URIS)) {
            return hubAcceptUris(s.hubAddress());
        } else if (p.equals(PropertyIdentifier.SC_HUB_FUNCTION_BINDING)) {
            return BACnetValue.CharacterString.of(binding(config.sc().hub().bindAddress(), s.hubAddress(),
                    config.sc().hub().port()));
        } else if (p.equals(PropertyIdentifier.SC_HUB_FUNCTION_CONNECTION_STATUS)) {
            List<BACnetValue> out = new ArrayList<>();
            for (ScPeerStatus c : s.hubFunctionConnections()) {
                out.add(ScPortValues.hubFunctionConnection(c, zone));
            }
            return new BACnetValue.ValueList(out);
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE)) {
            return new BACnetValue.Bool(pending.initiate());
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE)) {
            return new BACnetValue.Bool(pending.accept());
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_URIS)) {
            List<BACnetValue> out = new ArrayList<>();
            for (String u : directAcceptUris) {
                out.add(BACnetValue.CharacterString.of(u));
            }
            return new BACnetValue.ValueList(out);
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_BINDING)) {
            return BACnetValue.CharacterString.of(binding(config.sc().directAccept().bindAddress(), s.directAddress(),
                    config.sc().directAccept().port()));
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_CONNECTION_STATUS)) {
            List<BACnetValue> out = new ArrayList<>();
            for (ScPeerStatus c : s.directConnections()) {
                out.add(ScPortValues.directConnection(c, zone));
            }
            return new BACnetValue.ValueList(out);
        } else if (p.equals(PropertyIdentifier.SC_FAILED_CONNECTION_REQUESTS)) {
            List<BACnetValue> out = new ArrayList<>();
            for (ScFailedRequest r : s.failedRequests()) {
                out.add(ScPortValues.failedRequest(r, zone));
            }
            return new BACnetValue.ValueList(out);
        }
        // not reachable for a property of the model; RPM must never see an exception from here
        return new BACnetValue.Null();
    }

    private BACnetValue currentHealth(PortSources s) {
        long now = nowMillis();
        if (s.hubConnectorState() != 0) {
            return ScPortValues.health(now, ErrorClass.OBJECT.value(), ErrorCode.SUCCESS.value(), -1, null, zone);
        }
        ScConnectionStatus st = s.primaryHub();
        int code = st.errorCode() == ScConnectionStatus.NO_ERROR ? (int) ErrorCode.OTHER.value() : st.errorCode();
        return ScPortValues.health(now, ScPortValues.errorClassOf(code), code,
                PropertyIdentifier.SC_PRIMARY_HUB_URI.value(),
                st.errorDetails().isEmpty() ? "no hub connection" : st.errorDetails(), zone);
    }

    /** The hub function's URIs: derived from the bind address when it names one, none for a wildcard bind. */
    private BACnetValue hubAcceptUris(InetSocketAddress bound) {
        String bind = config.sc().hub().bindAddress();
        int port = bound != null ? bound.getPort() : config.sc().hub().port();
        if (bind == null || bind.isEmpty() || isWildcard(bind)) {
            return new BACnetValue.ValueList(List.of());
        }
        return new BACnetValue.ValueList(List.of(BACnetValue.CharacterString.of("wss://" + hostLiteral(bind) + ":"
                + port)));
    }

    private static boolean isWildcard(String bind) {
        return "0.0.0.0".equals(bind) || "::".equals(bind) || "0:0:0:0:0:0:0:0".equals(bind);
    }

    private static String hostLiteral(String bind) {
        return bind.indexOf(':') >= 0 ? "[" + bind + "]" : bind;
    }

    /** "bind:port" with the port actually bound; a wildcard bind reads as "*:port". */
    private static String binding(String bind, InetSocketAddress bound, int configured) {
        int p = bound != null ? bound.getPort() : configured;
        String host = bind == null || bind.isEmpty() || isWildcard(bind) ? "*" : hostLiteral(bind);
        return host + ":" + p;
    }

    // ---- writes ------------------------------------------------------------------------------------

    boolean changesPending() {
        return changesPending;
    }

    boolean isWritable(PropertyIdentifier p) {
        return writable.contains(p);
    }

    /** Sets Changes_Pending after a write to a certificate file. */
    void markPending() {
        changesPending = true;
    }

    /**
     * Writes a configurable property (not Command). The value is checked against the ranges of
     * {@code SecureConnect}; a successful write sets Changes_Pending (12.56.Y*).
     *
     * @throws PropertyException property / invalid-data-type for the wrong datatype, value-out-of-range otherwise
     */
    void write(PropertyIdentifier p, BACnetValue v) throws PropertyException {
        Cfg c = pending;
        if (p.equals(PropertyIdentifier.SC_PRIMARY_HUB_URI)) {
            String uri = text(v);
            requireWss(uri, false);
            pending = new Cfg(uri, c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_FAILOVER_HUB_URI)) {
            String uri = text(v);
            requireWss(uri, true);
            pending = new Cfg(c.primary(), uri, c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME)) {
            int n = seconds(v, 2, 300);
            pending = new Cfg(c.primary(), c.failover(), n, c.maxReconnect(), c.connectWait(), c.disconnectWait(),
                    c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_MAXIMUM_RECONNECT_TIME)) {
            int n = seconds(v, 2, 600);
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), n, c.connectWait(), c.disconnectWait(),
                    c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_CONNECT_WAIT_TIMEOUT)) {
            int n = seconds(v, 5, 300);
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), n, c.disconnectWait(),
                    c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_DISCONNECT_WAIT_TIMEOUT)) {
            int n = seconds(v, 5, 300);
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(), n,
                    c.heartbeat(), c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_HEARTBEAT_TIMEOUT)) {
            int n = seconds(v, 3, 300);
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), n, c.initiate(), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_INITIATE_ENABLE)) {
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), c.heartbeat(), flag(v), c.accept(), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_DIRECT_CONNECT_ACCEPT_ENABLE)) {
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), c.heartbeat(), c.initiate(), flag(v), c.hubEnable());
        } else if (p.equals(PropertyIdentifier.SC_HUB_FUNCTION_ENABLE)) {
            pending = new Cfg(c.primary(), c.failover(), c.minReconnect(), c.maxReconnect(), c.connectWait(),
                    c.disconnectWait(), c.heartbeat(), c.initiate(), c.accept(), flag(v));
        } else {
            throw PropertyException.writeAccessDenied();
        }
        changesPending = true;
    }

    private static String text(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.CharacterString s)) {
            throw PropertyException.invalidDatatype();
        }
        if (s.text() == null) {
            throw PropertyException.valueOutOfRange();
        }
        return s.text();
    }

    private static int seconds(BACnetValue v, int min, int max) throws PropertyException {
        if (!(v instanceof BACnetValue.Unsigned u)) {
            throw PropertyException.invalidDatatype();
        }
        if (u.value() < min || u.value() > max) {
            throw PropertyException.valueOutOfRange();
        }
        return (int) u.value();
    }

    private static boolean flag(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.Bool b)) {
            throw PropertyException.invalidDatatype();
        }
        return b.value();
    }

    /** A {@code wss://} URI of at most {@value #MAX_URI_LENGTH} characters; {@code allowEmpty} for no failover hub. */
    private static void requireWss(String uri, boolean allowEmpty) throws PropertyException {
        if (uri.isEmpty() && allowEmpty) {
            return;
        }
        if (!validWss(uri)) {
            throw PropertyException.valueOutOfRange();
        }
    }

    static boolean validWss(String uri) {
        if (uri.isEmpty() || uri.length() > MAX_URI_LENGTH) {
            return false;
        }
        try {
            URI u = new URI(uri);
            return "wss".equals(u.getScheme()) && u.getHost() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    // ---- commands -----------------------------------------------------------------------------------------------

    /**
     * Checks a Command write: IDLE and numbers beyond the enumeration are out of range, the known commands the port
     * does not support are refused as such, and while changes are pending only DISCARD_CHANGES and VALIDATE_CHANGES
     * are accepted (12.56.14).
     *
     * @param csr whether GENERATE_CSR_FILE is supported (the store has a signer)
     */
    Action command(BACnetValue v, boolean csr) throws PropertyException {
        if (!(v instanceof BACnetValue.Enumerated e)) {
            throw PropertyException.invalidDatatype();
        }
        long cmd = e.value();
        if (cmd == CMD_IDLE || cmd < 0 || cmd > CMD_LAST_KNOWN) {
            throw PropertyException.valueOutOfRange();
        }
        boolean supported = cmd == CMD_DISCARD_CHANGES || cmd == CMD_VALIDATE_CHANGES
                || cmd == CMD_GENERATE_CSR_FILE && csr;
        if (!supported) {
            throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED);
        }
        if (changesPending && cmd != CMD_DISCARD_CHANGES && cmd != CMD_VALIDATE_CHANGES) {
            throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.INVALID_VALUE_IN_THIS_STATE);
        }
        return cmd == CMD_DISCARD_CHANGES ? Action.DISCARD : cmd == CMD_VALIDATE_CHANGES ? Action.VALIDATE
                : Action.GENERATE_CSR;
    }

    /** DISCARD_CHANGES: the configuration reverts; the caller reverts the certificate files. */
    void discard() {
        pending = effective;
        changesPending = false;
    }

    /** VALIDATE_CHANGES: checks the pending configuration and, through {@code certificates}, the certificate files. */
    void validate(Optional<PortCertificates.Failure> certificates) {
        long now = nowMillis();
        Cfg c = pending;
        PropertyIdentifier badProperty = null;
        String details = null;
        if (c.minReconnect() > c.maxReconnect()) {
            badProperty = PropertyIdentifier.SC_MINIMUM_RECONNECT_TIME;
            details = "the minimum reconnect time exceeds the maximum";
        }
        if (badProperty != null) {
            validation = ScPortValues.health(now, ErrorClass.PROPERTY.value(), ErrorCode.VALUE_OUT_OF_RANGE.value(),
                    badProperty.value(), details, zone);
        } else if (certificates.isPresent()) {
            PortCertificates.Failure f = certificates.get();
            validation = ScPortValues.health(now, f.errorClass().value(), f.errorCode().value(),
                    f.property().value(), f.details(), zone);
        } else {
            validation = ScPortValues.health(now, ErrorClass.OBJECT.value(), ErrorCode.SUCCESS.value(), -1, null,
                    zone);
        }
    }

    /**
     * ACTIVATE_CHANGES / WARMSTART with changes pending: the pending configuration becomes the effective one and is
     * returned as the snapshot for the store; Changes_Pending is cleared.
     */
    ScPortChanges activate(ReinitializedState trigger, Optional<String> operational, List<String> issuers) {
        Cfg c = pending;
        effective = c;
        changesPending = false;
        List<URI> accept = new ArrayList<>();
        for (String u : directAcceptUris) {
            accept.add(URI.create(u));
        }
        return new ScPortChanges(trigger, URI.create(c.primary()),
                c.failover().isEmpty() ? Optional.empty() : Optional.of(URI.create(c.failover())),
                Duration.ofSeconds(c.minReconnect()), Duration.ofSeconds(c.maxReconnect()),
                Duration.ofSeconds(c.connectWait()), Duration.ofSeconds(c.disconnectWait()),
                Duration.ofSeconds(c.heartbeat()), c.initiate(), c.accept(), accept, c.hubEnable(), operational,
                issuers);
    }
}
