package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.util.List;
import java.util.Set;

/**
 * The changes one {@link StateStore#commit(StateBatch)} applies as a whole.
 *
 * @param saves   states to keep, replacing what the store holds for their objects
 * @param removes objects whose state is deleted
 */
public record StateBatch(List<StoredState> saves, Set<ObjectIdentifier> removes) {

    /**
     * Copies the lists.
     *
     * @throws NullPointerException if a list or an element is {@code null}
     */
    public StateBatch {
        saves = List.copyOf(saves);
        removes = Set.copyOf(removes);
    }
}
