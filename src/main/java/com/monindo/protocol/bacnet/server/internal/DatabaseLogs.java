package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The Trend Log, Trend Log Multiple and Event Log objects of an {@link ObjectDatabase}: sampling, records and ReadRange.
 * It reads the properties of this server, and gives the ones on other devices to the {@link LogReader}.
 */
final class DatabaseLogs {

    /** A sample that waits for the members on other devices: the entries that are {@code null}. */
    record Waiting(ObjectIdentifier log, TrendLogObject.Sample sample) {
    }

    /** A value that a log can hold, and the Status_Flags of its object, or {@code null}. */
    private record Reading(BACnetValue value, BACnetValue.BitString flags) {
    }

    private final ObjectDatabase db;
    /** The Trend Logs that record the changes. */
    private final Set<ObjectIdentifier> changes = new LinkedHashSet<>();
    /** Whether changes are recorded at once: before the start, the stored state can still come. */
    private boolean started;

    DatabaseLogs(ObjectDatabase db) {
        this.db = db;
    }

    /** The datums a Trend Log record may hold (BACnetLogRecord log-datum choices, by context tag). */
    private static final Set<Class<?>> LOG_DATUMS = Set.of(BACnetValue.Bool.class, BACnetValue.Real.class,
            BACnetValue.Enumerated.class, BACnetValue.Unsigned.class, BACnetValue.Signed.class,
            BACnetValue.BitString.class, BACnetValue.Null.class);

    private static final String LOG_DATUM_TEXT =
            "a log record holds a boolean, real, enumerated, unsigned, signed, bit string or null value";

    /** Whether a Trend Log record may hold {@code value}. */
    static boolean isLogDatum(BACnetValue value) {
        return LOG_DATUMS.contains(value.getClass());
    }

