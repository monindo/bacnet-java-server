package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyResult;
import com.monindo.protocol.bacnet.apdu.PropertyCodec.ObjectReads;
import com.monindo.protocol.bacnet.apdu.PropertyCodec.ObjectResults;
import com.monindo.protocol.bacnet.type.Destination;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The server's objects: the Device object, the application's points, File and log objects, and the value
 * objects created from the network (CreateObject). One lock guards every read and write, so a request sees a
 * consistent state; change notifications for COV are given after the lock is released.
 *
 * <p>Write rules: Object_Identifier, Object_Type, Object_Name, Property_List and every
 * property other than Present_Value and Out_Of_Service are never writable; Present_Value is writable only as
 * {@link LocalObject.Access} allows; datatype and range are checked before anything is committed.
 */
final class ObjectDatabase {

    /** Receives the identifier of every object whose state changed (outside the lock). */
    interface ChangeListener {
        void changed(ObjectIdentifier object);

        void removed(ObjectIdentifier object);
    }

    /** What a COV subscription compares: a property value, Status_Flags, and the object's COV_Increment. */
    record CovSnapshot(BACnetValue value, BACnetValue.BitString statusFlags, float covIncrement) {
    }

    /** The event-reporting state of one point, as GetEventInformation and the summaries read it. */
    record EventView(ObjectIdentifier object, EventState state, EventTransitions acked, List<TimeStamp> stamps,
                     LocalObject.EventReporting reporting, List<Destination> recipients) {
    }

    /** A CreateObject refused: its error and first failed element (1-based; 0 when not about an initial value). */
    static final class CreateRefused extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient BACnetError error;
        private final long element;

        CreateRefused(ErrorClass errorClass, ErrorCode errorCode, long element) {
            super(errorClass.name() + "/" + errorCode.name(), null, false, false);
            this.error = new BACnetError(errorClass, errorCode);
            this.element = element;
        }

        BACnetError error() {
            return error;
        }

