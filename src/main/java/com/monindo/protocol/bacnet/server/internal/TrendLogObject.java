package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A Trend Log object: a circular buffer of at most Buffer_Size records, each with a sequence number
 * (Total_Record_Count when it was added: 1..4294967295, wrapping to 1). Its model is a subset of the
 * standard one: Object_Identifier, Object_Name, Object_Type,
 * Property_List, Status_Flags, Event_State, Enable, Stop_When_Full, Buffer_Size, Log_Buffer, Record_Count,
 * Total_Record_Count, Logging_Type and an optional Description. A log built with a Log_DeviceObjectProperty also has
 * Start_Time and Stop_Time, and either Log_Interval, Align_Intervals and Interval_Offset (polled: the
 * {@link ObjectDatabase} samples the property once per interval on its one-second tick) or Trigger (triggered: a
 * write of TRUE samples it once). Records arrive from the application, from polling or from Trigger.
 *
 * <p>Writable by the network (the write policy decides first): Enable, Stop_When_Full, Buffer_Size (purges the
 * buffer), Record_Count (only 0, which purges it), Log_Interval, Start_Time, Stop_Time and Trigger. Disabling the log
 * and purging it add a log-status record. Log_Buffer is read with ReadRange only. Not thread-safe: the
 * {@link ObjectDatabase} lock guards every access.
 */
final class TrendLogObject implements ServedObject {

