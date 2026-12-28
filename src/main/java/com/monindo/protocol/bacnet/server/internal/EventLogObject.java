package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.codec.ByteReader;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * An Event Log object: a buffer of event notifications, those of the server and, unless it is for local events only,
 * those that the server receives. Enabling, disabling and emptying the log each add a log-status record. Log_Buffer is
 * read with ReadRange only. Accessed under the {@link ObjectDatabase} lock.
 */
final class EventLogObject implements ServedObject {

    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;
    /** The context tag of a stored record. */
    private static final int RECORD_TAG = 0;
    /** The most octets of a stored record besides its notification. */
    private static final int RECORD_OVERHEAD = 24;
    /** Every parameter takes one octet or more: what was received can always be read again. */
    private static final DecodeLimits STORED = new DecodeLimits(EventMessage.MAX_LENGTH, EventMessage.MAX_LENGTH + 1);

    /**
     * One record: a notification, or a log status.
     *
     * @param notification the parameters of the notification, or {@code null}
     * @param status       the log status (log-disabled, buffer-purged, log-interrupted), or {@code null}
     */
    private record EventRecord(long sequence, LocalDateTime time, byte[] notification, BACnetValue.BitString status)
            implements RecordBuffer.Entry {

        @Override
        public List<BACnetValue> encoded() {
            BACnetValue datum;
            if (status != null) {
                byte bits = 0;
                for (int i = 0; i < status.length(); i++) {
                    bits |= (byte) (status.get(i) ? 0x80 >> i : 0);
                }
                datum = new BACnetValue.Context(0, new byte[] {(byte) (8 - status.length()), bits});
            } else {
                try {
                    datum = new BACnetValue.Constructed(1,
                            ValueCodec.decodeAll(new ByteReader(notification), STORED));
                } catch (DecodeException e) {
                    throw new IllegalStateException("decoded before", e);
                }
            }
            return List.of(new BACnetValue.Constructed(0, List.of(ServerValues.date(time), ServerValues.time(time))),
                    new BACnetValue.Constructed(1, List.of(datum)));
        }
    }

    final LocalObject spec;
    private final int maxBufferSize;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final RecordBuffer<EventRecord> buffer;
    private boolean enable = true;
    private boolean stopWhenFull;
    private int bufferSize;
    private LocalDateTime startTime;
    private LocalDateTime stopTime;
    /** Whether the records changed since {@link #takeRecordsChanged()}. */
    private boolean recordsChanged;

