package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.util.Arrays;
import java.util.Objects;

/**
 * The stored state of one object, as a {@link StateStore} keeps it. The octets are opaque and versioned: store them
 * unchanged. The array is copied; {@code toString()} gives its length only.
 *
 * @param object the object the state belongs to
 * @param state  the octets to keep
 */
public record StoredState(ObjectIdentifier object, byte[] state) {

    /**
     * Checks the components, and copies the state.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    public StoredState {
        Objects.requireNonNull(object, "object");
        state = Objects.requireNonNull(state, "state").clone();
    }

    /**
     * A copy of the octets.
     *
     * @return a copy of the state
     */
    @Override
    public byte[] state() {
        return state.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof StoredState s && object.equals(s.object) && Arrays.equals(state, s.state);
    }

    @Override
    public int hashCode() {
        return 31 * object.hashCode() + Arrays.hashCode(state);
    }

    @Override
    public String toString() {
        return "StoredState[object=" + object + ", state=" + state.length + " octets]";
    }
}
