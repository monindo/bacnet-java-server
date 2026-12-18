package com.monindo.protocol.bacnet.server;

/**
 * Decides whether a list change from the network may be executed. The server default is {@link #denyAll()}: every
 * AddListElement and RemoveListElement is answered with Error SECURITY / WRITE_ACCESS_DENIED. A permissive
 * {@link WritePolicy} does not allow list changes. The policy runs on a request worker: make it thread-safe. An
 * exception thrown by the policy counts as a refusal.
 */
@FunctionalInterface
public interface ListElementPolicy {

    /**
     * {@code true} when the change may be executed.
     *
     * @param change the change, as received
     * @return {@code true} if the server can execute it
     */
    boolean permits(RemoteListChange change);

    /**
     * Refuses every change (the server default).
     *
     * @return the policy
     */
    static ListElementPolicy denyAll() {
        return DenyAll.LIST_ELEMENTS;
    }

    /**
     * Permits every change to a writable list property. An explicit choice: anyone may change the lists.
     *
     * @return the policy
     */
    static ListElementPolicy allowAll() {
        return c -> true;
    }
}
