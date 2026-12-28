package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.ClientCOV;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A Trend Log or a Trend Log Multiple object: a circular buffer of at most Buffer_Size records, each with a sequence
 * number (Total_Record_Count when it was added: 1..4294967295, wrapping to 1). A record of a Trend Log holds one value;
 * a record of a Trend Log Multiple holds one entry for each member of Log_DeviceObjectProperty, in their order: a value,
 * or the error of a member that could not be read.
 *
 * <p>Records arrive from the application, from polling (Log_Interval, Align_Intervals, Interval_Offset: the
 * {@link ObjectDatabase} samples once per interval on its one-second tick), from a change of value (a Trend Log only,
 * Client_COV_Increment) or from Trigger. The logging type of a Trend Log is the one of its configuration, and it has the
 * properties of this type only. A Trend Log Multiple has them all, and changes between polled and triggered. A Trend Log
 * without Log_DeviceObjectProperty takes the records of the application only.
 *
 * <p>Writable by the network (the write policy decides first): Enable, Stop_When_Full, Buffer_Size (purges the
 * buffer), Record_Count (only 0, which purges it), Log_Interval, Client_COV_Increment, Start_Time, Stop_Time and
 * Trigger; for a Trend Log Multiple also Log_DeviceObjectProperty (purges the buffer) and Logging_Type. Disabling the
 * log and purging it add a log-status record, and so does a restart that finds stored records. Log_Buffer is read with
 * ReadRange only. Not thread-safe: the {@link ObjectDatabase} lock guards every access.
 */
final class TrendLogObject implements ServedObject {

