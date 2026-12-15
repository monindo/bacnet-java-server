package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;

/**
 * The Trend Log objects of an {@link ObjectDatabase}: sampling, records and ReadRange.
 */
final class DatabaseLogs {

    private final ObjectDatabase db;

    DatabaseLogs(ObjectDatabase db) {
        this.db = db;
    }

    /** The datums a Trend Log record may hold (BACnetLogRecord log-datum choices, by context tag). */
    private static final Set<Class<?>> LOG_DATUMS = Set.of(BACnetValue.Bool.class, BACnetValue.Real.class,
            BACnetValue.Enumerated.class, BACnetValue.Unsigned.class, BACnetValue.Signed.class,
            BACnetValue.BitString.class, BACnetValue.Null.class);

    void write(TrendLogObject t, PropertyReference ref, BACnetValue value, LocalDateTime now)
            throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!t.isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        t.write(p, value, now);
        if (p.equals(PropertyIdentifier.TRIGGER) && ((BACnetValue.Bool) value).value() && t.sampleAllowed(now)) {
            sample(t, now);
        }
    }

    /**
     * One sample of a Trend Log's Log_DeviceObjectProperty into its buffer: the value and the logged object's status
     * flags, or a failure record (unknown object or property, a value a log cannot hold). Lock held.
     */
    void sample(TrendLogObject t, LocalDateTime now) {
        ObjectIdentifier source = t.spec.logObject().orElseThrow();
        PropertyIdentifier property = t.spec.logProperty().orElseThrow();
        try {
            ServedObject so = db.find(source);
            BACnetValue v = ObjectDatabase.readLocked(so, PropertyReference.of(property));
            if (!LOG_DATUMS.contains(v.getClass())) {
                throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE);
            }
            BACnetValue.BitString flags = so.properties().contains(PropertyIdentifier.STATUS_FLAGS)
                    && so.read(PropertyIdentifier.STATUS_FLAGS) instanceof BACnetValue.BitString bits ? bits : null;
            t.add(now, v, flags);
        } catch (PropertyException e) {
            t.addFailure(now, e.error().errorClass(), e.error().errorCode());
        }
    }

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
            throw new IllegalArgumentException("a log record holds a boolean, real, enumerated, unsigned, signed, "
                    + "bit string or null value");
        }
        ServerValues.date(time); // year range checked before anything changes
        return db.locked(() -> {
            ServedObject o = db.objects.get(Objects.requireNonNull(id, "trendLog"));
            if (!(o instanceof TrendLogObject t)) {
                throw new IllegalArgumentException(id + " is not a Trend Log object of this server");
            }
            return t.add(time, datum, flags);
        });
    }

    /**
     * The records a ReadRange selects. Only a Trend Log's Log_Buffer is a list this server serves.
     *
     * @throws PropertyException unknown object or property; services / property-is-not-a-list for any other
     *                           property; property / property-is-not-an-array with an array index
     */
    TrendLogObject.Selection readRange(ObjectIdentifier id, PropertyReference ref, RangeSpec range)
            throws PropertyException {
        return db.locked(() -> {
            ServedObject o = db.find(id);
            PropertyIdentifier p = ref.property();
            if (!o.properties().contains(p)) {
                throw PropertyException.unknownProperty();
            }
            if (!(o instanceof TrendLogObject t) || !p.equals(PropertyIdentifier.LOG_BUFFER)) {
                throw new PropertyException(ErrorClass.SERVICES, ErrorCode.PROPERTY_IS_NOT_A_LIST);
            }
            if (ref.arrayIndex().isPresent()) {
                throw PropertyException.notAnArray();
            }
            return t.select(range);
        });
    }
}