        long element() {
            return element;
        }
    }

    private static final ChangeListener NO_LISTENER = new ChangeListener() {
        @Override
        public void changed(ObjectIdentifier object) {
        }

        @Override
        public void removed(ObjectIdentifier object) {
        }
    };

    private final Object lock = new Object();
    final DeviceObject device;
    final Map<ObjectIdentifier, ServedObject> objects = new LinkedHashMap<>();
    final Map<String, ObjectIdentifier> names = new HashMap<>();
    final int maxObjects;
    final int maxFileSize;
    private final int maxLogBufferSize;
    private final int minLogIntervalSeconds;
    final Supplier<LocalDateTime> clock;
    volatile ChangeListener listener = NO_LISTENER;
    /** The Event Enrollment objects; an identifier can stay after its object went. */
    private final Set<ObjectIdentifier> enrollments = new LinkedHashSet<>();
    /** The Event Log and Notification Forwarder objects, which take event notifications; as {@link #enrollments}. */
    final Set<ObjectIdentifier> receivers = new LinkedHashSet<>();
    private volatile RecipientRules recipientRules = (recipient, confirmed, forwarder) -> null;
    private volatile List<Integer> ports = List.of(0);
    /** The monotonic clock, in nanoseconds, of what has an end of life. */
    private volatile LongSupplier nanos = System::nanoTime;
    private final DatabaseFiles files = new DatabaseFiles(this);
    private final DatabasePort networkPort;
    private final DatabaseLogs logs = new DatabaseLogs(this);
    private final DatabaseEvents events = new DatabaseEvents(this);
    private final DatabaseCreation creation = new DatabaseCreation(this);
    private final DatabaseSchedules schedules = new DatabaseSchedules(this);
    /** Built-in objects (the port and its files): outside the object limit, never removed or deleted. */
    final Set<ObjectIdentifier> builtIn = new HashSet<>();
    final ServerConfig config;
    /** What is to be stored; {@code null} without a state store, and until the stored states are loaded. Lock held. */
    DatabaseState state;

    ObjectDatabase(ServerConfig config) {
        this(config, () -> LocalDateTime.now(config.clock()));
    }

    /** {@code clock}: the local date and time of file modifications, log records and event time stamps. */
    ObjectDatabase(ServerConfig config, Supplier<LocalDateTime> clock) {
        this.maxObjects = config.limits().maxObjects();
        this.maxFileSize = config.limits().maxFileSize();
        this.maxLogBufferSize = config.limits().maxLogBufferSize();
        this.minLogIntervalSeconds = config.limits().minLogIntervalSeconds();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = config;
        this.device = new DeviceObject(config, this::identifiersLocked, events::takesRemote, clock, () -> recipientRules);
        names.put(config.identity().name(), device.identifier());
        this.networkPort = new DatabasePort(this, config);
    }

    /**
     * Adds the read-only Network Port objects of a gateway's or a virtual device's ports, as built-in objects.
     *
     * @throws IllegalArgumentException when an identifier or a name is already used
     */
    void addPorts(List<RoutingPortObject> ports) {
        synchronized (lock) {
            for (RoutingPortObject o : ports) {
                if (objects.containsKey(o.identifier()) || names.containsKey(o.name())) {
                    throw new IllegalArgumentException("the Network Port " + o.identifier()
                            + " clashes with another object (instance or name already used)");
                }
            }
            for (RoutingPortObject o : ports) {
                objects.put(o.identifier(), o);
                names.put(o.name(), o.identifier());
                builtIn.add(o.identifier());
            }
        }
    }

    /** Work a collaborator runs under the database lock. */
    @FunctionalInterface
    interface Guarded<T, E extends Exception> {
        T run() throws E;
    }

    <T, E extends Exception> T locked(Guarded<T, E> work) throws E {
        synchronized (lock) {
            return work.run();
        }
    }

    DatabaseFiles files() {
        return files;
    }

    DatabasePort networkPort() {
        return networkPort;
    }

    DatabaseLogs logs() {
        return logs;
    }

    DatabaseEvents events() {
        return events;
    }

    DatabaseCreation creation() {
        return creation;
    }

    DatabaseSchedules schedules() {
        return schedules;
    }

    /** The time zone of the clock. */
    ZoneId zone() {
        return config.clock().getZone();
    }

    /** The Notification Class object of a number, or {@code null}. Lock held. */
    NotificationClassObject notificationClass(long number) {
        return number < ObjectIdentifier.WILDCARD_INSTANCE && objects.get(ObjectIdentifier.of(
                ObjectType.NOTIFICATION_CLASS, (int) number)) instanceof NotificationClassObject c ? c : null;
    }

    /**
     * What the recipient lists accept; set once, before the first object.
     *
     * @param ports the port identifiers in the Port_Filter of a Notification Forwarder
     * @throws IllegalArgumentException when the rules refuse a recipient of the time master
     */
    void setRecipientRules(RecipientRules rules, List<Integer> ports) {
        this.recipientRules = Objects.requireNonNull(rules, "rules");
        this.ports = List.copyOf(ports);
        synchronized (lock) {
            if (device.timeMaster() != null) {
                device.timeMaster().check();
            }
        }
    }

    /** The settings of the time master, or {@code null}. */
    TimeMasterSettings.Values timeMaster() {
        synchronized (lock) {
            return device.timeMaster() == null ? null : device.timeMaster().values();
        }
    }

    /** For tests: another monotonic clock, for the objects that are added from now on. */
    void setNanoClock(LongSupplier nanos) {
        this.nanos = Objects.requireNonNull(nanos, "nanos");
    }

    void setListener(ChangeListener listener) {
        Objects.requireNonNull(listener, "listener");
        this.listener = new ChangeListener() {
            @Override
            public void changed(ObjectIdentifier object) {
                Set<ObjectIdentifier> others = schedules.objectChanged(object);
                listener.changed(object);
                watchers(object).forEach(listener::changed);
                logChanges(object);
                others.forEach(this::changed); // ends: a schedule writes no schedule and no calendar entry
            }

            @Override
            public void removed(ObjectIdentifier object) {
                Set<ObjectIdentifier> others = schedules.objectChanged(object);
                listener.removed(object);
                watchers(object).forEach(listener::changed);
                logChanges(object);
                others.forEach(this::changed);
            }

            /** The logs record the change. A log that logs another one sees its record at the next tick: this ends. */
            private void logChanges(ObjectIdentifier object) {
                for (ObjectIdentifier log : logs.objectChanged(object)) {
                    listener.changed(log);
                    watchers(log).forEach(listener::changed);
                }
            }
        };
    }

    /** Evaluates the Event Enrollment objects that watch {@code object}; those whose state changed. */
    private List<ObjectIdentifier> watchers(ObjectIdentifier object) {
        synchronized (lock) {
            if (enrollments.isEmpty()) {
                return List.of();
            }
            LocalDateTime now = clock.get();
            List<ObjectIdentifier> out = new ArrayList<>();
            for (ObjectIdentifier id : enrollments) {
                if (objects.get(id) instanceof EventEnrollmentObject e && e.watches(object) && e.evaluate(now)) {
                    eventsChanged(e);
                    out.add(id);
                }
            }
            return out;
        }
    }

    /** Whether the present value behind the events of {@code o} is only a placeholder after a restart. Lock held. */
    boolean waitsForValue(ServedObject o) {
        ServedObject measured = o instanceof EventEnrollmentObject e ? objects.get(e.monitoredObject()) : o;
        return measured instanceof PointObject p && p.spec.access() == LocalObject.Access.READ_ONLY && !p.valueKnown();
    }

    ObjectIdentifier deviceIdentifier() {
        return device.identifier();
    }

    // ---- objects ------------------------------------------------------------------------------------------------

    void add(LocalObject spec) {
        Objects.requireNonNull(spec, "object");
        synchronized (lock) {
            StateTransaction reserving = state == null ? null : state.pending; // a CreateObject being committed
            if (objects.containsKey(spec.identifier()) || spec.identifier().equals(device.identifier())
                    || reserving != null && reserving.reserves(spec.identifier())) {
                throw new IllegalArgumentException("object " + spec.identifier() + " already exists");
            }
            if (names.containsKey(spec.name()) || reserving != null && reserving.reserves(spec.name())) {
                throw new IllegalArgumentException("object name already used");
            }
            int reserved = reserving != null && reserving.creating() ? 1 : 0;
            if (objects.size() - builtIn.size() + reserved >= maxObjects) {
                throw new IllegalStateException("object database full (" + maxObjects + " objects)");
            }
            ServedObject added = served(spec);
            objects.put(spec.identifier(), added);
            if (added instanceof EventEnrollmentObject) {
                enrollments.add(added.identifier());
            } else if (added instanceof EventLogObject || added instanceof NotificationForwarderObject) {
                receivers.add(added.identifier());
            } else if (added instanceof ScheduleObject) {
                schedules.added(added.identifier());
            } else if (added instanceof TrendLogObject t && t.isCov()) {
                logs.added(added.identifier());
            }
            names.put(spec.name(), spec.identifier());
            device.incrementDatabaseRevision();
            if (state != null) {
                state.added(spec.identifier());
            }
        }
    }

    private ServedObject served(LocalObject spec) {
        if (spec.isFile()) {
            int max = spec.maxFileSize() < 0 ? maxFileSize : spec.maxFileSize();
            if (max > maxFileSize) {
                throw new IllegalArgumentException("file size above the server's limit (" + maxFileSize + " octets)");
            }
            if (spec.fileContent().length > max) {
                throw new IllegalArgumentException("file content longer than " + max + " octets");
            }
            return new FileObject(spec, max, clock.get());
        }
        if (spec.isTrendLog() || spec.isTrendLogMultiple()) {
            if (spec.bufferSize() > maxLogBufferSize) {
                throw new IllegalArgumentException("buffer size above the server's limit (" + maxLogBufferSize
                        + " records)");
            }
            if (spec.logInterval().isPresent()
                    && spec.logInterval().get().compareTo(java.time.Duration.ofSeconds(minLogIntervalSeconds)) < 0) {
                throw new IllegalArgumentException("log interval below the server's limit (" + minLogIntervalSeconds
                        + " s)");
            }
            spec.startTime().ifPresent(ServerValues::date); // year range checked before anything changes
            spec.stopTime().ifPresent(ServerValues::date);
            return new TrendLogObject(spec, new TrendLogObject.Rules(device.identifier(), minLogIntervalSeconds * 100L,
                    maxLogBufferSize, config.limits().maxLogMembers(), config.allowRemoteLogMembers()));
        }
        if (spec.isNotificationClass()) {
            return new NotificationClassObject(spec, recipientRules, config.limits().maxRecipientsPerClass());
        }
        if (spec.isEventEnrollment()) {
            return new EventEnrollmentObject(spec, device.identifier(), this::find, this::notificationClass);
        }
        if (spec.isEventLog()) {
            if (spec.bufferSize() > maxLogBufferSize) {
                throw new IllegalArgumentException("buffer size above the server's limit (" + maxLogBufferSize
                        + " records)");
            }
            spec.startTime().ifPresent(ServerValues::date); // year range checked before anything changes
            spec.stopTime().ifPresent(ServerValues::date);
            return new EventLogObject(spec, maxLogBufferSize);
        }
        if (spec.isAlertEnrollment()) {
            return new AlertEnrollmentObject(spec, device.identifier(), this::notificationClass);
        }
        if (spec.isNotificationForwarder()) {
            return new NotificationForwarderObject(spec, recipientRules, config.limits().maxRecipientsPerClass(),
                    ports, nanos);
        }
        if (spec.isCalendar()) {
            return new CalendarObject(spec, config.limits().maxScheduleEntries(), clock.get());
        }
        if (spec.isSchedule()) {
            return new ScheduleObject(spec, new ScheduleObject.Rules(device.identifier(),
                    config.limits().maxScheduleEntries(), config.limits().maxScheduleTargets(),
                    config.allowRemoteScheduleTargets()), schedules::calendar, clock.get());
        }
        return spec.isPoint() ? new PointObject(spec, this::notificationClass) : new ProprietaryObject(spec);
    }

    /** The value of a property the application added, or of the configuration of a schedule (local API). */
    BACnetValue addedProperty(ObjectIdentifier id, PropertyIdentifier property) {
        synchronized (lock) {
            ServedObject o = objects.get(Objects.requireNonNull(id, "object"));
            if (DatabaseSchedules.isConfiguration(o, Objects.requireNonNull(property, "property"))) {
                return o.read(property);
            }
            if (isTimeMaster(id, property)) {
                return device.read(property);
            }
            return withAdded(id, property).added().value(property);
        }
    }

    /** Whether the property is one of the time master in the Device object. Lock held. */
    private boolean isTimeMaster(ObjectIdentifier id, PropertyIdentifier property) {
        return isDevice(id) && device.isWritable(property);
    }

    /** Changes the configuration of a Schedule or a Calendar. Lock held. */
    private void configure(ServedObject o, PropertyIdentifier property, BACnetValue value) {
        PropertyReference ref = PropertyReference.of(property);
        try {
            if (o instanceof ScheduleObject s) {
                s.set(ref, value, clock.get());
            } else if (o instanceof CalendarObject c) {
                c.write(ref, value, clock.get());
            }
        } catch (PropertyException e) {
            if (o instanceof ScheduleObject s && property.equals(PropertyIdentifier.PRESENT_VALUE)
                    && !s.outOfService()) {
                throw new IllegalStateException(o.identifier() + " is in service: it calculates its value");
            }
            throw new IllegalArgumentException("value refused for " + property.name() + " of " + o.identifier() + ": "
                    + e.error());
        }
        localChange(o, scheduleFields(property));
    }

    /** The fields to store after a write of a property of a schedule: the value stays while it is out of service. */
    static DatabaseState.Field[] scheduleFields(PropertyIdentifier property) {
        DatabaseState.Field field = new DatabaseState.Field(property, 0);
        return property.equals(PropertyIdentifier.OUT_OF_SERVICE) ? new DatabaseState.Field[] {field,
            new DatabaseState.Field(PropertyIdentifier.PRESENT_VALUE, 0)} : new DatabaseState.Field[] {field};
    }

    /** Changes a property the application added (local API); COV subscribers are notified. */
    void setAddedProperty(ObjectIdentifier id, PropertyIdentifier property, BACnetValue value) {
        Objects.requireNonNull(value, "value");
        ObjectIdentifier changed;
        synchronized (lock) {
            ServedObject configured = objects.get(Objects.requireNonNull(id, "object"));
            if (DatabaseSchedules.isConfiguration(configured, Objects.requireNonNull(property, "property"))) {
                configure(configured, property, value);
                changed = id;
            } else if (isTimeMaster(id, property)) {
                try {
                    device.timeMaster().write(PropertyReference.of(property), value, true);
                } catch (PropertyException e) {
                    throw new IllegalArgumentException("value refused for " + property.name() + " of the Device object: "
                            + e.error());
                }
                localChange(device, new DatabaseState.Field(property, 0));
                changed = device.identifier();
            } else {
                ServedObject o = withAdded(id, property);
                o.added().set(property, value);
                localChange(o, new DatabaseState.Field(property, 0));
                changed = o.identifier();
            }
        }
        listener.changed(changed);
    }

    private ServedObject withAdded(ObjectIdentifier id, PropertyIdentifier property) {
        Objects.requireNonNull(property, "property");
        ObjectIdentifier target = resolve(Objects.requireNonNull(id, "object"));
        ServedObject o = target.equals(device.identifier()) ? device : objects.get(target);
        if (o == null) {
            throw new IllegalArgumentException("unknown object " + id);
        }
        if (!o.added().contains(property)) {
            throw new IllegalArgumentException(id + " has no added property " + property.value());
        }
        return o;
    }

    boolean remove(ObjectIdentifier id) {
        ServedObject removed;
        synchronized (lock) {
            if (builtIn.contains(id)) {
                return false; // the Network Port and its files belong to the server
            }
            removed = objects.remove(id);
            if (removed == null) {
                return false;
            }
            enrollments.remove(id);
            receivers.remove(id);
            schedules.removed(id);
            logs.removed(id);
            names.remove(removed.name());
            device.incrementDatabaseRevision();
            if (state != null) {
                state.removed(id);
            }
        }
        listener.removed(id);
        return true;
    }

    List<ObjectIdentifier> identifiers() {
        synchronized (lock) {
            return identifiersLocked();
        }
    }

    private List<ObjectIdentifier> identifiersLocked() {
        List<ObjectIdentifier> ids = new ArrayList<>(objects.size() + 1);
        ids.add(device.identifier());
        ids.addAll(objects.keySet());
        return ids;
    }

    int size() {
        synchronized (lock) {
            return objects.size() + 1;
        }
    }

    /** The Device instance 4194303 designates the local Device object. */
    ObjectIdentifier resolve(ObjectIdentifier requested) {
        if (requested.type().equals(ObjectType.DEVICE) && requested.instance() == ObjectIdentifier.WILDCARD_INSTANCE) {
            return device.identifier();
        }
        return requested;
    }

    /** The Device object and the Network Port with its files cannot be deleted. */
    boolean isProtected(ObjectIdentifier id) {
        synchronized (lock) {
            return isDevice(id) || builtIn.contains(id);
        }
    }

    /** Whether {@code id} designates the Device object (wildcard instance included). */
    boolean isDevice(ObjectIdentifier id) {
        return resolve(id).equals(device.identifier());
    }

    ServedObject find(ObjectIdentifier id) throws PropertyException {
        ObjectIdentifier resolved = resolve(id);
        if (resolved.equals(device.identifier())) {
            return device;
        }
        ServedObject o = objects.get(resolved);
        if (o == null) {
            throw PropertyException.unknownObject();
        }
        return o;
    }

    /** Whether an object with this identifier exists (wildcard device included). */
    boolean contains(ObjectIdentifier id) {
        synchronized (lock) {
            ObjectIdentifier resolved = resolve(id);
            return resolved.equals(device.identifier()) || objects.containsKey(resolved);
        }
    }

    /** The identifier of the object with this name (Who-Has), if any. */
    ObjectIdentifier findByName(String name) {
        synchronized (lock) {
            return names.get(name);
        }
    }

    /** The name of an object (Who-Has), or {@code null}. */
    String nameOf(ObjectIdentifier id) {
        synchronized (lock) {
            try {
                return find(id).name();
            } catch (PropertyException e) {
                return null;
            }
        }
    }

    // ---- reads --------------------------------------------------------------------------------------------------

    /** Whether the property of an existing object is an array. */
    boolean isArray(ObjectIdentifier id, PropertyIdentifier property) throws PropertyException {
        synchronized (lock) {
            return find(id).isArray(property);
        }
    }

    /** ReadProperty. */
    BACnetValue read(ObjectIdentifier id, PropertyReference ref) throws PropertyException {
        synchronized (lock) {
            return readLocked(find(id), ref);
        }
    }

    static BACnetValue readLocked(ServedObject o, PropertyReference ref) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!o.properties().contains(p)) {
            throw PropertyException.unknownProperty();
        }
        if (!o.readable(p)) {
            throw new PropertyException(ErrorClass.PROPERTY, ErrorCode.READ_ACCESS_DENIED);
        }
        BACnetValue whole = o.read(p);
        if (ref.arrayIndex().isEmpty()) {
            return whole;
        }
        if (!o.isArray(p)) {
            throw PropertyException.notAnArray();
        }
        List<BACnetValue> elements = ((BACnetValue.ValueList) whole).values();
        long index = ref.arrayIndex().getAsLong();
        if (index == 0) {
            return new BACnetValue.Unsigned(elements.size());
        }
        if (index > elements.size()) {
            throw PropertyException.invalidArrayIndex();
        }
        return elements.get((int) index - 1);
    }

    /**
     * ReadPropertyMultiple: one result per reference in request order, special identifiers ALL, REQUIRED and
     * OPTIONAL expanded (Property_List excluded), errors inline.
     */
    List<ObjectResults> readMultiple(List<ObjectReads> specs) {
        List<ObjectResults> groups = new ArrayList<>(specs.size());
        synchronized (lock) {
            for (ObjectReads spec : specs) {
                List<PropertyResult> out = new ArrayList<>();
                ServedObject o;
                try {
                    o = find(spec.object());
                } catch (PropertyException e) {
                    for (PropertyReference ref : spec.references()) {
                        out.add(PropertyResult.failure(spec.object(), ref, e.error()));
                    }
                    groups.add(new ObjectResults(spec.object(), out));
                    continue;
                }
                ObjectIdentifier id = o.identifier();
                for (PropertyReference ref : spec.references()) {
                    PropertyIdentifier p = ref.property();
                    boolean all = p.equals(PropertyIdentifier.ALL);
                    boolean required = p.equals(PropertyIdentifier.REQUIRED);
                    boolean optional = p.equals(PropertyIdentifier.OPTIONAL);
                    if (all || required || optional) {
                        for (PropertyIdentifier q : o.properties()) {
                            if (q.equals(PropertyIdentifier.PROPERTY_LIST)) {
                                continue;
                            }
                            boolean isOptional = o.isOptional(q);
                            if (all || (required && !isOptional) || (optional && isOptional)) {
                                PropertyReference r = PropertyReference.of(q);
                                out.add(o.readable(q) ? PropertyResult.success(id, r, o.read(q))
                                        : PropertyResult.failure(id, r, new BACnetError(ErrorClass.PROPERTY,
                                        ErrorCode.READ_ACCESS_DENIED)));
                            }
                        }
                        continue;
                    }
                    try {
                        out.add(PropertyResult.success(id, ref, readLocked(o, ref)));
                    } catch (PropertyException e) {
                        out.add(PropertyResult.failure(id, ref, e.error()));
                    }
                }
                groups.add(new ObjectResults(id, out));
            }
        }
        return groups;
    }

    // ---- writes from the network --------------------------------------------------------------------------------

    /**
     * WriteProperty, or one write of a WritePropertyMultiple, after the write policy permitted it. {@code priority} is
     * the raw value received or -1 when absent.
     */
    void write(ObjectIdentifier id, PropertyReference ref, BACnetValue value, long priority) throws PropertyException {
        ObjectIdentifier changed;
        DatabasePort.Deferred deferred;
        synchronized (lock) {
            ServedObject so = find(id);
            deferred = apply(so, ref, value, priority, clock.get());
            changed = so.identifier();
        }
        if (deferred != null) {
            deferred.run(); // calls application code
        }
        listener.changed(changed);
    }

    /**
     * Checks one network write on a private copy of its object; nothing changes. {@code true} when the write would be
     * accepted; {@code false} when the object has no private copy (the Network Port objects), so
     * the write cannot be checked in advance.
     *
     * @throws PropertyException with the error that the write would get
     */
    boolean trial(ObjectIdentifier id, PropertyReference ref, BACnetValue value, long priority)
            throws PropertyException {
        synchronized (lock) {
            ServedObject live = find(id);
            ServedObject copy = live.copy();
            if (copy == live) {
                return false;
            }
            apply(copy, ref, value, priority, clock.get());
            return true;
        }
    }

    /**
     * Checks and applies one network write to {@code so}, a served object or the private copy of one. Lock held.
     * Returns what is left to do after the lock is released (the Network Port only), or {@code null}.
     */
    DatabasePort.Deferred apply(ServedObject so, PropertyReference ref, BACnetValue value, long priority,
                                LocalDateTime now) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!so.properties().contains(p)) {
            throw PropertyException.unknownProperty();
        }
        if (so.added().contains(p)) {
            so.added().write(ref, value);
        } else if (so instanceof TrendLogObject t) {
            logs.write(t, ref, value, now);
        } else if (so instanceof NetworkPortObject np) {
            return networkPort.write(np, ref, value);
        } else if (so instanceof FileObject f) {
            if (!f.isWritable(p) || p.equals(PropertyIdentifier.FILE_SIZE) && builtIn.contains(f.identifier())) {
                throw PropertyException.writeAccessDenied(); // a certificate file changes through the Network Port only
            }
            if (ref.arrayIndex().isPresent()) {
                throw PropertyException.notAnArray();
            }
            if (p.equals(PropertyIdentifier.FILE_SIZE)) {
                f.writeSize(value, now);
            } else {
                f.writeArchive(value);
            }
        } else if (so instanceof EventEnrollmentObject e) {
            e.write(ref, value, now);
        } else if (so instanceof NotificationClassObject c) {
            c.write(ref, value);
        } else if (so instanceof EventLogObject l) {
            logs.write(l, ref, value, now);
        } else if (so instanceof AlertEnrollmentObject a) {
            a.write(ref, value);
        } else if (so instanceof NotificationForwarderObject f) {
            f.write(ref, value);
        } else if (so instanceof ScheduleObject s) {
            s.write(ref, value, now);
        } else if (so instanceof CalendarObject c) {
            c.write(ref, value, now);
        } else if (so instanceof DeviceObject d && d.isWritable(p)) {
            d.timeMaster().write(ref, value, false);
        } else if (!(so instanceof PointObject o)) {
            throw PropertyException.writeAccessDenied(); // nothing else in the Device object is writable
        } else {
            if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
                writePresentValue(o, ref, value, priority);
                o.evaluate(now);
            } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
                if (ref.arrayIndex().isPresent()) {
                    throw PropertyException.notAnArray();
                }
                if (!(value instanceof BACnetValue.Bool b)) {
                    throw PropertyException.invalidDatatype();
                }
                o.setOutOfService(b.value());
                o.evaluate(now);
            } else if (o.isEventWritable(p)) {
                if (ref.arrayIndex().isPresent()) {
                    throw PropertyException.notAnArray();
                }
                o.writeEventProperty(p, value, now);
            } else {
                // Object_Identifier and Object_Type above all (S-04), and every other property of the model.
                throw PropertyException.writeAccessDenied();
            }
        }
        return null;
    }

    /** Whether the request's target is the Network Port: it is not stored, its writes are applied directly. */
    boolean isNetworkPort(ObjectIdentifier id) {
        synchronized (lock) {
            ServedObject o = objects.get(resolve(id));
            return o instanceof NetworkPortObject || o instanceof RoutingPortObject;
        }
    }

    /** Records a change of the local API: it wins over a pending network change, and is stored later. Lock held. */
    void localChange(ServedObject o, DatabaseState.Field... fields) {
        if (state != null) {
            state.localChange(o, fields);
        }
    }

    /** The application gave a value: evaluates the events of the object, and has a new event state stored. Lock held. */
    private void given(PointObject o) {
        valueGiven(o);
        o.evaluate(clock.get());
        eventsChanged(o);
    }

    /** The value of {@code o} is not a placeholder any more, for the object and for what watches it. Lock held. */
    private void valueGiven(PointObject o) {
        o.valueGiven();
        if (objects.get(o.identifier()) != o) {
            return; // a private copy: nobody watches it
        }
        for (EventEnrollmentObject e : monitoring(o)) {
            e.events().valueGiven();
        }
    }

    private List<EventEnrollmentObject> monitoring(PointObject o) {
        List<EventEnrollmentObject> out = new ArrayList<>();
        for (ObjectIdentifier id : enrollments) {
            if (objects.get(id) instanceof EventEnrollmentObject e && e.monitoredObject().equals(o.identifier())) {
                out.add(e);
            }
        }
        return out;
    }

    /** Has the new records of a served Event Log stored later. Lock held. */
    void recordsChanged(EventLogObject log) {
        if (state != null) {
            state.recordsChanged(log);
        }
    }

    /** Has the new records of a served Trend Log stored later. Lock held. */
    void recordsChanged(TrendLogObject log) {
        if (state != null) {
            state.recordsChanged(log);
        }
    }

    /** The monotonic clock, in nanoseconds. */
    long nanoTime() {
        return nanos.getAsLong();
    }

    /** Has a new event state of a served object stored later. Lock held. */
    void eventsChanged(ServedObject o) {
        if (state != null) {
            state.eventsChanged(o);
        }
    }

    /**
     * The server's one-second tick: the trend logs that are due sample their properties, and points with an event
     * algorithm evaluate their time delay. Notifies the objects whose state changed.
     */
    void tick() {
        tick(clock.get());
    }

    void tick(LocalDateTime now) {
        DatabaseSchedules.Round round = new DatabaseSchedules.Round();
        Set<ObjectIdentifier> changed = round.changed();
        synchronized (lock) {
            schedules.tick(now, round); // first: what it writes is then seen by the logs and the events
            for (ServedObject so : objects.values()) {
                if (so instanceof TrendLogObject t) {
                    if (t.due(now) ? logs.sample(t, now) : t.isCov() && logs.sampleChange(t, now)) {
                        recordsChanged(t);
                        changed.add(t.identifier());
                    }
                } else if (so instanceof NotificationForwarderObject f) {
                    if (f.subscribers().expire()) {
                        localChange(f, new DatabaseState.Field(PropertyIdentifier.SUBSCRIBED_RECIPIENTS, 0));
                    }
                } else if (!(so instanceof ScheduleObject) && so.evaluate(now)) {
                    eventsChanged(so);
                    changed.add(so.identifier());
                }
            }
        }
        schedules.publish(round);
        for (ObjectIdentifier id : changed) {
            listener.changed(id);
        }
    }

    private void writePresentValue(PointObject o, PropertyReference ref, BACnetValue value, long priority)
            throws PropertyException {
        if (!o.presentValueWritable()) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        if (o.isCommandable()) {
            if (priority >= 0 && (priority < 1 || priority > 16)) {
                // Addendum 135-2020ci: an Error, not a Reject.
                throw new PropertyException(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE);
            }
            if (!(value instanceof BACnetValue.Null)) {
                check(o.spec, value);
            }
            o.command(value, priority < 0 ? 16 : (int) priority); // no priority = 16
        } else {
            // Not commandable: the priority is ignored (the standard allows it); NULL is not a valid value.
            if (value instanceof BACnetValue.Null) {
                throw PropertyException.invalidDatatype();
            }
            check(o.spec, value);
            o.setPresentValue(value);
            if (o.spec.isInput()) {
                valueGiven(o); // out of service: the network gives the value
            }
        }
    }

    private static void check(LocalObject spec, BACnetValue value) throws PropertyException {
        String bad = spec.checkPresentValue(value);
        if ("datatype".equals(bad)) {
            throw PropertyException.invalidDatatype();
        }
        if (bad != null) {
            throw PropertyException.valueOutOfRange();
        }
    }

    // ---- local API ----------------------------------------------------------------------------------------------

    PointObject point(ObjectIdentifier id) {
        ServedObject o = objects.get(Objects.requireNonNull(id, "object"));
        if (o == null) {
            throw new IllegalArgumentException("unknown object " + id);
        }
        if (!(o instanceof PointObject p)) {
            throw new IllegalArgumentException(id + " is not an analog, binary or multi-state object");
        }
        return p;
    }

    private static void checkLocal(LocalObject spec, BACnetValue value) {
        Objects.requireNonNull(value, "value");
        String bad = spec.checkPresentValue(value);
        if (bad != null) {
            throw new IllegalArgumentException("value has the wrong " + bad + " for " + spec.identifier());
        }
    }

    BACnetValue presentValue(ObjectIdentifier id) {
        synchronized (lock) {
            if (resolve(id).equals(device.identifier())) {
                throw new IllegalArgumentException("the Device object has no Present_Value");
            }
            ServedObject o = objects.get(id);
            return o instanceof ScheduleObject s ? s.presentValue()
                    : o instanceof CalendarObject c ? new BACnetValue.Bool(c.presentValue())
                    : point(id).effectivePresentValue();
        }
    }

    boolean outOfService(ObjectIdentifier id) {
        synchronized (lock) {
            ServedObject o = objects.get(id);
            return o instanceof NotificationForwarderObject f ? f.outOfService()
                    : o instanceof ScheduleObject s ? s.outOfService() : point(id).outOfService();
        }
    }

    void updatePresentValue(ObjectIdentifier id, BACnetValue value) {
        if (Objects.requireNonNull(id, "object").type().equals(ObjectType.SCHEDULE) && contains(id)) {
            setAddedProperty(id, PropertyIdentifier.PRESENT_VALUE, value);
            return;
        }
        synchronized (lock) {
            PointObject o = point(id);
            if (o.isCommandable()) {
                throw new IllegalStateException(id + " is commandable: use command(..)");
            }
            checkLocal(o.spec, value);
            if (o.spec.isInput()) {
                o.measure(value);
            } else {
                o.setPresentValue(value);
            }
            given(o);
            if (!o.spec.isInput() || !o.outOfService()) {
                localChange(o, new DatabaseState.Field(PropertyIdentifier.PRESENT_VALUE, 0));
            }
        }
        listener.changed(id);
    }

    void command(ObjectIdentifier id, BACnetValue value, Priority priority) {
        Objects.requireNonNull(priority, "priority");
        synchronized (lock) {
            PointObject o = point(id);
            if (!o.isCommandable()) {
                throw new IllegalStateException(id + " is not commandable");
            }
            if (!(Objects.requireNonNull(value, "value") instanceof BACnetValue.Null)) {
                checkLocal(o.spec, value);
            }
            o.command(value, priority.level());
            given(o);
            localChange(o, new DatabaseState.Field(PropertyIdentifier.PRIORITY_ARRAY, priority.level()));
        }
        listener.changed(id);
    }

    void setOutOfService(ObjectIdentifier id, boolean oos) {
        if (Objects.requireNonNull(id, "object").type().equals(ObjectType.SCHEDULE) && contains(id)) {
            setAddedProperty(id, PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Bool(oos));
            return;
        }
        synchronized (lock) {
            if (objects.get(Objects.requireNonNull(id, "object")) instanceof NotificationForwarderObject f) {
                f.setOutOfService(oos);
                localChange(f, new DatabaseState.Field(PropertyIdentifier.OUT_OF_SERVICE, 0));
                return;
            }
            PointObject o = point(id);
            o.setOutOfService(oos);
            o.evaluate(clock.get());
            eventsChanged(o);
            localChange(o, new DatabaseState.Field(PropertyIdentifier.OUT_OF_SERVICE, 0));
            if (o.spec.isInput()) { // coupling the input again changes Present_Value
                localChange(o, new DatabaseState.Field(PropertyIdentifier.PRESENT_VALUE, 0));
            }
        }
        listener.changed(id);
    }

    void setReliability(ObjectIdentifier id, int reliability) {
        if (reliability < 0 || reliability > 0xFFFF) {
            throw new IllegalArgumentException("reliability out of range 0..65535: " + reliability);
        }
        synchronized (lock) {
            PointObject o = point(id);
            o.setReliability(reliability);
            o.reliabilityGiven();
            monitoring(o).forEach(e -> e.events().reliabilityGiven());
            o.evaluate(clock.get());
            eventsChanged(o);
        }
        listener.changed(id);
    }

    /** Feedback_Value of an output with the command-failure algorithm (local API). */
    void updateFeedbackValue(ObjectIdentifier id, BACnetValue value) {
        Objects.requireNonNull(value, "value");
        synchronized (lock) {
            PointObject o = point(id);
            o.feedback(value);
            o.evaluate(clock.get());
            eventsChanged(o);
        }
        listener.changed(id);
    }

    void setOverridden(ObjectIdentifier id, boolean overridden) {
        synchronized (lock) {
            point(id).setOverridden(overridden);
        }
        listener.changed(id);
    }

    // ---- COV ----------------------------------------------------------------------------------------------------

    /**
     * Checks that a COV subscription is possible: the object exists and is not the Device object; for
     * SubscribeCOVProperty, the property exists and the array index applies.
     */
    ObjectIdentifier checkCovTarget(ObjectIdentifier id, PropertyReference property) throws PropertyException {
        synchronized (lock) {
            ServedObject o = find(id);
            if (!(o instanceof PointObject)) {
                throw new PropertyException(ErrorClass.OBJECT, ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED);
            }
            if (property != null) {
                readLocked(o, property);
            }
            return o.identifier();
        }
    }

    /**
     * The values a subscription compares: the monitored property ({@code null} = Present_Value) and Status_Flags, or
     * {@code null} if the object or the property is gone.
     */
    CovSnapshot covSnapshot(ObjectIdentifier id, PropertyReference property) {
        synchronized (lock) {
            if (!(objects.get(id) instanceof PointObject o)) {
                return null;
            }
            BACnetValue value;
            try {
                value = property == null ? o.effectivePresentValue() : readLocked(o, property);
            } catch (PropertyException e) {
                return null;
            }
            return new CovSnapshot(value, o.statusFlags(), o.spec.isAnalog() ? o.spec.covIncrement() : 0f);
        }
    }

}