    void write(TrendLogObject t, PropertyReference ref, BACnetValue value, LocalDateTime now)
            throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!t.isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent() && !t.isArray(p)) {
            throw PropertyException.notAnArray();
        }
        if (p.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY)) {
            t.writeMembers(ref, value, now);
            return;
        }
        t.write(p, value, now);
        if (p.equals(PropertyIdentifier.TRIGGER) && ((BACnetValue.Bool) value).value() && t.sampleAllowed(now)) {
            sample(t, now);
        }
    }

    void write(EventLogObject e, PropertyReference ref, BACnetValue value, LocalDateTime now)
            throws PropertyException {
        if (!EventLogObject.isWritable(ref.property())) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        e.write(ref.property(), value, now);
    }

    /** Lock held. */
    void added(ObjectIdentifier log) {
        changes.add(log);
    }

    /** Lock held. */
    void removed(ObjectIdentifier object) {
        changes.remove(object);
    }

    /** The server runs: a change is recorded at once, not only at the next tick. */
    void start() {
        db.locked(() -> started = true);
    }

    // ---- samples ------------------------------------------------------------------------------------------------

    /**
     * One sample of the logged properties into the buffer: the values, and an error for each one that cannot be read. A
     * member on another device makes the sample wait: {@link #waiting} gives it. Lock held.
     *
     * @return {@code true} when the log changed, or waits
     */
    boolean sample(TrendLogObject t, LocalDateTime now) {
        List<DeviceObjectPropertyReference> members = t.members();
        if (members.isEmpty()) {
            return false;
        }
        List<BACnetValue> entries = new ArrayList<>(members.size());
        Reading reading = null;
        boolean waits = false;
        for (DeviceObjectPropertyReference member : members) {
            if (ScheduleObject.isUnset(member)) {
                entries.add(TrendLogObject.error(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
                continue;
            }
            if (t.isRemote(member)) {
                entries.add(null);
                waits = true;
                continue;
            }
            try {
                reading = read(member);
                entries.add(reading.value());
            } catch (PropertyException e) {
                entries.add(TrendLogObject.error(e.error().errorClass(), e.error().errorCode()));
            }
        }
        if (waits) {
            if (db.objects.get(t.identifier()) == t) { // the private copy of a request reads nothing
                t.begin(now, entries);
            }
            return true;
        }
        return add(t, now, entries, reading == null ? null : reading.flags());
    }

    /** Adds the record of a complete sample. Lock held. */
    private static boolean add(TrendLogObject t, LocalDateTime time, List<BACnetValue> entries,
                               BACnetValue.BitString flags) {
        if (t.isMultiple()) {
            return t.addMembers(time, entries);
        }
        BACnetValue entry = entries.get(0);
        if (entry instanceof BACnetValue.Constructed error) {
            return t.addFailure(time, ErrorClass.of(((BACnetValue.Enumerated) error.values().get(0)).value()),
                    ErrorCode.of(((BACnetValue.Enumerated) error.values().get(1)).value()));
        }
        return t.add(time, entry, flags);
    }

    /** Reads a property of this server for a log. Lock held. */
    private Reading read(DeviceObjectPropertyReference member) throws PropertyException {
        ServedObject so = db.find(member.objectIdentifier());
        PropertyIdentifier p = member.propertyIdentifier();
        BACnetValue v = ObjectDatabase.readLocked(so, member.propertyArrayIndex()
                .map(i -> PropertyReference.of(p, i)).orElseGet(() -> PropertyReference.of(p)));
        if (!isLogDatum(v)) {
            throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE);
        }
        return new Reading(v, so.properties().contains(PropertyIdentifier.STATUS_FLAGS)
                && so.read(PropertyIdentifier.STATUS_FLAGS) instanceof BACnetValue.BitString bits ? bits : null);
    }

    /**
     * Records the logged property of a change-of-value log if it changed since the last record. Lock held.
     *
     * @return {@code true} when a record was added
     */
    boolean sampleChange(TrendLogObject t, LocalDateTime now) {
        if (!t.sampleAllowed(now)) {
            return false;
        }
        DeviceObjectPropertyReference member = t.members().get(0);
        try {
            Reading r = read(member);
            float increment = db.objects.get(member.objectIdentifier()) instanceof PointObject o && o.spec.isAnalog()
                    ? o.spec.covIncrement() : 0f;
            if (!t.isChange(r.value(), r.flags(), increment)) {
                return false;
            }
            t.logged(r.value(), r.flags());
            return t.add(now, r.value(), r.flags());
        } catch (PropertyException e) {
            t.logged(null, null);
            return t.addFailure(now, e.error().errorClass(), e.error().errorCode());
        }
    }

    /**
     * An object changed, or went: the logs that record its changes do so. Called without a lock.
     *
     * @return the logs that have a new record
     */
    List<ObjectIdentifier> objectChanged(ObjectIdentifier object) {
        return db.locked(() -> {
            if (!started || changes.isEmpty()) {
                return List.of();
            }
            List<ObjectIdentifier> out = new ArrayList<>();
            LocalDateTime now = db.clock.get();
            for (ObjectIdentifier id : changes) {
                if (db.objects.get(id) instanceof TrendLogObject t && t.isCov()
                        && db.resolve(t.members().get(0).objectIdentifier()).equals(object) && sampleChange(t, now)) {
                    db.recordsChanged(t);
                    out.add(id);
                }
            }
            return out;
        });
    }

    // ---- members on other devices -------------------------------------------------------------------------------

    /** The sample of a log that waits for other devices, or {@code null}. */
    Waiting waiting(ObjectIdentifier log) {
        return db.locked(() -> db.objects.get(log) instanceof TrendLogObject t && t.sampling() != null
                ? new Waiting(log, t.sampling()) : null);
    }

    /**
     * Ends a sample. A log that waits for another one now, or whose members changed, gets no record. Called without a
     * lock.
     *
     * @param entries one entry for each member, in their order: a value, or what {@link TrendLogObject#error} makes
     */
    void finish(Waiting waiting, List<BACnetValue> entries) {
        boolean ended = db.locked(() -> {
            if (!(db.objects.get(waiting.log()) instanceof TrendLogObject t) || !t.finish(waiting.sample())) {
                return false;
            }
            add(t, t.timeOf(waiting.sample(), db.clock.get()), entries, null);
            db.recordsChanged(t);
            return true;
        });
        if (ended) {
            db.listener.changed(waiting.log());
        }
    }

    // ---- records of the application -----------------------------------------------------------------------------

    /**
     * Adds a record to a Trend Log (local API).
     *
     * @return {@code false} when a full log with Stop_When_Full refused it
     */
    boolean logRecord(ObjectIdentifier id, LocalDateTime time, BACnetValue datum) {
        return logRecord(id, time, datum, null);
    }

    /** As {@link #logRecord(ObjectIdentifier, LocalDateTime, BACnetValue)}, with the status flags of the source. */
    boolean logRecord(ObjectIdentifier id, LocalDateTime time, BACnetValue datum, BACnetValue.BitString flags) {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(datum, "value");
        if (!LOG_DATUMS.contains(datum.getClass())) {
            throw new IllegalArgumentException(LOG_DATUM_TEXT);
        }
        ServerValues.date(time); // year range checked before anything changes
        return db.locked(() -> {
            ServedObject o = db.objects.get(Objects.requireNonNull(id, "trendLog"));
            if (!(o instanceof TrendLogObject t) || t.isMultiple()) {
                throw new IllegalArgumentException(id + " is not a Trend Log object of this server");
            }
            boolean added = t.add(time, datum, flags);
            db.recordsChanged(t);
            return added;
        });
    }

    /** Adds a record with one value for each member to a Trend Log Multiple (local API). */
    boolean logRecord(ObjectIdentifier id, LocalDateTime time, List<BACnetValue> values) {
        Objects.requireNonNull(time, "time");
        List<BACnetValue> entries = List.copyOf(values);
        if (!entries.stream().allMatch(DatabaseLogs::isLogDatum)) {
            throw new IllegalArgumentException(LOG_DATUM_TEXT);
        }
        ServerValues.date(time); // year range checked before anything changes
        return db.locked(() -> {
            ServedObject o = db.objects.get(Objects.requireNonNull(id, "trendLogMultiple"));
            if (!(o instanceof TrendLogObject t) || !t.isMultiple()) {
                throw new IllegalArgumentException(id + " is not a Trend Log Multiple object of this server");
            }
            if (entries.size() != t.members().size()) {
                throw new IllegalArgumentException(id + " has " + t.members().size() + " members, not "
                        + entries.size());
            }
            boolean added = t.addMembers(time, entries);
            db.recordsChanged(t);
            return added;
        });
    }

    /**
     * The records a ReadRange selects. The Log_Buffer of a log object is the only list that it reads.
     *
     * @throws PropertyException unknown object or property; services / property-is-not-a-list for any other
     *                           property; property / property-is-not-an-array with an array index
     */
    RecordBuffer.Selection<? extends RecordBuffer.Entry> readRange(ObjectIdentifier id, PropertyReference ref, RangeSpec range)
            throws PropertyException {
        return db.locked(() -> {
            ServedObject o = db.find(id);
            PropertyIdentifier p = ref.property();
            if (!o.properties().contains(p)) {
                throw PropertyException.unknownProperty();
            }
            if (!(o instanceof TrendLogObject || o instanceof EventLogObject)
                    || !p.equals(PropertyIdentifier.LOG_BUFFER)) {
                throw new PropertyException(ErrorClass.SERVICES, ErrorCode.PROPERTY_IS_NOT_A_LIST);
            }
            if (ref.arrayIndex().isPresent()) {
                throw PropertyException.notAnArray();
            }
            return o instanceof EventLogObject e ? e.select(range) : ((TrendLogObject) o).select(range);
        });
    }
}
