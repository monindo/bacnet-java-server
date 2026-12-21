package com.monindo.protocol.bacnet.server.simulator;

import java.io.Serial;

/**
 * The simulator did not start: a usage error, a set that cannot be read or is refused, a state file that cannot be
 * loaded, or a socket that cannot be bound. The exception has no stack trace and no cause, so the Java launcher prints
 * it as one line, with exit status 1. Its message never holds text of the EDE set.
 */
public final class SimulatorException extends Exception {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Makes the exception.
     *
     * @param message what went wrong, for the operator
     */
    SimulatorException(String message) {
        super(message, null, false, false);
    }
}
