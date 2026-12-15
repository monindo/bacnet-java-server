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
     */
    void activate(ScPortChanges changes) throws IOException;

    /**
     * Erases everything the port holds, for {@link BACnetServer#resetToFactoryDefaults()}: configuration, certificates
     * and private keys. The library has already wiped what it keeps in memory.
     */
    void erase() throws IOException;

    /** Whether GENERATE_CSR_FILE is supported (default: no); asked without any side effect. */
    default boolean supportsCsr() {
        return false;
    }

    /**
     * A signer for a <em>new</em> key pair, called on each GENERATE_CSR_FILE when {@link #supportsCsr()}; the store keeps
     * the private key for the operational certificate that will come back. Never called when {@code supportsCsr()} is
     * false.
     */
    default ScCsrSigner newCsrSigner() throws IOException {
        throw new UnsupportedOperationException("GENERATE_CSR_FILE is not supported");
    }
}