    /** @param maxBufferSize the largest Buffer_Size that a write may set */
    EventLogObject(LocalObject spec, int maxBufferSize) {
        this.spec = spec;
        this.maxBufferSize = maxBufferSize;
        this.bufferSize = spec.bufferSize();
        this.stopWhenFull = spec.stopWhenFull();
        this.startTime = spec.startTime().orElse(null);
        this.stopTime = spec.stopTime().orElse(null);
        this.buffer = new RecordBuffer<>(bufferSize);
        this.added = new AddedProperties(spec.addedProperties());
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.EVENT_STATE, PropertyIdentifier.ENABLE,
                PropertyIdentifier.STOP_WHEN_FULL, PropertyIdentifier.BUFFER_SIZE, PropertyIdentifier.LOG_BUFFER,
                PropertyIdentifier.RECORD_COUNT, PropertyIdentifier.TOTAL_RECORD_COUNT,
                PropertyIdentifier.START_TIME, PropertyIdentifier.STOP_TIME));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
    }

    private EventLogObject(EventLogObject o) {
        this.spec = o.spec;
        this.maxBufferSize = o.maxBufferSize;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.buffer = new RecordBuffer<>(o.buffer);
        this.enable = o.enable;
        this.stopWhenFull = o.stopWhenFull;
        this.bufferSize = o.bufferSize;
        this.startTime = o.startTime;
        this.stopTime = o.stopTime;
    }

    @Override
    public ServedObject copy() {
        return new EventLogObject(this);
    }

    /** Whether the log also takes what other devices send. */
    boolean takesRemote() {
        return !spec.localEventsOnly();
    }

    /** Whether the log takes a notification at {@code now}. */
    boolean accepts(LocalDateTime now) {
        return enable && (startTime == null || !now.isBefore(startTime))
                && (stopTime == null || !now.isAfter(stopTime));
    }

    /** Adds a notification that the log {@link #accepts}. */
    void add(EventMessage message, LocalDateTime now) {
        append(message.parameters(message.processIdentifier()), null, now);
        stopIfFull(now);
    }

    private void status(boolean disabled, boolean purged, LocalDateTime now) {
        append(null, new BACnetValue.BitString(disabled, purged, false), now);
    }

    private void append(byte[] notification, BACnetValue.BitString status, LocalDateTime now) {
        if (buffer.size() >= bufferSize) {
            buffer.removeOldest();
        }
        buffer.add(new EventRecord(buffer.next(), now, notification, status));
        recordsChanged = true;
    }

    /** With Stop_When_Full, the last free place is for the record that says that the log stopped. */
    private void stopIfFull(LocalDateTime now) {
        if (enable && stopWhenFull && buffer.size() >= bufferSize - 1) {
            enable = false;
            status(true, false, now);
        }
    }

    // ---- the records in the state store ----------------------------------------------------------------------------

    /** Whether the records changed since the last call. */
    boolean takeRecordsChanged() {
        boolean changed = recordsChanged;
        recordsChanged = false;
        return changed;
    }

    /**
     * Total_Record_Count, then the newest records, oldest first, that fit in {@link StateCodec#LOG_RECORDS} octets:
     * for each its sequence number, date, time, and the notification or the log status.
     */
    List<BACnetValue> storedRecords() {
        List<BACnetValue> out = new ArrayList<>();
        int octets = 0;
        for (EventRecord r : buffer.all().reversed()) {
            octets += RECORD_OVERHEAD + (r.notification() == null ? 0 : r.notification().length);
            if (octets > StateCodec.LOG_RECORDS) {
                break;
            }
            out.add(new BACnetValue.Constructed(RECORD_TAG, List.of(new BACnetValue.Unsigned(r.sequence()),
                    ServerValues.date(r.time()), ServerValues.time(r.time()),
                    r.status() != null ? r.status() : new BACnetValue.OctetString(r.notification()))));
        }
        out.add(new BACnetValue.Unsigned(buffer.total()));
        return out.reversed();
    }

    /**
     * Puts back what {@link #storedRecords} gave, as far as the buffer has room, before the records that the log has
     * already. An enabled log gets a log-interrupted record: nothing was recorded while the server did not run.
     *
     * @throws DecodeException when a record is not one that this log can have made; the log is then unchanged
     */
    void restoreRecords(List<BACnetValue> stored, LocalDateTime now) throws DecodeException {
        long total = StateCodec.element(stored, 0, BACnetValue.Unsigned.class).value();
        List<EventRecord> records = new ArrayList<>();
        for (int i = Math.max(1, stored.size() - bufferSize); i < stored.size(); i++) {
            BACnetValue.Constructed r = StateCodec.element(stored, i, BACnetValue.Constructed.class);
            LocalDateTime time = ServerValues.localDateTime(StateCodec.element(r.values(), 1, BACnetValue.Date.class),
                    StateCodec.element(r.values(), 2, BACnetValue.Time.class));
            long sequence = StateCodec.element(r.values(), 0, BACnetValue.Unsigned.class).value();
            byte[] notification = null;
            BACnetValue.BitString status = null;
            if (r.values().size() == 4 && r.values().get(3) instanceof BACnetValue.BitString bits) {
                status = bits;
            } else {
                notification = StateCodec.element(r.values(), 3, BACnetValue.OctetString.class).octets();
                EventMessage.received(notification, STORED); // it must be readable: ReadRange decodes it
            }
            if (time == null || sequence < 1 || sequence > UNSIGNED32_MAX || status != null && status.length() != 3) {
                throw StateCodec.invalid("a record of an event log");
            }
            records.add(new EventRecord(sequence, time, notification, status));
        }
        if (total > UNSIGNED32_MAX || !records.isEmpty() && records.getLast().sequence() != total) {
            throw StateCodec.invalid("the number of records of an event log");
        }
        List<EventRecord> earlier = buffer.all();
        buffer.restore(records, total);
        if (enable) {
            append(null, new BACnetValue.BitString(false, false, true), now);
        }
        earlier.forEach(r -> append(r.notification(), r.status(), r.time()));
        stopIfFull(now);
    }

    long totalRecordCount() {
        return buffer.total();
    }

    RecordBuffer.Selection<? extends RecordBuffer.Entry> select(RangeSpec range) throws PropertyException {
        return buffer.select(range);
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
    public boolean isOptional(PropertyIdentifier p) {
        return added.contains(p) || p.equals(PropertyIdentifier.DESCRIPTION)
                || p.equals(PropertyIdentifier.START_TIME) || p.equals(PropertyIdentifier.STOP_TIME);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || p.equals(PropertyIdentifier.PROPERTY_LIST);
    }

    @Override
    public boolean readable(PropertyIdentifier p) {
        return !p.equals(PropertyIdentifier.LOG_BUFFER);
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
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(spec.description().orElseThrow());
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
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            return ServerValues.optionalDateTime(startTime);
        } else if (p.equals(PropertyIdentifier.STOP_TIME)) {
            return ServerValues.optionalDateTime(stopTime);
        }
        throw new IllegalStateException("property not readable: " + p);
    }

    /** The properties that a permitted write changes. */
    static boolean isWritable(PropertyIdentifier p) {
        return isConfiguration(p) || p.equals(PropertyIdentifier.RECORD_COUNT);
    }

    /** The writable properties that are stored. */
    static boolean isConfiguration(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.ENABLE) || p.equals(PropertyIdentifier.STOP_WHEN_FULL)
                || p.equals(PropertyIdentifier.BUFFER_SIZE) || p.equals(PropertyIdentifier.START_TIME)
                || p.equals(PropertyIdentifier.STOP_TIME);
    }

    /**
     * Writes one of the properties of {@link #isWritable}.
     *
     * @throws PropertyException the datatype or the range is wrong; object / log-buffer-full when a log that stopped
     *                           because it is full is enabled; property / write-access-denied for the Buffer_Size of
     *                           an enabled log
     */
    void write(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (p.equals(PropertyIdentifier.ENABLE)) {
            enable(ServerValues.bool(value), now);
        } else if (p.equals(PropertyIdentifier.STOP_WHEN_FULL)) {
            stopWhenFull = ServerValues.bool(value);
            stopIfFull(now);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            int size = bufferSize(value);
            if (enable) {
                throw PropertyException.writeAccessDenied();
            }
            bufferSize = size;
            purge(now);
        } else if (p.equals(PropertyIdentifier.RECORD_COUNT)) {
            if (ServerValues.unsigned(value) != 0) {
                throw PropertyException.valueOutOfRange(); // only 0 has a meaning: it empties the buffer
            }
            purge(now);
        } else if (p.equals(PropertyIdentifier.START_TIME)) {
            startTime = ServerValues.window(value);
        } else {
            stopTime = ServerValues.window(value);
        }
    }

    private void enable(boolean on, LocalDateTime now) throws PropertyException {
        if (on == enable) {
            return;
        }
        // Room for this record, one notification and the record that says that the log stopped.
        if (on && stopWhenFull && buffer.size() > bufferSize - 3) {
            throw new PropertyException(ErrorClass.OBJECT, ErrorCode.LOG_BUFFER_FULL);
        }
        enable = on;
        status(!on, false, now);
    }

    private void purge(LocalDateTime now) {
        buffer.clear();
        status(false, true, now);
    }

    private int bufferSize(BACnetValue value) throws PropertyException {
        long n = ServerValues.unsigned(value);
        if (n < LocalObject.MIN_EVENT_LOG_BUFFER_SIZE || n > maxBufferSize) {
            throw PropertyException.valueOutOfRange();
        }
        return (int) n;
    }

    /** Puts back a stored property: the checks of {@link #write}, without its records. */
    void restore(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        if (p.equals(PropertyIdentifier.ENABLE)) {
            enable = ServerValues.bool(value);
        } else if (p.equals(PropertyIdentifier.BUFFER_SIZE)) {
            bufferSize = bufferSize(value);
        } else if (p.equals(PropertyIdentifier.STOP_WHEN_FULL)) {
            stopWhenFull = ServerValues.bool(value);
        } else {
            write(p, value, null); // the window adds no record
        }
    }
}
