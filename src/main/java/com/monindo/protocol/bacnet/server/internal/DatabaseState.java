package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StoredState;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * What an {@link ObjectDatabase} with a state store remembers about its stored state: the fields changed after
 * configuration, the network-created objects, the tombstones and the local changes not written yet. It also loads the
 * stored states at start. Every member is accessed under the database lock.
 *
 * <p>Never stored: passwords, the addresses of peers other than the recipients of notifications, inputs,
 * Reliability, Overridden and the Network Port with its files.
 */
final class DatabaseState {

    /**
     * One stored field: a property, or the slot 1..16 of Priority_Array ({@code slot} 0 otherwise). {@link #CONTENT},
     * {@link #EVENTS}, {@link #RECORDS} and {@link #OBJECT} stand for a File's content, for the event state with its
     * time stamps and acknowledgements, for the records of a log, and for the object's existence.
     */
    record Field(PropertyIdentifier property, int slot) {
    }

    static final Field CONTENT = new Field(PropertyIdentifier.FILE_SIZE, 0);
    static final Field ARCHIVE = new Field(PropertyIdentifier.ARCHIVE, 0);
    static final Field EVENTS = new Field(PropertyIdentifier.EVENT_STATE, 0);
    static final Field RECORDS = new Field(PropertyIdentifier.LOG_BUFFER, 0);
    static final Field OBJECT = new Field(PropertyIdentifier.OBJECT_IDENTIFIER, 0);

    /** How long the records of the Trend Logs wait: each store call writes all the stored records of a log again. */
    static final long TREND_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final ObjectDatabase db;
    /** The changed fields of each object that has some. */
    final Map<ObjectIdentifier, Set<Field>> changed = new HashMap<>();
    /** The network-created objects; TRUE when one took the identifier of a deleted configured object. */
    final Map<ObjectIdentifier, Boolean> created = new HashMap<>();
    /** Configured objects deleted from the network. */
    final Set<ObjectIdentifier> tombstones = new HashSet<>();
    /** The objects the store holds, or may hold. */
    private final Set<ObjectIdentifier> stored = new HashSet<>();
    /** Objects whose live state is not in the store. */
    private final Set<ObjectIdentifier> dirty = new LinkedHashSet<>();
    /** The Trend Logs with records that are not stored yet: they wait for {@link #TREND_INTERVAL_NANOS}. */
    private final Set<ObjectIdentifier> trends = new LinkedHashSet<>();
    /** When the first of {@link #trends} came, on the monotonic clock. */
    private long trendsSince;
    /** The request being committed, if any. */
    StateTransaction pending;

    DatabaseState(ObjectDatabase db) {
        this.db = db;
    }

    /** The largest stored state written or accepted. */
    int maxEntrySize() {
        return db.maxFileSize + StateCodec.ENTRY_OVERHEAD;
    }

    /** Whether {@code field} of {@code o} is stored. */
    boolean persisted(ServedObject o, Field field) {
        if (db.builtIn.contains(o.identifier()) || o instanceof NetworkPortObject) {
            return false;
        }
        PropertyIdentifier p = field.property();
        if (o.added().contains(p)) {
            return field.slot() == 0 && o.added().isWritable(p);
        }
        if (field.equals(EVENTS)) {
            return o.events() != null;
        }
        return switch (o) {
            case PointObject point -> p.equals(PropertyIdentifier.PRIORITY_ARRAY)
                    ? field.slot() > 0 && point.isCommandable()
                    : p.equals(PropertyIdentifier.PRESENT_VALUE)
                    ? point.spec.access() == LocalObject.Access.WRITABLE
                    : p.equals(PropertyIdentifier.OUT_OF_SERVICE) || point.isEventWritable(p);
            case FileObject f -> field.equals(ARCHIVE) || field.equals(CONTENT) && !f.spec.readOnly();
            case TrendLogObject t -> t.isConfiguration(p) || field.equals(RECORDS);
            case EventEnrollmentObject e -> e.isWritable(p);
            case NotificationClassObject c -> NotificationClassObject.isWritable(p);
            case EventLogObject l -> EventLogObject.isConfiguration(p) || field.equals(RECORDS);
            case AlertEnrollmentObject a -> p.equals(PropertyIdentifier.PRESENT_VALUE)
                    || EventStateMachine.isWritable(p);
            case NotificationForwarderObject f -> NotificationForwarderObject.isWritable(p);
            case ScheduleObject s -> ScheduleObject.isWritable(p) && s.properties().contains(p);
            case CalendarObject c -> CalendarObject.isWritable(p);
            case DeviceObject d -> d.isWritable(p);
            default -> false;
        };
    }

