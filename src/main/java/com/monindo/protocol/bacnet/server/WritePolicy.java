package com.monindo.protocol.bacnet.server;

import java.net.InetAddress;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;

/**
 * Decides whether a write received from the network may be executed. The server
 * default is {@link #denyAll()}: every WriteProperty and WritePropertyMultiple is answered with Error
 * SECURITY / WRITE_ACCESS_DENIED until the application installs a policy.
 *
 * <p>The policy runs on a request worker of the server before the write's datatype and range checks. It may be called
 * from several workers at once, for different peers: make it thread-safe. A slow policy delays the later requests of
 * the same peer, and can delay other requests that ask a policy, but never a read (see
 * {@link ServerLimits#maxConcurrentRequests()}). An exception thrown by the policy counts as a refusal.
 *
 * {@snippet class=JavadocSnippetsTest region=write-policy}
 *
 * <p>The peer address of a BACnet/IP request is not authenticated. An address-based policy keeps out hosts that do
 * not forge their address; it does not stop a host that can.
 */
@FunctionalInterface
public interface WritePolicy {

    /**
     * {@code true} when the write may be executed.
     *
     * @param write the write, as received
     * @return {@code true} if the server can execute it
     */
    boolean permits(RemoteWrite write);

    /**
     * Refuses every write (the server default).
     *
     * @return the policy
     */
    static WritePolicy denyAll() {
        return DenyAll.WRITES;
    }

    /**
     * Permits every write that passes the property model's checks. An explicit choice: anyone may command.
     *
     * @return the policy
     */
    static WritePolicy allowAll() {
        return w -> true;
    }

    /**
     * Permits writes whose requester IP address is one of {@code addresses}, on any port. The requester is a peer on
     * the local BACnet/IP network, or, for a device behind its own gateway, the original BACnet/IP sender on the
     * gateway's network. Every other routed write is refused: the IP address of a router says nothing about the
     * sender behind it.
     *
     * @param addresses the IP addresses of the requesters to permit
     * @return the policy
     */
    static WritePolicy fromAddresses(Collection<InetAddress> addresses) {
        Set<InetAddress> allowed = Set.copyOf(addresses);
        return w -> w.requester() != null && allowed.contains(w.requester().getAddress());
    }

    /**
     * Permits a write only when both policies permit it.
     *
     * @param other the other policy
     * @return a policy that permits only what both policies permit
     */
    default WritePolicy and(WritePolicy other) {
        Objects.requireNonNull(other, "other");
        return w -> permits(w) && other.permits(w);
    }
}
