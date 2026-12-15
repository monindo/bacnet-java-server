package com.monindo.protocol.bacnet.server;

import java.net.InetAddress;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;

/**
 * Decides whether a DeviceCommunicationControl or ReinitializeDevice received from the network may be executed. The
 * server default is {@link #denyAll()}: both are answered with Error SERVICES / SERVICE_REQUEST_DENIED until the
 * application installs a policy. A DeviceCommunicationControl that disables communication is a denial of service
 * for every other client of the device: permit it only to the peers that must have it.
 *
 * <p>The policy runs on a request worker of the server, before the password check (a refused peer does not learn
 * whether its password was right). It may be called from several workers at once: make it thread-safe. A slow policy
 * never delays a read (see {@link ServerLimits#maxConcurrentRequests()}). An exception thrown by the policy counts as a
 * refusal.
 *
 * <p>The peer address is not authenticated on BACnet/IP, and the protocol's password travels in clear text: neither
 * stops a host that can forge its address or read the network.
 */
@FunctionalInterface
public interface DeviceControlPolicy {

    /** {@code true} when the request may be executed. */
    boolean permits(RemoteDeviceControl request);

    /** Refuses every request (the server default). */
    static DeviceControlPolicy denyAll() {
        return r -> false;
    }

    /** Permits every request (subject to the password, when one is configured). An explicit choice. */
    static DeviceControlPolicy allowAll() {
        return r -> true;
    }

    /** Permits requests whose source IP address is one of {@code addresses} (any port, local or routed). */
    static DeviceControlPolicy fromAddresses(Collection<InetAddress> addresses) {
        Set<InetAddress> allowed = Set.copyOf(addresses);
        return r -> r.peer().socketAddress() != null && allowed.contains(r.peer().socketAddress().getAddress());
    }

    /** Permits a request only when both policies permit it. */
    default DeviceControlPolicy and(DeviceControlPolicy other) {
        Objects.requireNonNull(other, "other");
        return r -> permits(r) && other.permits(r);
    }
}