    // ---- local changes --------------------------------------------------------------------------------------------

    void localChange(ServedObject o, Field... fields) {
        for (Field field : fields) {
            if (pending != null) {
                pending.touched(o.identifier(), field);
            }
            if (persisted(o, field)) {
                changed.computeIfAbsent(o.identifier(), k -> new LinkedHashSet<>()).add(field);
                dirty.add(o.identifier());
            }
        }
    }

    /** Records a change of the event state of a served object, to be stored later. */
    void eventsChanged(ServedObject o) {
        if (o.events() != null && o.events().takeChanged()) {
            changed.computeIfAbsent(o.identifier(), k -> new LinkedHashSet<>()).add(EVENTS);
            dirty.add(o.identifier());
        }
        if (o instanceof EventEnrollmentObject e && e.takeParametersChanged()) {
            localChange(o, new Field(PropertyIdentifier.EVENT_PARAMETERS, 0));
        }
    }

    /** Has the new records of an Event Log stored later. */
    void recordsChanged(EventLogObject log) {
        if (log.takeRecordsChanged()) {
            changed.computeIfAbsent(log.identifier(), k -> new LinkedHashSet<>()).add(RECORDS);
            dirty.add(log.identifier());
        }
    }

    /** Has the new records of a Trend Log stored later, with those of the other ones. */
    void recordsChanged(TrendLogObject log) {
        if (log.takeRecordsChanged()) {
            if (trends.isEmpty()) {
                trendsSince = db.nanoTime();
            }
            trends.add(log.identifier());
        }
    }

    /** Has the records of the Trend Logs written with the next batch: once their time is over, or {@code now}. */
    void trendsDue(boolean now) {
        if (trends.isEmpty() || !now && db.nanoTime() - trendsSince < TREND_INTERVAL_NANOS) {
            return;
        }
        for (ObjectIdentifier id : trends) {
            if (db.objects.get(id) instanceof TrendLogObject) {
                changed.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(RECORDS);
                dirty.add(id);
            }
        }
        trends.clear();
    }

    /** An object added with the local API: it is configured, whatever the network deleted before. */
    void added(ObjectIdentifier id) {
        if (tombstones.remove(id)) {
            dirty.add(id);
        }
        dirty.add(db.device.identifier()); // the fingerprint of the objects changed
    }

    /** An object removed with the local API: its stored state goes. */
    void removed(ObjectIdentifier id) {
        changed.remove(id);
        created.remove(id);
        boolean beingWritten = false;
        if (pending != null) {
            pending.touched(id, OBJECT);
            beingWritten = pending.includes(id);
        }
        if (beingWritten || stored.contains(id)) {
            dirty.add(id);
        }
        dirty.add(db.device.identifier());
    }

    // ---- writing --------------------------------------------------------------------------------------------------

    boolean hasDirty() {
        return !dirty.isEmpty();
    }

    /** The batch that brings the store up to date with the local changes, or {@code null}; the dirty set is emptied. */
    StateBatch takeDirty(Runnable tooLarge) {
        List<StoredState> saves = new ArrayList<>();
        Set<ObjectIdentifier> removes = new LinkedHashSet<>();
        for (ObjectIdentifier id : dirty) {
            byte[] state = null;
            ServedObject o = db.objects.get(id);
            if (id.equals(db.device.identifier())) {
                state = encodeDevice(db.device.databaseRevision(), fingerprint(null, null), db.device,
                        changed.getOrDefault(id, Set.of()));
            } else if (o != null) {
                Set<Field> fields = changed.getOrDefault(id, Set.of());
                Boolean replaces = created.get(id);
                if (replaces != null || !fields.isEmpty()) {
                    state = encodeObject(o, fields, replaces);
                }
            } else if (tombstones.contains(id)) {
                state = encodeTombstone();
            }
            if (state == null) {
                if (stored.contains(id)) {
                    removes.add(id);
                }
            } else if (state.length > maxEntrySize()) {
                tooLarge.run();
            } else {
                saves.add(new StoredState(id, state));
                stored.add(id); // from now on the store may hold it: a removal during the commit must reach it
            }
        }
        dirty.clear();
        return saves.isEmpty() && removes.isEmpty() ? null : new StateBatch(saves, removes);
    }

