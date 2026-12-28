package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.Ipv4Port;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * The addresses in a Recipient_List: which ones are refused, and what each one means on the link of the server.
 * Network 0 and the server's own network are local; a MAC address without octets is a broadcast.
 */
final class RecipientAddresses implements RecipientRules {

    /** The network number that stands for every network. */
    static final int ALL_NETWORKS = 0xFFFF;
    private static final int IPV4_MAC = 6;
    private static final int IPV6_MAC = 18;

    private final ServerConfig config;
    private final DefaultBACnetNode node;

    RecipientAddresses(ServerConfig config, DefaultBACnetNode node) {
        this.config = config;
        this.node = node;
    }

    @Override
    public String refusal(Recipient recipient, boolean confirmed, boolean forwarder) {
        return switch (recipient) {
            // In a Notification Class, the server itself stands for its Notification Forwarder objects.
            case Recipient.OfDevice d -> !d.value().type().equals(ObjectType.DEVICE) ? "not a device"
                    : forwarder && d.value().instance() == config.identity().instance() ? "the server itself" : null;
            case Recipient.OfAddress a -> forwarder && a.value().networkNumber() == ALL_NETWORKS
                    ? "broadcast to every network" : refusal(a.value(), confirmed);
            case Recipient.Unknown u -> "unknown form of recipient";
        };
    }

    private String refusal(Address a, boolean confirmed) {
        if (a.networkNumber() < 0 || a.networkNumber() > ALL_NETWORKS) {
            return "network number out of range";
        }
        if (isBroadcast(a)) {
            return !config.allowBroadcastRecipients() ? "broadcast address"
                    : confirmed ? "confirmed notifications to a broadcast address" : null;
        }
        byte[] mac = a.macAddress().octets();
        if (mac.length > BACnetAddress.MAX_MAC_LENGTH) {
            return "address too long";
        }
        if (!isLocal(a)) {
            return null;
        }
        if (node.isVirtual() && Arrays.equals(mac, node.virtualMac())) {
            return "the server itself";
        }
        BACnetAddress local = local(mac);
        if (local == null) {
            return "not an address of this network";
        }
        InetSocketAddress ip = local.socketAddress();
        if (ip == null) {
            return null;
        }
        InetAddress host = ip.getAddress();
        if (host.isMulticastAddress()) {
            return "multicast address";
        }
        if (host.isAnyLocalAddress() || ip.getPort() == 0) {
            return "unspecified address";
        }
        return ip.equals(node.boundAddress()) || ip.equals(own()) ? "the server itself" : null;
    }

    private InetSocketAddress own() {
        Ipv4Port port = node.ipv4Port().orElse(null);
        try {
            return port == null ? null
                    : new InetSocketAddress(InetAddress.getByAddress(port.address()), port.udpPort());
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Whether the address is on the server's own network. */
    boolean isLocal(Address a) {
        return a.networkNumber() == 0
                || node.networkNumber().map(n -> n.number() == a.networkNumber()).orElse(false);
    }

    /** Whether the address is on the network that a notification came from. */
    boolean isOn(Address a, Reception reception) {
        return reception.network() == 0 ? isLocal(a) : a.networkNumber() == reception.network();
    }

    @Override
    public boolean isBroadcast(Recipient recipient) {
        return recipient instanceof Recipient.OfAddress a && isBroadcast(a.value());
    }

    /** No octets, every octet X'FF', or the directed broadcast address of the server's IPv4 network. */
    boolean isBroadcast(Address a) {
        byte[] mac = a.macAddress().octets();
        if (a.networkNumber() == ALL_NETWORKS || mac.length == 0) {
            return true;
        }
        boolean ones = true;
        for (byte b : mac) {
            ones &= b == (byte) 0xFF;
        }
        return ones || isLocal(a) && node.onIpv4() && mac.length == IPV4_MAC && isDirectedBroadcast(mac);
    }

    private boolean isDirectedBroadcast(byte[] mac) {
        byte[] host = Arrays.copyOf(mac, 4);
        if (Arrays.equals(host, new byte[] {-1, -1, -1, -1})) {
            return true;
        }
        InetAddress configured = ServerConfig.address(config.network().broadcastAddress());
        // On the loopback interface the "broadcast" address can be the address of one host.
        if (configured != null && !configured.isLoopbackAddress() && Arrays.equals(host, configured.getAddress())) {
            return true;
        }
        Ipv4Port port = node.ipv4Port().orElse(null);
        if (port == null) {
            return false;
        }
        byte[] own = port.address();
        byte[] mask = port.mask();
        if (mask[3] == -1 || mask[3] == -2) {
            return false; // a host route or a point-to-point link has no broadcast address
        }
        for (int i = 0; i < 4; i++) {
            if (host[i] != (byte) (own[i] | ~mask[i])) {
                return false;
            }
        }
        return true;
    }

    /** The address of a station on the server's own link, or {@code null} when the octets do not have its form. */
    BACnetAddress local(byte[] mac) {
        if (node.isVirtual() || node.usesDataLink()) {
            return BACnetAddress.link(mac);
        }
        if (config.sc().secureConnect() != null) {
            return mac.length == BACnetAddress.VMAC_LENGTH ? BACnetAddress.sc(mac) : null;
        }
        if (mac.length != (node.onIpv4() ? IPV4_MAC : IPV6_MAC)) {
            return null;
        }
        int port = (mac[mac.length - 2] & 0xFF) << 8 | mac[mac.length - 1] & 0xFF;
        try {
            return BACnetAddress.ip(new InetSocketAddress(
                    InetAddress.getByAddress(Arrays.copyOf(mac, mac.length - 2)), port));
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
