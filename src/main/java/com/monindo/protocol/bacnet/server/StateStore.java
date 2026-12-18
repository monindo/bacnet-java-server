package com.monindo.protocol.bacnet.server;

import java.io.IOException;
import java.util.List;

/**
 * Where a server keeps what was changed after it was configured, so that the changes survive a restart. The library has
 * no storage of its own: the application implements this interface and gives it to
 * {@code BACnetServer.Builder.stateStore(..)}.
 *
 * <p>With a store, a request from the network is acknowledged only after {@link #commit(StateBatch)} returned. Each
 * request is one batch. When {@code commit} throws, nothing of the request is applied and the peer gets Error
 * device/operational-problem. When it takes longer than {@link ServerLimits#stateCommitTimeout()}, the request is not
 * answered; a later success is then applied, and a later failure is not.
 *
 * <p>Calls to {@code commit} never overlap: they come from one thread of the server. When a commit does not return,
 * {@code erase()} or the {@code load()} of another server can be called while it still runs. {@link #load()} is called
 * from
 * {@code BACnetServer.start()}, {@link #erase()} from {@code BACnetServer.resetToFactoryDefaults()}, both on the
 * caller's thread. The state is not encrypted and not authenticated: whoever can change the store can command the
 * server's points at its next start. Protect it accordingly. It never holds a password.
 */
public interface StateStore {

    /**
     * Every stored state, at most one for each object, in any order. Called once, by {@code start()}.
     *
     * @return the states
     * @throws IOException if the states cannot be read: the server then does not start
     */
    List<StoredState> load() throws IOException;

    /**
     * Applies the batch: all of it or nothing, and durable when this returns. A save replaces the state of its object;
     * a remove deletes it, and removing what is not stored is not an error.
     *
     * @param batch the changes of one request
     * @throws IOException if nothing of the batch was applied
     */
    void commit(StateBatch batch) throws IOException;

    /**
     * Erases every stored state ({@code resetToFactoryDefaults()}).
     *
     * @throws IOException if the store cannot erase
     */
    void erase() throws IOException;
}