    void committed(StateBatch batch) {
        batch.saves().forEach(s -> stored.add(s.object()));
        stored.removeAll(batch.removes());
    }

    /**
     * A commit that failed: the next flush rewrites the live state of its objects, in case the store applied a part of
     * the batch.
     */
    void failed(StateBatch batch) {
        batch.saves().forEach(s -> {
            stored.add(s.object());
            dirty.add(s.object());
        });
        dirty.addAll(batch.removes());
    }

    /** The objects of a batch being committed are up to date once it is. */
    void staged(StateBatch batch) {
        batch.saves().forEach(s -> dirty.remove(s.object()));
        dirty.removeAll(batch.removes());
    }

    byte[] encodeObject(ServedObject o, Set<Field> fields, Boolean replaces) {
        List<BACnetValue> body = new ArrayList<>();
        if (replaces != null) {
            LocalObject spec = ((PointObject) o).spec;
            List<BACnetValue> creation = new ArrayList<>(List.of(BACnetValue.CharacterString.of(spec.name()),
                    new BACnetValue.Unsigned(spec.numberOfStates()), new BACnetValue.Unsigned(spec.units()),
                    new BACnetValue.Real(spec.covIncrement()), new BACnetValue.Bool(replaces)));
            spec.description().ifPresent(d -> creation.add(BACnetValue.CharacterString.of(d)));
            body.add(new BACnetValue.Constructed(StateCodec.CREATION_TAG, creation));
        }
        body.addAll(encodeFields(o, fields));
        return StateCodec.encode(replaces != null ? StateCodec.CREATED : StateCodec.FIELDS, body);
    }

