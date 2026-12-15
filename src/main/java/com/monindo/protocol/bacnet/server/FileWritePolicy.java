package com.monindo.protocol.bacnet.server;

import java.net.InetAddress;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;

/**
 * Decides whether an AtomicWriteFile received from the network may be executed. The server default is
 * {@link #denyAll()}: every AtomicWriteFile is answered with Error OBJECT / FILE_ACCESS_DENIED until the application
 * installs a policy. A file built read-only is refused whatever the policy says. AtomicReadFile is a read, like
 * ReadProperty, and is not subject to this policy.
 *
 * <p>The policy runs on a request worker of the server before any check of the object model. It may be called
 * from several workers at once, for different peers: make it thread-safe. A slow policy delays the later requests of
 * the same peer, and can delay other requests that ask a policy, but never a read (see
 * {@link ServerLimits#maxConcurrentRequests()}). An exception thrown by the policy counts as a refusal.
 *
 * <p>The peer address of a BACnet/IP request is not authenticated. An address-based policy keeps out hosts that do
 * not forge their address; it does not stop a host that can.
 */
@FunctionalInterface
public interface FileWritePolicy {

    /** {@code true} when the request may be executed. */
    boolean permits(RemoteFileWrite request);

    /** Refuses every request (the server default). */
    static FileWritePolicy denyAll() {
        return r -> false;
    }

    /** Permits every request that passes the object model's checks. An explicit choice: anyone may change the files. */
    static FileWritePolicy allowAll() {
        return r -> true;
    }

    /** Permits requests whose source IP address is one of {@code addresses} (any port, local or routed). */
    static FileWritePolicy fromAddresses(Collection<InetAddress> addresses) {
        Set<InetAddress> allowed = Set.copyOf(addresses);
        return r -> r.peer().socketAddress() != null && allowed.contains(r.peer().socketAddress().getAddress());
    }

    /** Permits a request only when both policies permit it. */
    default FileWritePolicy and(FileWritePolicy other) {
        Objects.requireNonNull(other, "other");
        return r -> permits(r) && other.permits(r);
    }
}