    /** BACnetLoggingType. */
    static final int LOGGING_TYPE_POLLED = 0;
    static final int LOGGING_TYPE_COV = 1;
    static final int LOGGING_TYPE_TRIGGERED = 2;
    private static final long CENTISECOND_NANOS = 10_000_000L;
    private static final long MAX_INTERVAL_CS = 8_640_000L;
    /** The Log_Interval of a log that becomes polled and never had one: one minute. */
    private static final long DEFAULT_INTERVAL_CS = 6_000L;
    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;
    /** The context tags in the stored records: a record, the members that they are about, and an entry with an error. */
    private static final int RECORD_TAG = 0;
    private static final int MEMBERS_TAG = 1;
    static final int ERROR_TAG = 0;
    /** The most octets of a stored record, and of each value in it, without the bits of a bit string. */
    private static final int RECORD_OCTETS = 40;
    private static final int ENTRY_OCTETS = 12;
    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION,
            PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY, PropertyIdentifier.START_TIME, PropertyIdentifier.STOP_TIME,
            PropertyIdentifier.ALIGN_INTERVALS, PropertyIdentifier.INTERVAL_OFFSET,
            PropertyIdentifier.CLIENT_COV_INCREMENT);
    private static final Set<PropertyIdentifier> MULTIPLE_OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION,
            PropertyIdentifier.START_TIME, PropertyIdentifier.STOP_TIME, PropertyIdentifier.ALIGN_INTERVALS,
            PropertyIdentifier.INTERVAL_OFFSET, PropertyIdentifier.TRIGGER);
    private static final Set<PropertyIdentifier> WRITABLE = Set.of(PropertyIdentifier.ENABLE,
            PropertyIdentifier.STOP_WHEN_FULL, PropertyIdentifier.BUFFER_SIZE, PropertyIdentifier.RECORD_COUNT,
            PropertyIdentifier.LOG_INTERVAL, PropertyIdentifier.CLIENT_COV_INCREMENT, PropertyIdentifier.START_TIME,
            PropertyIdentifier.STOP_TIME, PropertyIdentifier.TRIGGER);
    private static final Datatype<List<DeviceObjectPropertyReference>> REFERENCES =
            Datatypes.listOf(DeviceObjectPropertyReference.TYPE);

    /**
     * What the server allows.
     *
     * @param device        the Device object of the server, or {@code null} when no member names a device
     * @param minIntervalCs the shortest Log_Interval a write may set, in hundredths of a second
     * @param maxBufferSize the largest Buffer_Size a write may set
     * @param maxMembers    the largest number of members
     * @param remote        whether a member can be on another device
     */
    record Rules(ObjectIdentifier device, long minIntervalCs, int maxBufferSize, int maxMembers, boolean remote) {
    }

    /**
     * What a log record holds: a sampled or logged value, a log-status bit string, a failure to sample, or the entries
     * of the members. The stored records have the number of the kind.
     */
    enum Kind { DATA, STATUS, FAILURE, MEMBERS }

    /**
     * One record of Log_Buffer. {@code datum} is the value (DATA), the BACnetLogStatus bit string (STATUS, bits
     * log-disabled, buffer-purged, log-interrupted), or the list of the entries (MEMBERS): each one is a value, or what
     * {@link #error} makes. {@code statusFlags} is the optional status of the logged object; the error is set for a
     * FAILURE.
     */
    record LogRecord(long sequence, LocalDateTime time, Kind kind, BACnetValue datum,
                     BACnetValue.BitString statusFlags, ErrorClass errorClass, ErrorCode errorCode)
            implements RecordBuffer.Entry {

        @Override
        public List<BACnetValue> encoded() {
            return EventAndLogAnswers.logRecord(this);
        }

        /** What the record says, to compare it with another one: a stored time has hundredths of a second. */
        LogRecord withoutSequence() {
            return new LogRecord(0, time.withNano(time.getNano() / 10_000_000 * 10_000_000), kind, datum, statusFlags,
                    errorClass, errorCode);
        }
    }

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final RecordBuffer<LogRecord> buffer;
    private final Rules rules;
    private final boolean multiple;
    private List<DeviceObjectPropertyReference> members;
    private int loggingType;
    /** The increment for a change of a REAL value; {@code null} for the one of the logged object. */
    private Float covIncrement;
    private boolean enable = true;
    private boolean stopWhenFull;
    private int bufferSize;
    private long intervalCs;
    private LocalDateTime startTime;
    private LocalDateTime stopTime;
    private LocalDateTime lastPoll;
    private Long lastSlot;
    private boolean lastSampleFailed;
    /** The last value and flags that a change-of-value log recorded, or {@code null}: the next one is a change. */
    private BACnetValue lastValue;
    private BACnetValue.BitString lastFlags;
    /** The sample that waits for members on other devices, or {@code null}. */
    private Sample sampling;
    /** Whether the records changed since {@link #takeRecordsChanged()}. */
    private boolean recordsChanged;

    TrendLogObject(LocalObject spec) {
        this(spec, 100, 1_000_000);
    }

    TrendLogObject(LocalObject spec, long minIntervalCs, int maxBufferSize) {
        this(spec, new Rules(null, minIntervalCs, maxBufferSize, Integer.MAX_VALUE, false));
    }

    /** @throws IllegalArgumentException when a member is refused, or there are too many members */
    TrendLogObject(LocalObject spec, Rules rules) {
        this.spec = spec;
        this.rules = rules;
        this.multiple = spec.isTrendLogMultiple();
        this.members = spec.logMembers();
        this.intervalCs = spec.logInterval().map(d -> d.toMillis() / 10).orElse(0L);
        this.loggingType = intervalCs > 0 ? LOGGING_TYPE_POLLED
                : spec.logsChanges() ? LOGGING_TYPE_COV : LOGGING_TYPE_TRIGGERED;
        if (members.size() > rules.maxMembers()) {
            throw new IllegalArgumentException("more than " + rules.maxMembers()
                    + " members, the server's limit, in " + spec.identifier());
        }
        for (DeviceObjectPropertyReference r : members) {
            String refused = refusal(r);
            if (refused != null) {
                throw new IllegalArgumentException(spec.identifier() + " cannot log " + refused + ": "
                        + r.objectIdentifier());
            }
        }
        this.bufferSize = spec.bufferSize();
        this.stopWhenFull = spec.stopWhenFull();
        this.covIncrement = spec.logCovIncrement().orElse(null);
        this.startTime = spec.startTime().orElse(null);
        this.stopTime = spec.stopTime().orElse(null);
        this.buffer = new RecordBuffer<>(bufferSize);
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
            if (multiple || isPolled()) {
                p.add(PropertyIdentifier.LOG_INTERVAL);
                p.add(PropertyIdentifier.ALIGN_INTERVALS);
                p.add(PropertyIdentifier.INTERVAL_OFFSET);
            }
            if (isCov()) {
                p.add(PropertyIdentifier.CLIENT_COV_INCREMENT);
            }
            if (multiple || !isPolled() && !isCov()) {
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
        this.buffer = new RecordBuffer<>(o.buffer);
        this.rules = o.rules;
        this.multiple = o.multiple;
        this.members = o.members;
        this.loggingType = o.loggingType;
        this.covIncrement = o.covIncrement;
        this.enable = o.enable;
        this.stopWhenFull = o.stopWhenFull;
        this.bufferSize = o.bufferSize;
        this.intervalCs = o.intervalCs;
        this.startTime = o.startTime;
        this.stopTime = o.stopTime;
        this.lastPoll = o.lastPoll;
        this.lastSlot = o.lastSlot;
        this.lastSampleFailed = o.lastSampleFailed;
        this.lastValue = o.lastValue;
        this.lastFlags = o.lastFlags;
        this.sampling = o.sampling;
    }

    @Override
    public ServedObject copy() {
        return new TrendLogObject(this);
    }

    /**
     * Puts back a stored configuration property: the checks of {@link #write}, without its records (a restart is not a
     * disable or a purge). Members that the options of the application do not allow any more go.
     */
    void restore(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (p.equals(PropertyIdentifier.ENABLE)) {
            enable = ServerValues.bool(value);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            bufferSize = bufferSize(value);
            while (buffer.size() > bufferSize) {
                buffer.removeOldest();
            }
        } else if (p.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY)) {
            members = checked(references(value).stream().filter(r -> refusal(r) == null).toList());
        } else if (!p.equals(PropertyIdentifier.LOG_INTERVAL) || ServerValues.unsigned(value) != 0) {
            write(p, value, null); // the other stored properties add no record and need no time
        }
    }

    private int bufferSize(BACnetValue value) throws PropertyException {
        long n = ServerValues.unsigned(value);
        if (n < 1 || n > rules.maxBufferSize()) {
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
        return added.contains(property) || (multiple ? MULTIPLE_OPTIONAL : OPTIONAL).contains(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return added.isArray(property) || property.equals(PropertyIdentifier.PROPERTY_LIST)
                || multiple && property.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY);
    }

    @Override
    public boolean readable(PropertyIdentifier property) {
        return !property.equals(PropertyIdentifier.LOG_BUFFER);
    }

    /** The log has a Log_DeviceObjectProperty: the server samples it. */
    boolean isSampling() {
        return multiple || !spec.logMembers().isEmpty();
    }

    /** The server samples the log once per Log_Interval. */
    boolean isPolled() {
        return isSampling() && loggingType == LOGGING_TYPE_POLLED;
    }

    /** The server records the changes of the logged property. */
    boolean isCov() {
        return loggingType == LOGGING_TYPE_COV;
    }

    /** A record holds one entry for each member. */
    boolean isMultiple() {
        return multiple;
    }

    /** The logged properties. */
    List<DeviceObjectPropertyReference> members() {
        return members;
    }

    /** Whether the member is on another device. */
    boolean isRemote(DeviceObjectPropertyReference r) {
        return r.deviceIdentifier().isPresent() && !r.deviceIdentifier().get().equals(rules.device());
    }

    /** Why a member is refused, or {@code null}. */
    private String refusal(DeviceObjectPropertyReference r) {
        if (!r.deviceIdentifier().map(d -> d.type().equals(ObjectType.DEVICE)).orElse(true)) {
            return "a property whose device identifier is not one of a device";
        }
        if (!isRemote(r) || ScheduleObject.isUnset(r)) {
            return null;
        }
        return !rules.remote() ? "a property of another device"
                : loggingType == LOGGING_TYPE_COV ? "the changes of a property of another device" : null;
    }

    private static List<DeviceObjectPropertyReference> references(BACnetValue value) throws PropertyException {
        try {
            return REFERENCES.decode(ServerValues.flat(value));
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
    }

    private List<DeviceObjectPropertyReference> checked(List<DeviceObjectPropertyReference> next)
            throws PropertyException {
        if (next.size() > rules.maxMembers()) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        for (DeviceObjectPropertyReference r : next) {
            if (refusal(r) != null) {
                throw isRemote(r) && r.deviceIdentifier().orElseThrow().type().equals(ObjectType.DEVICE)
                        ? new PropertyException(ErrorClass.PROPERTY, ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED)
                        : PropertyException.valueOutOfRange();
            }
        }
        return List.copyOf(next);
    }

    /**
     * Writes the members of a Trend Log Multiple: all of them, or the one with the index 1 and up. Another list purges
     * the buffer, whose entries belong to the members that were there.
     */
    void writeMembers(PropertyReference ref, BACnetValue value, LocalDateTime now) throws PropertyException {
        List<DeviceObjectPropertyReference> next = references(value);
        if (ref.arrayIndex().isPresent()) {
            long index = ref.arrayIndex().getAsLong();
            if (index == 0) {
                throw PropertyException.writeAccessDenied(); // the whole array changes the number of members
            }
            if (index < 0 || index > members.size()) {
                throw PropertyException.invalidArrayIndex();
            }
            if (next.size() != 1) {
                throw PropertyException.invalidDatatype();
            }
            List<DeviceObjectPropertyReference> all = new ArrayList<>(members);
            all.set((int) index - 1, next.get(0));
            next = all;
        }
        next = checked(next);
        if (!next.equals(members)) {
            members = next;
            sampling = null;
            restartSampling();
            purge(now);
        }
    }

    private void restartSampling() {
        lastPoll = null;
        lastSlot = null;
        lastValue = null;
        lastFlags = null;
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
            return new BACnetValue.Unsigned(buffer.total());
        } else if (p.equals(PropertyIdentifier.LOGGING_TYPE)) {
            return new BACnetValue.Enumerated(loggingType);
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(spec.description().orElseThrow());
        } else if (p.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY)) {
            return multiple
                    ? new BACnetValue.ValueList(members.stream().map(DeviceObjectPropertyReference.TYPE::encode).toList())
                    : DeviceObjectPropertyReference.TYPE.encode(members.get(0));
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            return ServerValues.optionalDateTime(startTime);
        } else if (p.equals(PropertyIdentifier.STOP_TIME)) {
            return ServerValues.optionalDateTime(stopTime);
        } else if (p.equals(PropertyIdentifier.LOG_INTERVAL)) {
            return new BACnetValue.Unsigned(isPolled() ? intervalCs : 0);
        } else if (p.equals(PropertyIdentifier.CLIENT_COV_INCREMENT)) {
            return ClientCOV.TYPE.encode(covIncrement == null ? new ClientCOV.OfDefaultIncrement()
                    : new ClientCOV.OfRealIncrement(covIncrement));
        } else if (p.equals(PropertyIdentifier.ALIGN_INTERVALS)) {
            return new BACnetValue.Bool(spec.alignIntervals());
        } else if (p.equals(PropertyIdentifier.INTERVAL_OFFSET)) {
            return new BACnetValue.Unsigned(spec.intervalOffset().toMillis() / 10);
        } else if (p.equals(PropertyIdentifier.TRIGGER)) {
            return new BACnetValue.Bool(sampling != null && sampling.triggered()); // TRUE until the record is there
        }
        throw new IllegalStateException("property not readable: " + p);
    }

    int recordCount() {
        return buffer.size();
    }

    long totalRecordCount() {
        return buffer.total();
    }

    /** Whether the network can write {@code p} (the object has it and it is one of the writable ones). */
    boolean isWritable(PropertyIdentifier p) {
        return properties.contains(p) && (WRITABLE.contains(p) || multiple
                && (p.equals(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY) || p.equals(PropertyIdentifier.LOGGING_TYPE)));
    }

    /** Whether {@code p} is a writable property that keeps its value: neither a command nor a count. */
    boolean isConfiguration(PropertyIdentifier p) {
        return isWritable(p) && !p.equals(PropertyIdentifier.TRIGGER) && !p.equals(PropertyIdentifier.RECORD_COUNT);
    }

    /**
     * Writes a property listed by {@link #isWritable}, except Log_DeviceObjectProperty ({@link #writeMembers}). TRIGGER
     * needs the sampled value (see {@link DatabaseLogs}): this method only checks it.
     *
     * @throws PropertyException property / invalid-data-type, property / value-out-of-range, property /
     *                           not-configured-for-triggered-logging
     */
    void write(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (p.equals(PropertyIdentifier.ENABLE)) {
            boolean on = ServerValues.bool(value);
            if (enable && !on) {
                append(Kind.STATUS, now, new BACnetValue.BitString(true, false, false), null, null, null); // log-disabled
            }
            if (!enable && on) {
                restartSampling();
            }
            enable = on;
        } else if (p.equals(PropertyIdentifier.STOP_WHEN_FULL)) {
            stopWhenFull = ServerValues.bool(value);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            bufferSize = bufferSize(value);
            purge(now);
        } else if (p.equals(PropertyIdentifier.RECORD_COUNT)) {
            if (ServerValues.unsigned(value) != 0) {
                throw PropertyException.valueOutOfRange(); // only 0 is accepted: it purges the buffer
            }
            purge(now);
        } else if (p.equals(PropertyIdentifier.LOG_INTERVAL)) {
            long cs = ServerValues.unsigned(value);
            if (!isPolled()) {
                throw PropertyException.writeAccessDenied(); // it is 0 while the log is triggered
            }
            if (cs < rules.minIntervalCs() || cs > MAX_INTERVAL_CS) {
                throw PropertyException.valueOutOfRange();
            }
            intervalCs = cs;
            restartSampling();
        } else if (p.equals(PropertyIdentifier.LOGGING_TYPE)) {
            writeLoggingType(value);
        } else if (p.equals(PropertyIdentifier.CLIENT_COV_INCREMENT)) {
            covIncrement = increment(value);
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            startTime = ServerValues.window(value);
        } else if (p.equals(PropertyIdentifier.STOP_TIME)) {
            stopTime = ServerValues.window(value);
        } else if (p.equals(PropertyIdentifier.TRIGGER)) {
            if (ServerValues.bool(value) && loggingType != LOGGING_TYPE_TRIGGERED) {
                throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.NOT_CONFIGURED_FOR_TRIGGERED_LOGGING);
            }
        }
    }

    /** Polled or triggered: a Trend Log Multiple has no change-of-value logging. */
    private void writeLoggingType(BACnetValue value) throws PropertyException {
        if (!(value instanceof BACnetValue.Enumerated e)) {
            throw PropertyException.invalidDatatype();
        }
        if (e.value() != LOGGING_TYPE_POLLED && e.value() != LOGGING_TYPE_TRIGGERED) {
            throw PropertyException.valueOutOfRange();
        }
        if (e.value() == loggingType) {
            return;
        }
        loggingType = (int) e.value();
        if (intervalCs == 0) {
            intervalCs = Math.max(DEFAULT_INTERVAL_CS, rules.minIntervalCs());
        }
        restartSampling();
    }

    private static Float increment(BACnetValue value) throws PropertyException {
        ClientCOV increment;
        try {
            increment = ClientCOV.TYPE.decode(value);
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        return switch (increment) {
            case ClientCOV.OfDefaultIncrement ignored -> null;
            case ClientCOV.OfRealIncrement r -> {
                if (!Float.isFinite(r.value()) || r.value() < 0) {
                    throw PropertyException.valueOutOfRange();
                }
                yield r.value();
            }
            case ClientCOV.Unknown ignored -> throw PropertyException.invalidDatatype();
        };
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

    /**
     * Adds a record with the entry of each member; a full or disabled log refuses it.
     *
     * @param entries one entry for each member, in their order: a value, or what {@link #error} makes
     * @return {@code false} when the record was refused
     */
    boolean addMembers(LocalDateTime time, List<BACnetValue> entries) {
        return enable && append(Kind.MEMBERS, time, new BACnetValue.ValueList(entries), null, null, null);
    }

    /** The entry of a member that could not be read. */
    static BACnetValue error(ErrorClass errorClass, ErrorCode errorCode) {
        return new BACnetValue.Constructed(ERROR_TAG, List.of(new BACnetValue.Enumerated(errorClass.value()),
                new BACnetValue.Enumerated(errorCode.value())));
    }

    // ---- a sample with members on other devices -------------------------------------------------------------------

    /**
     * A sample that waits for the members on other devices.
     *
     * @param time      when it began
     * @param total     Total_Record_Count at this time
     * @param triggered whether a write of Trigger started it
     * @param members   the members at this time
     * @param entries   the entry of each member on this server; {@code null} for the ones on other devices
     */
    record Sample(LocalDateTime time, long total, boolean triggered, List<DeviceObjectPropertyReference> members,
                  List<BACnetValue> entries) {

        Sample {
            members = List.copyOf(members);
            entries = java.util.Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }

    /** Starts a sample that waits; the log takes no other one until {@link #finish}. */
    void begin(LocalDateTime time, List<BACnetValue> entries) {
        sampling = new Sample(time, buffer.total(), loggingType == LOGGING_TYPE_TRIGGERED, members, entries);
    }

    /** The sample that waits, or {@code null}. */
    Sample sampling() {
        return sampling;
    }

    /**
     * Ends {@code sample}. {@code false} when the log does not wait for this one any more: its members changed.
     */
    boolean finish(Sample sample) {
        if (sampling != sample) {
            return false;
        }
        sampling = null;
        return true;
    }

    /** The time of the record of a sample that ends {@code now}: when it began, unless a record came meanwhile. */
    LocalDateTime timeOf(Sample sample, LocalDateTime now) {
        return buffer.total() == sample.total() ? sample.time() : now;
    }

    // ---- change-of-value logging --------------------------------------------------------------------------------

    /**
     * Whether the value or the flags are a change: the first ones since the log works, a REAL that changed by the
     * increment, or any other difference.
     *
     * @param objectIncrement the increment of the logged object, for a log that has none of its own
     */
    boolean isChange(BACnetValue value, BACnetValue.BitString flags, float objectIncrement) {
        if (lastValue == null || !Objects.equals(flags, lastFlags)) {
            return true;
        }
        if (value instanceof BACnetValue.Real a && lastValue instanceof BACnetValue.Real b) {
            return CovEngine.beyond(b.value(), a.value(), covIncrement == null ? objectIncrement : covIncrement);
        }
        return !value.equals(lastValue);
    }

    /** The value and the flags that the last record holds, or {@code null} after a failure. */
    void logged(BACnetValue value, BACnetValue.BitString flags) {
        lastValue = value;
        lastFlags = flags;
    }

    private boolean append(Kind kind, LocalDateTime time, BACnetValue datum, BACnetValue.BitString status,
                           ErrorClass errorClass, ErrorCode errorCode) {
        if (buffer.size() >= bufferSize) {
            if (stopWhenFull) {
                return false;
            }
            buffer.removeOldest();
        }
        buffer.add(new LogRecord(buffer.next(), time, kind, datum, status, errorClass, errorCode));
        recordsChanged = true;
        return true;
    }

    // ---- the records in the state store ----------------------------------------------------------------------------

    /** Whether the records changed since the last call. */
    boolean takeRecordsChanged() {
        boolean changed = recordsChanged;
        recordsChanged = false;
        return changed;
    }

    /**
     * Total_Record_Count, for a Trend Log Multiple its members, then the newest records, oldest first, that fit in
     * {@link StateCodec#LOG_RECORDS} octets: for each its sequence number, date, time, kind, and the value with its
     * status flags, the log status, the class and the code of the error, or the entries of the members.
     */
    List<BACnetValue> storedRecords() {
        List<BACnetValue> out = new ArrayList<>();
        int octets = 0;
        for (LogRecord r : buffer.all().reversed()) {
            octets += RECORD_OCTETS + size(r.datum());
            if (octets > StateCodec.LOG_RECORDS) {
                break;
            }
            List<BACnetValue> fields = new ArrayList<>(List.of(new BACnetValue.Unsigned(r.sequence()),
                    ServerValues.date(r.time()), ServerValues.time(r.time()),
                    new BACnetValue.Unsigned(r.kind().ordinal())));
            if (r.kind() == Kind.FAILURE) {
                fields.add(new BACnetValue.Enumerated(r.errorClass().value()));
                fields.add(new BACnetValue.Enumerated(r.errorCode().value()));
            } else if (r.kind() == Kind.MEMBERS) {
                fields.addAll(((BACnetValue.ValueList) r.datum()).values());
            } else {
                fields.add(r.datum());
                if (r.statusFlags() != null) {
                    fields.add(r.statusFlags());
                }
            }
            out.add(new BACnetValue.Constructed(RECORD_TAG, fields));
        }
        if (multiple) {
            out.add(storedMembers());
        }
        out.add(new BACnetValue.Unsigned(buffer.total()));
        return out.reversed();
    }

    /** The members that the records are about, to find out at the next start whether they are still the same. */
    private BACnetValue storedMembers() {
        BACnetValue all = ServerValues.flat(read(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY));
        return new BACnetValue.Constructed(MEMBERS_TAG, ((BACnetValue.ValueList) all).values());
    }

    private static int size(BACnetValue datum) {
        return datum instanceof BACnetValue.BitString b ? b.length() / 8
                : datum instanceof BACnetValue.ValueList l
                        ? l.values().stream().mapToInt(v -> ENTRY_OCTETS + size(v)).sum() : 0;
    }

    /**
     * Puts back what {@link #storedRecords} gave, as far as the buffer has room, before the records that the log has
     * already. A record that the application gives again before each start is not added twice. An enabled log gets a
     * log-interrupted record: nothing was recorded while the server did not run. When the application gave the log other
     * members, the records about the old ones are left out, and the log says that it was purged.
     *
     * @throws DecodeException when a record is not one that this log can have made; the log is then unchanged
     */
    void restoreRecords(List<BACnetValue> stored, LocalDateTime now) throws DecodeException {
        long total = StateCodec.element(stored, 0, BACnetValue.Unsigned.class).value();
        List<LogRecord> records = new ArrayList<>();
        int first = multiple ? 2 : 1;
        boolean sameMembers = !multiple || StateCodec.element(stored, 1, BACnetValue.Constructed.class)
                .equals(storedMembers());
        for (int i = Math.max(first, stored.size() - bufferSize); sameMembers && i < stored.size(); i++) {
            records.add(restored(StateCodec.element(stored, i, BACnetValue.Constructed.class).values()));
        }
        if (total > UNSIGNED32_MAX || !records.isEmpty() && records.getLast().sequence() != total) {
            throw StateCodec.invalid("the number of records of a trend log");
        }
        List<LogRecord> earlier = buffer.all();
        buffer.restore(records, total);
        Set<LogRecord> known = new HashSet<>();
        records.forEach(r -> known.add(r.withoutSequence()));
        if (enable || !sameMembers) {
            append(Kind.STATUS, now, new BACnetValue.BitString(false, !sameMembers, enable), null, null, null);
        }
        for (LogRecord r : earlier) {
            if (!known.contains(r.withoutSequence())) {
                append(r.kind(), r.time(), r.datum(), r.statusFlags(), r.errorClass(), r.errorCode());
            }
        }
        recordsChanged = true;
    }

    private LogRecord restored(List<BACnetValue> r) throws DecodeException {
        long sequence = StateCodec.element(r, 0, BACnetValue.Unsigned.class).value();
        LocalDateTime time = ServerValues.localDateTime(StateCodec.element(r, 1, BACnetValue.Date.class),
                StateCodec.element(r, 2, BACnetValue.Time.class));
        long kind = StateCodec.element(r, 3, BACnetValue.Unsigned.class).value();
        if (time == null || sequence < 1 || sequence > UNSIGNED32_MAX || kind >= Kind.values().length
                || r.size() < 4) {
            throw StateCodec.invalid("a record of a trend log");
        }
        Kind k = Kind.values()[(int) kind];
        if (k == Kind.MEMBERS) {
            List<BACnetValue> entries = r.subList(4, r.size());
            for (BACnetValue e : entries) {
                if (!DatabaseLogs.isLogDatum(e) && !isError(e)) {
                    throw StateCodec.invalid("an entry of a trend log");
                }
            }
            if (!multiple || entries.size() != members.size()) {
                throw StateCodec.invalid("the entries of a trend log");
            }
            return new LogRecord(sequence, time, k, new BACnetValue.ValueList(entries), null, null, null);
        }
        if (r.size() < 5 || r.size() > 6 || multiple && k != Kind.STATUS) {
            throw StateCodec.invalid("a record of a trend log");
        }
        if (k == Kind.FAILURE) {
            return new LogRecord(sequence, time, k, null, null,
                    ErrorClass.of(StateCodec.element(r, 4, BACnetValue.Enumerated.class).value()),
                    ErrorCode.of(StateCodec.element(r, 5, BACnetValue.Enumerated.class).value()));
        }
        BACnetValue datum = r.get(4);
        BACnetValue.BitString flags = r.size() < 6 ? null : StateCodec.element(r, 5, BACnetValue.BitString.class);
        if (k == Kind.STATUS ? !(datum instanceof BACnetValue.BitString s) || s.length() != 3 || flags != null
                : !DatabaseLogs.isLogDatum(datum) || flags != null && flags.length() != 4) {
            throw StateCodec.invalid("a value of a trend log");
        }
        return new LogRecord(sequence, time, k, datum, flags, null, null);
    }

    private static boolean isError(BACnetValue e) {
        return e instanceof BACnetValue.Constructed c && c.tagNumber() == ERROR_TAG && c.values().size() == 2
                && c.values().stream().allMatch(BACnetValue.Enumerated.class::isInstance);
    }

    /**
     * Whether a polled log must sample at {@code now}: it is enabled, {@code now} is inside Start_Time..Stop_Time and
     * its interval has elapsed since the last sample (aligned logs: a new interval slot of the day began). Claims the
     * sample: the next call waits for the next interval. A log that still waits for another device takes no new sample,
     * and one whose clock went back samples again at once.
     */
    boolean due(LocalDateTime now) {
        if (!isPolled() || !sampleAllowed(now)) {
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
        if (lastPoll != null && !now.isBefore(lastPoll) && now.isBefore(lastPoll.plusNanos(intervalCs * CENTISECOND_NANOS))) {
            return false;
        }
        lastPoll = now;
        return true;
    }

    /** Whether a sample is inside Start_Time..Stop_Time, the log is enabled, and no other sample is under way. */
    boolean sampleAllowed(LocalDateTime now) {
        return enable && sampling == null && (startTime == null || !now.isBefore(startTime)) && (stopTime == null
                || !now.isAfter(stopTime));
    }

    RecordBuffer.Selection<LogRecord> select(RangeSpec range) throws PropertyException {
        return buffer.select(range);
    }
}
