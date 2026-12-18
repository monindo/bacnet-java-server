package com.monindo.protocol.bacnet.server;

import java.io.IOException;

/**
 * Where a configurable Network Port keeps what the network changed. The library has no storage of its own and never
 * restarts anything: a change written to the port waits as pending (Changes_Pending), and on ReinitializeDevice
 * ACTIVATE_CHANGES or WARMSTART the pending values are handed to {@link #activate(ScPortChanges)}, after which the
 * server's reinitialize handler runs. The integrator persists the values and rebuilds the server (close, then build
 * with a new {@code SecureConnect}). Calls come from the server's callback executor, never from a connection thread.
 */
public interface ScPortStore {

    /**
     * Persists the changes that become effective now. If it throws, the failure is reported as a diagnostic and the
     * reinitialize handler still runs: the state the server restarts into is the integrator's to decide.
     *
     * @param changes the changes
     * @throws IOException if the changes cannot be stored
     */
    void activate(ScPortChanges changes) throws IOException;

    /**
     * Erases everything the port holds, for {@link BACnetServer#resetToFactoryDefaults()}: configuration, certificates
     * and private keys. The library has already wiped what it keeps in memory.
     *
     * @throws IOException if the store cannot erase
     */
    void erase() throws IOException;

    /**
     * Whether GENERATE_CSR_FILE is supported (default: no); asked without any side effect.
     *
     * @return {@code true} if the store gives signers
     */
    default boolean supportsCsr() {
        return false;
    }

    /**
     * A signer for a <em>new</em> key pair, called on each GENERATE_CSR_FILE when {@link #supportsCsr()}; the store
     * keeps
     * the private key for the operational certificate that will come back. Never called when {@code supportsCsr()} is
     * false.
     *
     * @return a signer for a new key pair
     * @throws IOException if the store cannot make a key pair
     */
    default ScCsrSigner newCsrSigner() throws IOException {
        throw new UnsupportedOperationException("GENERATE_CSR_FILE is not supported");
    }
}