    /** BACnetLoggingType polled and triggered. */
    static final int LOGGING_TYPE_POLLED = 0;
    static final int LOGGING_TYPE_TRIGGERED = 2;
    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;
    private static final long CENTISECOND_NANOS = 10_000_000L;
    private static final long MAX_INTERVAL_CS = 8_640_000L;
    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION,
            PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY, PropertyIdentifier.START_TIME, PropertyIdentifier.STOP_TIME,
            PropertyIdentifier.ALIGN_INTERVALS, PropertyIdentifier.INTERVAL_OFFSET);

    /** What a log record holds: a sampled or logged value, a log-status bit string or a failure to sample. */
    enum Kind { DATA, STATUS, FAILURE }

    /**
     * One record of Log_Buffer. {@code datum} is the value (DATA) or the BACnetLogStatus bit string (STATUS, bits
     * log-disabled, buffer-purged, log-interrupted); {@code statusFlags} is the optional status of the logged object;
     * {@code error} is set for a FAILURE.
     */
    record LogRecord(long sequence, LocalDateTime time, Kind kind, BACnetValue datum,
                     BACnetValue.BitString statusFlags, ErrorClass errorClass, ErrorCode errorCode) {
    }

    /** The records a ReadRange selects, oldest first, and their position in the buffer. */
    record Selection(List<LogRecord> records, int firstIndex, int bufferCount, boolean withSequenceNumber,
                     boolean backwards) {
    }

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final ArrayDeque<LogRecord> buffer;
    private final long minIntervalCs;
    private final int maxBufferSize;
    private long totalRecordCount;
    private boolean enable = true;
    private boolean stopWhenFull;
    private int bufferSize;
    private long intervalCs;
    private LocalDateTime startTime;
    private LocalDateTime stopTime;
    private LocalDateTime lastPoll;
    private Long lastSlot;
    private boolean lastSampleFailed;

    TrendLogObject(LocalObject spec) {
        this(spec, 100, 1_000_000);
    }

    /**
     * {@code minIntervalCs}: the shortest Log_Interval a write may set, in hundredths of a second;
     * {@code maxBufferSize}: the largest Buffer_Size a write may set.
     */
    TrendLogObject(LocalObject spec, long minIntervalCs, int maxBufferSize) {
        this.spec = spec;
        this.minIntervalCs = minIntervalCs;
        this.maxBufferSize = maxBufferSize;
        this.bufferSize = spec.bufferSize();
        this.stopWhenFull = spec.stopWhenFull();
        this.intervalCs = spec.logInterval().map(d -> d.toMillis() / 10).orElse(0L);
        this.startTime = spec.startTime().orElse(null);
        this.stopTime = spec.stopTime().orElse(null);
        this.buffer = new ArrayDeque<>(Math.min(bufferSize, 1_024));
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.EVENT_STATE, PropertyIdentifier.ENABLE,
                PropertyIdentifier.STOP_WHEN_FULL, PropertyIdentifier.BUFFER_SIZE, PropertyIdentifier.LOG_BUFFER,
                PropertyIdentifier.RECORD_COUNT, PropertyIdentifier.TOTAL_RECORD_COUNT,
                PropertyIdentifier.LOGGING_TYPE));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        if (isSampling()) {
            p.add(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY);
            p.add(PropertyIdentifier.START_TIME);
            p.add(PropertyIdentifier.STOP_TIME);
            if (isPolled()) {
                p.add(PropertyIdentifier.LOG_INTERVAL);
                p.add(PropertyIdentifier.ALIGN_INTERVALS);
                p.add(PropertyIdentifier.INTERVAL_OFFSET);
            } else {
                p.add(PropertyIdentifier.TRIGGER);
            }
        }
        this.added = new AddedProperties(spec.addedProperties());
        this.properties = added.after(p);
    }

    private TrendLogObject(TrendLogObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.buffer = new ArrayDeque<>(o.buffer);
        this.minIntervalCs = o.minIntervalCs;
        this.maxBufferSize = o.maxBufferSize;
        this.totalRecordCount = o.totalRecordCount;
        this.enable = o.enable;
        this.stopWhenFull = o.stopWhenFull;
        this.bufferSize = o.bufferSize;
        this.intervalCs = o.intervalCs;
        this.startTime = o.startTime;
        this.stopTime = o.stopTime;
        this.lastPoll = o.lastPoll;
        this.lastSlot = o.lastSlot;
        this.lastSampleFailed = o.lastSampleFailed;
    }

    @Override
    public ServedObject copy() {
        return new TrendLogObject(this);
    }

    /**
     * Puts back a stored configuration property: the checks of {@link #write}, without its records (a restart is not a
     * disable or a purge).
     */
    void restore(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (p.equals(PropertyIdentifier.ENABLE)) {
            enable = bool(value);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            bufferSize = bufferSize(value);
            while (buffer.size() > bufferSize) {
                buffer.removeFirst();
            }
        } else {
            write(p, value, null); // the other stored properties add no record and need no time
        }
    }

    private int bufferSize(BACnetValue value) throws PropertyException {
        long n = unsigned(value);
        if (n < 1 || n > maxBufferSize) {
            throw PropertyException.valueOutOfRange();
        }
        return (int) n;
    }

    @Override
    public ObjectIdentifier identifier() {
        return spec.identifier();
    }

    @Override
    public String name() {
        return spec.name();
    }

    @Override
    public AddedProperties added() {
        return added;
    }

    @Override
    public List<PropertyIdentifier> properties() {
        return properties;
    }

    @Override
    public boolean isOptional(PropertyIdentifier property) {
        return added.contains(property) || OPTIONAL.contains(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return added.isArray(property) || property.equals(PropertyIdentifier.PROPERTY_LIST);
    }

    @Override
    public boolean readable(PropertyIdentifier property) {
        return !property.equals(PropertyIdentifier.LOG_BUFFER);
    }

    /** The log has a Log_DeviceObjectProperty: polled or triggered by the server. */
    boolean isSampling() {
        return spec.logObject().isPresent();
    }

    /** The log has a Log_Interval: the server polls it. */
    boolean isPolled() {
        return isSampling() && spec.logInterval().isPresent();
    }

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        if (added.contains(p)) {
            return added.value(p);
        }
        if (p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)) {
            return new BACnetValue.ObjectId(spec.identifier());
        } else if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
            return BACnetValue.CharacterString.of(spec.name());
        } else if (p.equals(PropertyIdentifier.OBJECT_TYPE)) {
            return new BACnetValue.Enumerated(spec.type().value());
        } else if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties);
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(false, false, false, false);
        } else if (p.equals(PropertyIdentifier.EVENT_STATE)) {
            return new BACnetValue.Enumerated(0);
        } else if (p.equals(PropertyIdentifier.ENABLE)) {
            return new BACnetValue.Bool(enable);
        } else if (p.equals(PropertyIdentifier.STOP_WHEN_FULL)) {
            return new BACnetValue.Bool(stopWhenFull);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            return new BACnetValue.Unsigned(bufferSize);
        } else if (p.equals(PropertyIdentifier.RECORD_COUNT)) {
            return new BACnetValue.Unsigned(buffer.size());
        } else if (p.equals(PropertyIdentifier.TOTAL_RECORD_COUNT)) {
            return new BACnetValue.Unsigned(totalRecordCount);
        } else if (p.equals(PropertyIdentifier.LOGGING_TYPE)) {
            return new BACnetValue.Enumerated(isPolled() ? LOGGING_TYPE_POLLED : LOGGING_TYPE_TRIGGERED);
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(spec.description().orElseThrow());
        } else if (p.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY)) {
            // no array index and no device: a local object
            return DeviceObjectPropertyReference.TYPE.encode(new DeviceObjectPropertyReference(
                    spec.logObject().orElseThrow(), spec.logProperty().orElseThrow(),
                    Optional.empty(), Optional.empty()));
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            return ServerValues.optionalDateTime(startTime);
        } else if (p.equals(PropertyIdentifier.STOP_TIME)) {
            return ServerValues.optionalDateTime(stopTime);
        } else if (p.equals(PropertyIdentifier.LOG_INTERVAL)) {
            return new BACnetValue.Unsigned(intervalCs);
        } else if (p.equals(PropertyIdentifier.ALIGN_INTERVALS)) {
            return new BACnetValue.Bool(spec.alignIntervals());
        } else if (p.equals(PropertyIdentifier.INTERVAL_OFFSET)) {
            return new BACnetValue.Unsigned(spec.intervalOffset().toMillis() / 10);
        } else if (p.equals(PropertyIdentifier.TRIGGER)) {
            return new BACnetValue.Bool(false); // a write of TRUE samples at once: it never stays set
        }
        throw new IllegalStateException("property not readable: " + p);
    }

    int recordCount() {
        return buffer.size();
    }

    long totalRecordCount() {
        return totalRecordCount;
    }

    /** Whether the network can write {@code p} (the object has it and it is one of the writable ones). */
    boolean isWritable(PropertyIdentifier p) {
        return properties.contains(p) && (p.equals(PropertyIdentifier.ENABLE)
                || p.equals(PropertyIdentifier.STOP_WHEN_FULL) || p.equals(PropertyIdentifier.BUFFER_SIZE)
                || p.equals(PropertyIdentifier.RECORD_COUNT) || p.equals(PropertyIdentifier.LOG_INTERVAL)
                || p.equals(PropertyIdentifier.START_TIME) || p.equals(PropertyIdentifier.STOP_TIME)
                || p.equals(PropertyIdentifier.TRIGGER));
    }

    /**
     * Writes a property listed by {@link #isWritable}. TRIGGER is not handled here: it needs the sampled value (see
     * {@link ObjectDatabase}); this method only checks its datatype.
     *
     * @throws PropertyException property / invalid-data-type, property / value-out-of-range
     */
    void write(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (p.equals(PropertyIdentifier.ENABLE)) {
            boolean on = bool(value);
            if (enable && !on) {
                append(Kind.STATUS, now, new BACnetValue.BitString(true, false, false), null, null, null); // log-disabled
            }
            if (!enable && on) {
                lastPoll = null;
                lastSlot = null;
            }
            enable = on;
        } else if (p.equals(PropertyIdentifier.STOP_WHEN_FULL)) {
            stopWhenFull = bool(value);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            bufferSize = bufferSize(value);
            purge(now);
        } else if (p.equals(PropertyIdentifier.RECORD_COUNT)) {
            if (unsigned(value) != 0) {
                throw PropertyException.valueOutOfRange(); // only 0 is accepted: it purges the buffer
            }
            purge(now);
        } else if (p.equals(PropertyIdentifier.LOG_INTERVAL)) {
            long cs = unsigned(value);
            if (cs < minIntervalCs || cs > MAX_INTERVAL_CS) {
                throw PropertyException.valueOutOfRange();
            }
            intervalCs = cs;
            lastPoll = null;
            lastSlot = null;
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            startTime = window(value);
        } else if (p.equals(PropertyIdentifier.STOP_TIME)) {
            stopTime = window(value);
        } else if (p.equals(PropertyIdentifier.TRIGGER)) {
            bool(value);
        }
    }

    private static boolean bool(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.Bool b)) {
            throw PropertyException.invalidDatatype();
        }
        return b.value();
    }

    private static long unsigned(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.Unsigned u)) {
            throw PropertyException.invalidDatatype();
        }
        return u.value();
    }

    /** A BACnetDateTime: Date and Time; every field unspecified means no bound ({@code null}). */
    private static LocalDateTime window(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.ValueList l) || l.values().size() != 2
                || !(l.values().get(0) instanceof BACnetValue.Date d)
                || !(l.values().get(1) instanceof BACnetValue.Time t)) {
            throw PropertyException.invalidDatatype();
        }
        if (ServerValues.isUnspecified(d, t)) {
            return null;
        }
        LocalDateTime when = ServerValues.localDateTime(d, t);
        if (when == null) {
            throw PropertyException.valueOutOfRange();
        }
        return when;
    }

    /** Empties the buffer and records the purge (a log-status record with buffer-purged). */
    private void purge(LocalDateTime now) {
        buffer.clear();
        append(Kind.STATUS, now, new BACnetValue.BitString(false, true, false), null, null, null);
    }

    /**
     * Adds a record of the application. A full buffer drops its oldest record, or refuses the new one when
     * Stop_When_Full is set; a disabled log refuses it.
     *
     * @return {@code false} when the record was refused
     */
    boolean add(LocalDateTime time, BACnetValue datum) {
        return add(time, datum, null);
    }

    /** As {@link #add(LocalDateTime, BACnetValue)}, with the status flags of the logged object. */
    boolean add(LocalDateTime time, BACnetValue datum, BACnetValue.BitString statusFlags) {
        if (!enable) {
            return false;
        }
        lastSampleFailed = false;
        return append(Kind.DATA, time, datum, statusFlags, null, null);
    }

    /**
     * Records that sampling failed; a run of failures adds one record, and the next success starts again.
     *
     * @return {@code false} when nothing was added
     */
    boolean addFailure(LocalDateTime time, ErrorClass errorClass, ErrorCode errorCode) {
        if (!enable || lastSampleFailed) {
            return false;
        }
        lastSampleFailed = true;
        return append(Kind.FAILURE, time, null, null, errorClass, errorCode);
    }

    private boolean append(Kind kind, LocalDateTime time, BACnetValue datum, BACnetValue.BitString status,
                           ErrorClass errorClass, ErrorCode errorCode) {
        if (buffer.size() >= bufferSize) {
            if (stopWhenFull) {
                return false;
            }
            buffer.removeFirst();
        }
        totalRecordCount = totalRecordCount >= UNSIGNED32_MAX ? 1 : totalRecordCount + 1;
        buffer.addLast(new LogRecord(totalRecordCount, time, kind, datum, status, errorClass, errorCode));
        return true;
    }

    /**
     * Whether a polled log must sample at {@code now}: it is enabled, {@code now} is inside Start_Time..Stop_Time and
     * its interval has elapsed since the last sample (aligned logs: a new interval slot of the day began). Claims the
     * sample: the next call waits for the next interval.
     */
    boolean due(LocalDateTime now) {
        if (!isPolled() || !enable || (startTime != null && now.isBefore(startTime))
                || (stopTime != null && now.isAfter(stopTime))) {
            return false;
        }
        if (spec.alignIntervals()) {
            long cs = now.toLocalTime().toNanoOfDay() / CENTISECOND_NANOS;
            long slot = Math.floorDiv(cs - spec.intervalOffset().toMillis() / 10, intervalCs);
            if (lastSlot == null) {
                lastSlot = slot; // the first slot is not a boundary
                return false;
            }
            if (slot == lastSlot) {
                return false;
            }
            lastSlot = slot;
            return true;
        }
        if (lastPoll != null && now.isBefore(lastPoll.plusNanos(intervalCs * CENTISECOND_NANOS))) {
            return false;
        }
        lastPoll = now;
        return true;
    }

    /** Whether a triggered sample is inside Start_Time..Stop_Time and the log is enabled. */
    boolean sampleAllowed(LocalDateTime now) {
        return enable && (startTime == null || !now.isBefore(startTime)) && (stopTime == null
                || !now.isAfter(stopTime));
    }

    /**
     * The records a ReadRange range selects (before any size limit), oldest first. By position the reference is a
     * 1-based index; by sequence number the record with that number must be in the buffer; by time the records after
     * (positive count) or before (negative count) the reference are taken. A reference that selects nothing gives an
     * empty selection.
     *
     * @throws PropertyException services / parameter-out-of-range for a by-time reference that is not a fully
     *                           specified date and time
     */
    Selection select(RangeSpec range) throws PropertyException {
        List<LogRecord> all = new ArrayList<>(buffer);
        int n = all.size();
        int from;
        int to; // exclusive
        boolean withSequence = false;
        boolean backwards = false;
        switch (range) {
            case RangeSpec.All ignored -> {
                from = 0;
                to = n;
            }
            case RangeSpec.ByPosition r -> {
                if (r.referenceIndex() < 1 || r.referenceIndex() > n) {
                    from = 0;
                    to = 0;
                } else {
                    int ref = (int) r.referenceIndex() - 1;
                    backwards = r.count() < 0;
                    from = backwards ? Math.max(0, ref + r.count() + 1) : ref;
                    to = backwards ? ref + 1 : (int) Math.min(n, (long) ref + r.count());
                }
            }
            case RangeSpec.BySequenceNumber r -> {
                withSequence = true;
                int ref = -1;
                for (int i = 0; i < n; i++) {
                    if (all.get(i).sequence() == r.referenceSequenceNumber()) {
                        ref = i;
                        break;
                    }
                }
                backwards = r.count() < 0;
                if (ref < 0) {
                    from = 0;
                    to = 0;
                } else {
                    from = backwards ? Math.max(0, ref + r.count() + 1) : ref;
                    to = backwards ? ref + 1 : (int) Math.min(n, (long) ref + r.count());
                }
            }
            case RangeSpec.ByTime r -> {
                withSequence = true;
                LocalDateTime reference = ServerValues.localDateTime(r.date(), r.time());
                if (reference == null) {
                    throw new PropertyException(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE);
                }
                backwards = r.count() < 0;
                int ref = -1;
                if (backwards) {
                    for (int i = n - 1; i >= 0; i--) {
                        if (all.get(i).time().isBefore(reference)) {
                            ref = i;
                            break;
                        }
                    }
                } else {
                    for (int i = 0; i < n; i++) {
                        if (all.get(i).time().isAfter(reference)) {
                            ref = i;
                            break;
                        }
                    }
                }
                if (ref < 0) {
                    from = 0;
                    to = 0;
                } else {
                    from = backwards ? Math.max(0, ref + r.count() + 1) : ref;
                    to = backwards ? ref + 1 : (int) Math.min(n, (long) ref + r.count());
                }
            }
        }
        return new Selection(List.copyOf(all.subList(from, to)), from, n, withSequence, backwards);
    }
}
