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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The server's objects: the Device object, the application's points, File and Trend Log objects, and the value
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
                     LocalObject.EventReporting reporting) {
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
    private final DatabaseFiles files = new DatabaseFiles(this);
    private final DatabasePort networkPort;
    private final DatabaseLogs logs = new DatabaseLogs(this);
    private final DatabaseEvents events = new DatabaseEvents(this);
    private final DatabaseCreation creation = new DatabaseCreation(this);
    /** Built-in objects (the port and its files): outside the object limit, never removed or deleted. */
    final Set<ObjectIdentifier> builtIn = new HashSet<>();
    final ServerConfig config;
    /** What is to be stored; {@code null} without a state store, and until the stored states are loaded. Lock held. */
    DatabaseState state;

    ObjectDatabase(ServerConfig config) {
        this(config, LocalDateTime::now);
    }

    /** {@code clock}: the local date and time of file modifications, log records and event time stamps. */
    ObjectDatabase(ServerConfig config, Supplier<LocalDateTime> clock) {
        this.maxObjects = config.limits().maxObjects();
        this.maxFileSize = config.limits().maxFileSize();
        this.maxLogBufferSize = config.limits().maxLogBufferSize();
        this.minLogIntervalSeconds = config.limits().minLogIntervalSeconds();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = config;
        this.device = new DeviceObject(config, this::identifiersLocked);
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

    void setListener(ChangeListener listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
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
            objects.put(spec.identifier(), served(spec));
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
        if (spec.isTrendLog()) {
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
            return new TrendLogObject(spec, minLogIntervalSeconds * 100L, maxLogBufferSize);
        }
        return spec.isPoint() ? new PointObject(spec) : new ProprietaryObject(spec);
    }

    /** The value of a property the application added (local API). */
    BACnetValue addedProperty(ObjectIdentifier id, PropertyIdentifier property) {
        synchronized (lock) {
            return withAdded(id, property).added().value(property);
        }
    }

    /** Changes a property the application added (local API); COV subscribers are notified. */
    void setAddedProperty(ObjectIdentifier id, PropertyIdentifier property, BACnetValue value) {
        Objects.requireNonNull(value, "value");
        ObjectIdentifier changed;
        synchronized (lock) {
            ServedObject o = withAdded(id, property);
            o.added().set(property, value);
            localChange(o, new DatabaseState.Field(property, 0));
            changed = o.identifier();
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
     * accepted; {@code false} when the object has no private copy (the Device object and the Network Port objects), so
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
            if (!f.isWritable(p)) {
                throw PropertyException.writeAccessDenied();
            }
            if (ref.arrayIndex().isPresent()) {
                throw PropertyException.notAnArray();
            }
            f.writeArchive(value);
        } else if (!(so instanceof PointObject o)) {
            throw PropertyException.writeAccessDenied(); // nothing in the Device object is writable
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

    /**
     * The server's one-second tick: polled Trend Logs that are due sample their property, and analog points with the
     * out-of-range algorithm evaluate their Time_Delay. Notifies the objects whose state changed.
     */
    void tick() {
        tick(clock.get());
    }

    void tick(LocalDateTime now) {
        List<ObjectIdentifier> changed = new ArrayList<>();
        synchronized (lock) {
            for (ServedObject so : objects.values()) {
                if (so instanceof TrendLogObject t) {
                    if (t.due(now)) {
                        logs.sample(t, now);
                        changed.add(t.identifier());
                    }
                } else if (so instanceof PointObject o && o.evaluate(now)) {
                    changed.add(o.identifier());
                }
            }
        }
        for (ObjectIdentifier id : changed) {
            listener.changed(id);
        }
    }

    private static void writePresentValue(PointObject o, PropertyReference ref, BACnetValue value, long priority)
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
            return point(id).effectivePresentValue();
        }
    }

    boolean outOfService(ObjectIdentifier id) {
        synchronized (lock) {
            return point(id).outOfService();
        }
    }

    void updatePresentValue(ObjectIdentifier id, BACnetValue value) {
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
            o.evaluate(clock.get());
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
            o.evaluate(clock.get());
            localChange(o, new DatabaseState.Field(PropertyIdentifier.PRIORITY_ARRAY, priority.level()));
        }
        listener.changed(id);
    }

    void setOutOfService(ObjectIdentifier id, boolean oos) {
        synchronized (lock) {
            PointObject o = point(id);
            o.setOutOfService(oos);
            o.evaluate(clock.get());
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
            point(id).setReliability(reliability);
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
