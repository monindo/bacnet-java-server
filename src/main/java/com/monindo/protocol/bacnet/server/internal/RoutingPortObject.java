package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.Ipv4Port;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * A read-only Network Port object of a port of a gateway or of a virtual device: Network_Type BACNET_IPV4 (the
 * gateway's own BACnet/IP port) or VIRTUAL (a virtual network). Nothing in it is writable: Network_Number is read-only,
 * a deviation for a router port. Accessed under the {@link ObjectDatabase} lock; {@link #read} never throws.
 */
final class RoutingPortObject implements ServedObject {

    static final int NETWORK_TYPE_IPV4 = 5;
    static final int NETWORK_TYPE_VIRTUAL = 7;
    static final int PROTOCOL_LEVEL_BACNET_APPLICATION = 2;
    /** A port that only routes: the device's application layer is not on it. */
    static final int PROTOCOL_LEVEL_PROTOCOL = 1;
    static final int QUALITY_CONFIGURED = 3;
    static final int BACNET_IP_MODE_NORMAL = 0;
    static final int ROUTER_AVAILABLE = 0;
    static final int ROUTER_BUSY = 1;
    static final int APDU_LENGTH = 1_476;

    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.ROUTING_TABLE);
    private static final Set<PropertyIdentifier> ARRAYS = Set.of(PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.IP_DNS_SERVER);

    private final ObjectIdentifier identifier;
    private final String name;
    private final int networkType;
    private final int protocolLevel;
    private final IntSupplier networkNumber;
    private final Supplier<byte[]> mac;
    /** The IPv4 values of a BACnet/IP port (empty until the port is open), or {@code null} for a virtual port. */
    private final Supplier<Optional<Ipv4Port>> ip;
    /** The routes through the port, or {@code null} when the port has no Routing_Table. */
    private final Supplier<List<DefaultBACnetNode.LearnedRoute>> routes;
    private final List<PropertyIdentifier> properties;

    /**
     * @param ip     the IPv4 values of a BACnet/IP port, {@code null} for a virtual port
     * @param routes the routes through the port for Routing_Table, or {@code null} for none
     */
    RoutingPortObject(int instance, String name, int protocolLevel, IntSupplier networkNumber,
                      Supplier<byte[]> mac, Supplier<Optional<Ipv4Port>> ip,
                      Supplier<List<DefaultBACnetNode.LearnedRoute>> routes) {
        this.identifier = ObjectIdentifier.of(ObjectType.NETWORK_PORT, instance);
        this.name = name;
        this.networkType = ip != null ? NETWORK_TYPE_IPV4 : NETWORK_TYPE_VIRTUAL;
        this.protocolLevel = protocolLevel;
        this.networkNumber = networkNumber;
        this.mac = mac;
        this.ip = ip;
        this.routes = routes;
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.RELIABILITY, PropertyIdentifier.OUT_OF_SERVICE,
                PropertyIdentifier.NETWORK_TYPE, PropertyIdentifier.PROTOCOL_LEVEL, PropertyIdentifier.NETWORK_NUMBER,
                PropertyIdentifier.NETWORK_NUMBER_QUALITY, PropertyIdentifier.CHANGES_PENDING,
                PropertyIdentifier.MAC_ADDRESS, PropertyIdentifier.APDU_LENGTH, PropertyIdentifier.LINK_SPEED));
        if (routes != null) {
            p.add(PropertyIdentifier.ROUTING_TABLE);
        }
        if (ip != null) {
            p.addAll(List.of(PropertyIdentifier.BACNET_IP_MODE, PropertyIdentifier.IP_ADDRESS,
                    PropertyIdentifier.BACNET_IP_UDP_PORT, PropertyIdentifier.IP_SUBNET_MASK,
                    PropertyIdentifier.IP_DEFAULT_GATEWAY, PropertyIdentifier.IP_DNS_SERVER));
        }
        this.properties = List.copyOf(p);
    }

    @Override
    public ObjectIdentifier identifier() {
        return identifier;
    }

    @Override
    public String name() {
        return name;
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

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)) {
            return new BACnetValue.ObjectId(identifier);
        } else if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
            return BACnetValue.CharacterString.of(name);
        } else if (p.equals(PropertyIdentifier.OBJECT_TYPE)) {
            return new BACnetValue.Enumerated(ObjectType.NETWORK_PORT.value());
        } else if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties);
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(new boolean[4]);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(NetworkPortObject.RELIABILITY_NO_FAULT_DETECTED);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE) || p.equals(PropertyIdentifier.CHANGES_PENDING)) {
            return new BACnetValue.Bool(false);
        } else if (p.equals(PropertyIdentifier.NETWORK_TYPE)) {
            return new BACnetValue.Enumerated(networkType);
        } else if (p.equals(PropertyIdentifier.PROTOCOL_LEVEL)) {
            return new BACnetValue.Enumerated(protocolLevel);
        } else if (p.equals(PropertyIdentifier.NETWORK_NUMBER)) {
            return new BACnetValue.Unsigned(networkNumber.getAsInt());
        } else if (p.equals(PropertyIdentifier.NETWORK_NUMBER_QUALITY)) {
            return new BACnetValue.Enumerated(QUALITY_CONFIGURED);
        } else if (p.equals(PropertyIdentifier.MAC_ADDRESS)) {
            return new BACnetValue.OctetString(mac.get());
        } else if (p.equals(PropertyIdentifier.APDU_LENGTH)) {
            return new BACnetValue.Unsigned(APDU_LENGTH);
        } else if (p.equals(PropertyIdentifier.LINK_SPEED)) {
            return new BACnetValue.Real(0f); // unknown
        } else if (p.equals(PropertyIdentifier.ROUTING_TABLE)) {
            return routingTable();
        } else if (p.equals(PropertyIdentifier.BACNET_IP_MODE)) {
            return new BACnetValue.Enumerated(BACNET_IP_MODE_NORMAL);
        } else if (p.equals(PropertyIdentifier.IP_ADDRESS)) {
            return new BACnetValue.OctetString(ip.get().map(Ipv4Port::address).orElse(new byte[4]));
        } else if (p.equals(PropertyIdentifier.BACNET_IP_UDP_PORT)) {
            return new BACnetValue.Unsigned(ip.get().map(Ipv4Port::udpPort).orElse(0));
        } else if (p.equals(PropertyIdentifier.IP_SUBNET_MASK)) {
            return new BACnetValue.OctetString(ip.get().map(Ipv4Port::mask).orElse(new byte[4]));
        } else if (p.equals(PropertyIdentifier.IP_DEFAULT_GATEWAY)) {
            return new BACnetValue.OctetString(new byte[4]); // not known to the library
        } else if (p.equals(PropertyIdentifier.IP_DNS_SERVER)) {
            return new BACnetValue.ValueList(List.of());
        }
        return new BACnetValue.Null();
    }

    /** BACnetLIST of BACnetRouterEntry: network-number [0], mac-address [1], status [2], in sequence. */
    private BACnetValue routingTable() {
        List<BACnetValue> out = new ArrayList<>();
        for (DefaultBACnetNode.LearnedRoute r : routes.get()) {
            out.add(new BACnetValue.Context(0, unsigned(r.network())));
            out.add(new BACnetValue.Context(1, r.routerMac()));
            out.add(new BACnetValue.Context(2, new byte[] {(byte) (r.busy() ? ROUTER_BUSY : ROUTER_AVAILABLE)}));
        }
        return new BACnetValue.ValueList(out);
    }

    /** The content octets of an Unsigned of at most 16 bits. */
    private static byte[] unsigned(int value) {
        return value < 0x100 ? new byte[] {(byte) value} : new byte[] {(byte) (value >> 8), (byte) value};
    }
}