    private List<BACnetValue> encodeFields(ServedObject o, Set<Field> fields) {
        List<BACnetValue> body = new ArrayList<>();
        for (Field field : fields) {
            List<BACnetValue> values = new ArrayList<>(List.of(
                    new BACnetValue.Enumerated(field.property().value()), new BACnetValue.Unsigned(field.slot())));
            if (field.equals(CONTENT) && o instanceof FileObject f) {
                values.add(new BACnetValue.OctetString(f.content()));
                BACnetValue modified = f.read(PropertyIdentifier.MODIFICATION_DATE);
                values.addAll(((BACnetValue.ValueList) modified).values());
            } else if (field.equals(EVENTS)) {
                values.addAll(o.events().stored());
            } else if (field.equals(RECORDS) && o instanceof EventLogObject log) {
                values.addAll(log.storedRecords());
            } else if (field.equals(RECORDS) && o instanceof TrendLogObject log) {
                values.addAll(log.storedRecords());
            } else if (field.slot() > 0) {
                values.add(((PointObject) o).slot(field.slot()));
            } else {
                if (o instanceof NotificationForwarderObject
                        && field.property().equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS)) {
                    values.add(new BACnetValue.Unsigned(epochSecond())); // when the times remaining were read
                }
                values.add(o.read(field.property()));
            }
            body.add(new BACnetValue.Constructed(StateCodec.FIELD_TAG, values));
        }
        return body;
    }

    private long epochSecond() {
        return Math.max(0, db.clock.get().atZone(db.zone()).toEpochSecond());
    }

    static byte[] encodeTombstone() {
        return StateCodec.encode(StateCodec.TOMBSTONE, List.of());
    }

    /** The Device object: its revision, the objects it goes with, and the changed fields of {@code device}. */
    byte[] encodeDevice(long revision, byte[] fingerprint, ServedObject device, Set<Field> fields) {
        List<BACnetValue> body = new ArrayList<>(List.of(new BACnetValue.Unsigned(revision),
                new BACnetValue.OctetString(fingerprint)));
        body.addAll(encodeFields(device, fields));
        return StateCodec.encode(StateCodec.DEVICE, body);
    }

    /**
     * The fingerprint of the identifiers and names of every object, with {@code add} (or {@code null}) added and
     * {@code remove} (or {@code null}) left out.
     */
    byte[] fingerprint(ServedObject add, ObjectIdentifier remove) {
        Map<ObjectIdentifier, String> names = new LinkedHashMap<>();
        names.put(db.device.identifier(), db.device.name());
        db.objects.forEach((id, o) -> names.put(id, o.name()));
        if (add != null) {
            names.put(add.identifier(), add.name());
        }
        names.remove(remove);
        MessageDigest digest = sha256();
        names.keySet().stream().sorted(Comparator.comparingInt(ObjectIdentifier::encoded)).forEach(id -> {
            byte[] name = names.get(id).getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(8).putInt(id.encoded()).putInt(name.length).array());
            digest.update(name);
        });
        return digest.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the runtime", e);
        }
    }

    // ---- loading --------------------------------------------------------------------------------------------------

    /**
     * Applies the loaded states to the configured objects: changed fields, then tombstones, created objects and the
     * Device. Every value passes the checks of the object model and the server's limits; a bad entry is left out. No
     * policy, listener or COV notification runs.
     *
     * @return the number of entries left out
     * @throws UncheckedIOException when the store holds more states than two per possible object
     */
    int restore(List<StoredState> states) {
        if (states.size() > 2L * db.maxObjects + 1) {
            throw new UncheckedIOException(new java.io.IOException("the state store holds " + states.size()
                    + " states, more than the server's object limit allows"));
        }
        DecodeLimits limits = new DecodeLimits(db.config.limits().maxNestingDepth() + 2, maxEntrySize());
        Map<ObjectIdentifier, StateCodec.Entry> entries = new LinkedHashMap<>();
        StateCodec.Entry deviceEntry = null;
        int skipped = 0;
        for (StoredState s : states) {
            ObjectIdentifier id = s.object();
            boolean first = stored.add(id);
            byte[] octets = s.state();
            if (!first || octets.length > maxEntrySize() || db.builtIn.contains(id)) {
                skipped++;
                continue;
            }
            try {
                StateCodec.Entry e = StateCodec.decode(octets, limits);
                if (id.equals(db.device.identifier()) != (e.kind() == StateCodec.DEVICE)) {
                    skipped++;
                } else if (e.kind() == StateCodec.DEVICE) {
                    deviceEntry = e;
                } else {
                    entries.put(id, e);
                }
            } catch (DecodeException | RuntimeException e) {
                skipped++;
            }
        }
        for (int kind : new int[] {StateCodec.FIELDS, StateCodec.TOMBSTONE, StateCodec.CREATED}) {
            for (Map.Entry<ObjectIdentifier, StateCodec.Entry> e : entries.entrySet()) {
                if (e.getValue().kind() == kind && !restore(e.getKey(), e.getValue())) {
                    skipped++;
                }
            }
        }
        if (!restoreDevice(deviceEntry)) {
            skipped++;
        }
        for (ServedObject o : db.objects.values()) {
            if (o instanceof TrendLogObject log) {
                recordsChanged(log); // those that the application gave before the start
            }
        }
        return skipped;
    }

    private boolean restore(ObjectIdentifier id, StateCodec.Entry e) {
        try {
            if (e.kind() == StateCodec.TOMBSTONE) {
                delete(id);
                tombstones.add(id);
                return true;
            }
            if (e.kind() == StateCodec.CREATED) {
                return restoreCreated(id, e.body());
            }
            ServedObject live = db.objects.get(id);
            if (live == null) {
                return false; // no longer configured
            }
            ServedObject copy = live.copy();
            Set<Field> fields = apply(copy, e.body());
            if (copy.events() != null && !fields.contains(EVENTS)) {
                copy.events().inherit(live.events()); // found before the start: the recipients are not told yet
            }
            db.objects.put(id, copy);
            changed.put(id, fields);
            return true;
        } catch (DecodeException | PropertyException | RuntimeException ex) {
            return false;
        }
    }

    private void delete(ObjectIdentifier id) {
        ServedObject removed = db.objects.remove(id);
        if (removed != null) {
            db.names.remove(removed.name());
            db.device.incrementDatabaseRevision();
        }
    }

    private boolean restoreCreated(ObjectIdentifier id, List<BACnetValue> body)
            throws DecodeException, PropertyException {
        BACnetValue.Constructed creation = StateCodec.element(body, 0, BACnetValue.Constructed.class);
        List<BACnetValue> data = creation.values();
        String name = StateCodec.element(data, 0, BACnetValue.CharacterString.class).text();
        long states = StateCodec.element(data, 1, BACnetValue.Unsigned.class).value();
        long units = StateCodec.element(data, 2, BACnetValue.Unsigned.class).value();
        float increment = StateCodec.element(data, 3, BACnetValue.Real.class).value();
        boolean replaces = StateCodec.element(data, 4, BACnetValue.Bool.class).value();
        boolean taken = db.objects.containsKey(id);
        ServedObject old = db.objects.get(id);
        ObjectIdentifier named = name == null ? null : db.names.get(name);
        if (creation.tagNumber() != StateCodec.CREATION_TAG || !DatabaseCreation.CREATABLE.contains(id.type())
                || id.instance() == ObjectIdentifier.WILDCARD_INSTANCE || name == null || name.isEmpty()
                || name.length() > LocalObject.MAX_TEXT || states < 0 || states > LocalObject.MAX_STATES
                || units > 0xFFFF || taken && !replaces || named != null && !(taken && named.equals(id))
                || !taken && db.objects.size() >= db.maxObjects) {
            return false;
        }
        LocalObject.Builder b = DatabaseCreation.builder(id.type(), id.instance(), name, (int) Math.max(1, states));
        if (id.type().equals(com.monindo.protocol.bacnet.ObjectType.ANALOG_VALUE)) {
            b.units((int) units).covIncrement(increment);
        }
        if (data.size() > 5) {
            String description = StateCodec.element(data, 5, BACnetValue.CharacterString.class).text();
            if (description == null || description.length() > LocalObject.MAX_TEXT) {
                return false;
            }
            b.description(description);
        }
        PointObject o = new PointObject(b.build());
        Set<Field> fields = apply(o, body.subList(1, body.size()));
        if (old != null) {
            delete(id);
        }
        db.creation().insert(o);
        created.put(id, replaces);
        changed.put(id, fields);
        return true;
    }

    /** The stored value of one field. */
    private record Restored(Field field, List<BACnetValue> values) {

        BACnetValue value() {
            return values.size() == 1 ? values.get(0) : new BACnetValue.ValueList(values);
        }
    }

    private Set<Field> apply(ServedObject o, List<BACnetValue> body) throws DecodeException, PropertyException {
        List<Restored> fields = new ArrayList<>();
        for (int i = 0; i < body.size(); i++) {
            BACnetValue.Constructed group = StateCodec.element(body, i, BACnetValue.Constructed.class);
            List<BACnetValue> v = group.values();
            long property = StateCodec.element(v, 0, BACnetValue.Enumerated.class).value();
            long slot = StateCodec.element(v, 1, BACnetValue.Unsigned.class).value();
            if (group.tagNumber() != StateCodec.FIELD_TAG || slot < 0 || slot > 16) {
                throw StateCodec.invalid("unexpected field");
            }
            Field field = new Field(PropertyIdentifier.of(property), (int) slot);
            if (field.equals(EVENTS) && o.events() == null) {
                continue; // the application took the event reporting away: the other fields still count
            }
            if (!persisted(o, field) || slot != 0 && !field.property().equals(PropertyIdentifier.PRIORITY_ARRAY)) {
                throw StateCodec.invalid("a field that is not stored");
            }
            fields.add(new Restored(field, v.subList(2, v.size())));
        }
        if (o.events() != null) {
            o.events().loading(true); // a stored value is not a new one
        }
        // A limit may only be valid once the other one is in place: what is refused is tried once more at the end.
        List<Restored> refused = new ArrayList<>();
        for (Restored r : fields) {
            if (r.field().equals(EVENTS) || r.field().equals(RECORDS)) {
                continue;
            }
            try {
                apply(o, r);
            } catch (PropertyException e) {
                refused.add(r);
            }
        }
        for (Restored r : refused) {
            apply(o, r);
        }
        for (Restored r : fields) {
            if (r.field().equals(EVENTS)) { // last: no other field changes it
                o.events().restore(r.values(), db.waitsForValue(o));
            } else if (r.field().equals(RECORDS) && o instanceof EventLogObject log) { // after Buffer_Size and Enable
                log.restoreRecords(r.values(), db.clock.get());
            } else if (r.field().equals(RECORDS) && o instanceof TrendLogObject log) {
                log.restoreRecords(r.values(), db.clock.get());
            }
        }
        if (o.events() != null) {
            o.events().loading(false);
        }
        Set<Field> applied = new LinkedHashSet<>();
        fields.forEach(r -> applied.add(r.field()));
        return applied;
    }

    private void apply(ServedObject o, Restored r) throws DecodeException, PropertyException {
        PropertyIdentifier p = r.field().property();
        LocalDateTime now = db.clock.get();
        PropertyReference ref = PropertyReference.of(p);
        if (r.field().equals(CONTENT) && o instanceof FileObject f) {
            byte[] content = StateCodec.element(r.values(), 0, BACnetValue.OctetString.class).octets();
            LocalDateTime modified = ServerValues.localDateTime(
                    StateCodec.element(r.values(), 1, BACnetValue.Date.class),
                    StateCodec.element(r.values(), 2, BACnetValue.Time.class));
            if (content.length > f.maxSize() || modified == null) {
                throw PropertyException.valueOutOfRange();
            }
            f.restore(content, modified);
        } else if (r.field().slot() > 0) {
            db.apply(o, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), r.value(), r.field().slot(), now);
        } else if (o instanceof TrendLogObject t && !t.added().contains(p)) {
            t.restore(p, r.value());
        } else if (o instanceof EventLogObject l && !l.added().contains(p)) {
            l.restore(p, r.value());
        } else if (o instanceof ScheduleObject s && !s.added().contains(p)) {
            s.restore(p, r.value(), now);
        } else if (o instanceof AlertEnrollmentObject a && p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            a.restore(r.value());
        } else if (o instanceof NotificationForwarderObject f && p.equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS)) {
            long read = StateCodec.element(r.values(), 0, BACnetValue.Unsigned.class).value();
            f.write(ref, new BACnetValue.ValueList(r.values().subList(1, r.values().size())));
            f.subscribers().elapsed(Math.max(0, epochSecond() - read));
        } else {
            db.apply(o, ref, r.value(), -1, now);
        }
    }

    /** The stored fields of the Device object. One that is refused is left out, and the others still count. */
    private boolean restoreFields(List<BACnetValue> fields) {
        DeviceObject copy = (DeviceObject) db.device.copy();
        Set<Field> applied = new LinkedHashSet<>();
        boolean all = true;
        for (BACnetValue field : fields) {
            try {
                applied.addAll(apply(copy, List.of(field)));
            } catch (DecodeException | PropertyException | RuntimeException e) {
                all = false;
            }
        }
        db.device.restore(copy);
        if (!applied.isEmpty()) {
            changed.put(db.device.identifier(), applied);
        }
        if (!all) {
            dirty.add(db.device.identifier()); // written again without what was left out
        }
        return all;
    }

    /** The stored Database_Revision, one more when the objects are not the ones it was stored with. */
    private boolean restoreDevice(StateCodec.Entry e) {
        ObjectIdentifier device = db.device.identifier();
        if (e != null) {
            try {
                long revision = StateCodec.element(e.body(), 0, BACnetValue.Unsigned.class).value();
                byte[] fingerprint = StateCodec.element(e.body(), 1, BACnetValue.OctetString.class).octets();
                boolean same = MessageDigest.isEqual(fingerprint, fingerprint(null, null));
                db.device.restoreDatabaseRevision(same ? revision : revision + 1);
                if (!same) {
                    dirty.add(device);
                }
                return restoreFields(e.body().subList(2, e.body().size()));
            } catch (DecodeException ex) {
                dirty.add(device);
                return false;
            }
        }
        dirty.add(device);
        return true;
    }
}
