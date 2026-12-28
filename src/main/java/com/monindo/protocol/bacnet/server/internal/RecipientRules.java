package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.type.Recipient;

/** Which recipients the recipient lists may hold. */
@FunctionalInterface
interface RecipientRules {

    /**
     * Why {@code recipient} is refused, or {@code null} when a list may hold it.
     *
     * @param confirmed whether it wants confirmed notifications
     * @param forwarder whether the list is the one of a Notification Forwarder. It takes neither the server itself nor
     *                  a broadcast to every network. The recipients of the time master follow the same rule for the
     *                  server itself
     */
    String refusal(Recipient recipient, boolean confirmed, boolean forwarder);

    /** Whether the recipient is every device of a network, or of all networks. */
    default boolean isBroadcast(Recipient recipient) {
        return false;
    }
}
