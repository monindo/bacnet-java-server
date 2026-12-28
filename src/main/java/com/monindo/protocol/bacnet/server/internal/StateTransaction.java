package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.apdu.ObjectManagementCodec.InitialValue;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StoredState;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The changes of one request: validated on private copies of the objects, described as a {@link StateBatch} and applied
 * to the served objects only once the store committed them. Until then nothing is visible; dropping the transaction is
 * the rollback. A local change made meanwhile wins: its field is not applied.
 *
 * <p>The staging methods, {@link #batch()} and {@link #publish()} run under the database lock.
 */
final class StateTransaction {

    /** A change to apply to the served object once committed. */
    @FunctionalInterface
    private interface Change {
        void apply(ServedObject live) throws PropertyException;
    }

    private record Effect(ObjectIdentifier object, List<DatabaseState.Field> fields, Change change) {
    }

    private record Touch(ObjectIdentifier object, DatabaseState.Field field) {
    }

    private final ObjectDatabase db;
    private final DatabaseState state;
    private final Map<ObjectIdentifier, ServedObject> copies = new HashMap<>();
    /** The stored fields this request changes, per object. */
    private final Map<ObjectIdentifier, Set<DatabaseState.Field>> fields = new LinkedHashMap<>();
    private final List<Effect> effects = new ArrayList<>();
    private final Set<Touch> local = new HashSet<>();
    private PointObject creating;
    private ObjectIdentifier deleting;
    private StateBatch batch;

    StateTransaction(ObjectDatabase db, DatabaseState state) {
        this.db = db;
        this.state = state;
    }

    // ---- staging ----------------------------------------------------------------------------------------------------

    /** The object as this request sees it: its private copy. */
    ServedObject view(ObjectIdentifier id) throws PropertyException {
        ServedObject live = db.find(id);
        return copies.computeIfAbsent(live.identifier(), k -> live.copy());
    }

    /** One write from the network, after the write policy permitted it; never the Network Port. */
    void write(ObjectIdentifier id, PropertyReference ref, BACnetValue value, long priority) throws PropertyException {
        ServedObject copy = view(id);
        LocalDateTime now = db.clock.get();
        db.apply(copy, ref, value, priority, now);
        PropertyIdentifier p = ref.property();
        DatabaseState.Field field = p.equals(PropertyIdentifier.PRESENT_VALUE) && copy instanceof PointObject o
                && o.isCommandable()
                ? new DatabaseState.Field(PropertyIdentifier.PRIORITY_ARRAY, priority < 0 ? 16 : (int) priority)
                : new DatabaseState.Field(p, 0);
        change(copy, copy instanceof ScheduleObject && !copy.added().contains(p)
                ? List.of(ObjectDatabase.scheduleFields(p)) : List.of(field),
                live -> db.apply(live, ref, value, priority, now));
        if (copy.events() != null && copy.events().takeChanged()) {
            // The transition that the write causes is committed with it.
            fields.computeIfAbsent(copy.identifier(), k -> new LinkedHashSet<>()).add(DatabaseState.EVENTS);
        }
        if (copy instanceof EventLogObject log && log.takeRecordsChanged()
                || copy instanceof TrendLogObject t && t.takeRecordsChanged() && !p.equals(PropertyIdentifier.TRIGGER)) {
            // An emptied log is empty in the store too. A sample is stored later, like those of a polled log.
            fields.computeIfAbsent(copy.identifier(), k -> new LinkedHashSet<>()).add(DatabaseState.RECORDS);
        }
    }

    /** AtomicWriteFile, stream access, after the file-write policy permitted it; returns where the data goes. */
    long writeFile(ObjectIdentifier id, long start, byte[] data) throws PropertyException {
        if (!(view(id) instanceof FileObject f)) {
            db.files().checkFile(id);
            throw new IllegalStateException("not a file: " + id);
        }
        LocalDateTime now = db.clock.get();
        long at = f.write(start, data, now);
        change(f, List.of(DatabaseState.CONTENT, DatabaseState.ARCHIVE),
                live -> ((FileObject) live).write(start, data, now));
        return at;
    }

    private void change(ServedObject copy, List<DatabaseState.Field> changes, Change change) {
        ObjectIdentifier id = copy.identifier();
        for (DatabaseState.Field field : changes) {
            if (state.persisted(copy, field)) {
                fields.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(field);
            }
        }
        effects.add(new Effect(id, changes, change));
    }

    /** CreateObject: the object is prepared and its identifier and name reserved. */
    ObjectIdentifier create(ObjectType type, ObjectIdentifier requested, List<InitialValue> values)
            throws ObjectDatabase.CreateRefused {
        creating = db.creation().prepare(type, requested, values);
        return creating.identifier();
    }

    /** DeleteObject of an object that is not protected; {@code false} when there is none. */
    boolean delete(ObjectIdentifier id) {
        if (!db.objects.containsKey(id)) {
            return false;
        }
        deleting = id;
        return true;
    }

    // ---- reservation and local changes ------------------------------------------------------------------------------

    boolean creating() {
        return creating != null;
    }

    boolean reserves(ObjectIdentifier id) {
        return creating != null && creating.identifier().equals(id);
    }

    boolean reserves(String name) {
        return creating != null && creating.name().equals(name);
    }

    void touched(ObjectIdentifier id, DatabaseState.Field field) {
        local.add(new Touch(id, field));
    }

    /** Whether the batch being committed writes this object. */
    boolean includes(ObjectIdentifier id) {
        return batch != null && (batch.removes().contains(id)
                || batch.saves().stream().anyMatch(s -> s.object().equals(id)));
    }

    // ---- commit ---------------------------------------------------------------------------------------------------

    /**
     * What the store has to commit, or {@code null} when the request changes nothing that is stored.
     *
     * @return the batch; {@link #tooLarge()} says whether it may be committed
     */
    StateBatch batch() {
        List<StoredState> saves = new ArrayList<>();
        Set<ObjectIdentifier> removes = new LinkedHashSet<>();
        fields.forEach((id, changes) -> {
            Set<DatabaseState.Field> all = new LinkedHashSet<>(state.changed.getOrDefault(id, Set.of()));
            all.addAll(changes);
            saves.add(new StoredState(id, id.equals(db.device.identifier())
                    ? state.encodeDevice(db.device.databaseRevision(), state.fingerprint(null, null), copies.get(id), all)
                    : state.encodeObject(copies.get(id), all, state.created.get(id))));
        });
        ObjectIdentifier device = db.device.identifier();
        long revision = db.device.databaseRevision() + 1 & 0xFFFF_FFFFL;
        if (creating != null) {
            ObjectIdentifier id = creating.identifier();
            saves.add(new StoredState(id, state.encodeObject(creating, createdFields(),
                    state.tombstones.contains(id))));
            saves.add(new StoredState(device,
                    state.encodeDevice(revision, state.fingerprint(creating, null), db.device, deviceFields())));
        } else if (deleting != null) {
            Boolean replaces = state.created.get(deleting);
            if (replaces == null || replaces) {
                saves.add(new StoredState(deleting, DatabaseState.encodeTombstone()));
            } else {
                removes.add(deleting);
            }
            saves.add(new StoredState(device,
                    state.encodeDevice(revision, state.fingerprint(null, deleting), db.device, deviceFields())));
        }
        if (saves.isEmpty() && removes.isEmpty()) {
            return null;
        }
        batch = new StateBatch(saves, removes);
        state.staged(batch);
        return batch;
    }

    private Set<DatabaseState.Field> deviceFields() {
        return state.changed.getOrDefault(db.device.identifier(), Set.of());
    }

    private static Set<DatabaseState.Field> createdFields() {
        return new LinkedHashSet<>(List.of(new DatabaseState.Field(PropertyIdentifier.PRESENT_VALUE, 0),
                new DatabaseState.Field(PropertyIdentifier.OUT_OF_SERVICE, 0)));
    }

    /** Whether a state of the batch is larger than the server would load again. */
    boolean tooLarge() {
        return batch != null && batch.saves().stream().anyMatch(s -> s.state().length > state.maxEntrySize());
    }

    /**
     * Applies the changes to the served objects.
     *
     * @return what to notify once the lock is released
     */
    List<Runnable> publish() {
        Set<ObjectIdentifier> notify = new LinkedHashSet<>();
        List<Runnable> notifications = new ArrayList<>();
        for (Effect effect : effects) {
            ServedObject live = effect.object().equals(db.device.identifier()) ? db.device
                    : db.objects.get(effect.object());
            if (live == null || local.contains(new Touch(effect.object(), DatabaseState.OBJECT))
                    || effect.fields().stream().anyMatch(f -> local.contains(new Touch(effect.object(), f)))) {
                continue;
            }
            try {
                effect.change().apply(live);
            } catch (PropertyException e) {
                continue; // a local change made the write impossible: the local change wins
            }
            for (DatabaseState.Field field : effect.fields()) {
                if (state.persisted(live, field)) {
                    state.changed.computeIfAbsent(effect.object(), k -> new LinkedHashSet<>()).add(field);
                }
            }
            events(live);
            if (live instanceof EventLogObject log) {
                state.recordsChanged(log);
            } else if (live instanceof TrendLogObject log) {
                state.recordsChanged(log);
            }
            notify.add(effect.object());
        }
        if (creating != null) {
            ObjectIdentifier id = creating.identifier();
            db.creation().insert(creating);
            state.created.put(id, state.tombstones.remove(id));
            state.changed.put(id, createdFields());
        }
        if (deleting != null && !local.contains(new Touch(deleting, DatabaseState.OBJECT))) {
            ObjectIdentifier id = deleting;
            ServedObject removed = db.objects.remove(id);
            if (removed != null) {
                db.names.remove(removed.name());
                db.device.incrementDatabaseRevision();
                Boolean replaces = state.created.remove(id);
                if (replaces == null || replaces) {
                    state.tombstones.add(id);
                }
                state.changed.remove(id);
                notifications.add(() -> db.listener.removed(id));
            }
        }
        if (batch != null) {
            state.committed(batch);
        }
        notify.forEach(id -> notifications.add(() -> db.listener.changed(id)));
        return notifications;
    }

    /** The event state of a served object after its write: what the batch did not store like this is stored later. */
    private void events(ServedObject live) {
        if (live.events() == null || !live.events().takeChanged()) {
            return;
        }
        ServedObject copy = copies.get(live.identifier());
        if (copy != null && copy.events().stored().equals(live.events().stored())) {
            state.changed.computeIfAbsent(live.identifier(), k -> new LinkedHashSet<>()).add(DatabaseState.EVENTS);
        } else {
            live.events().markChanged();
            state.eventsChanged(live);
        }
    }

    /** The commit failed: nothing is applied, and the live state is written again later. */
    void failed() {
        if (batch != null) {
            state.failed(batch);
        }
    }
}
