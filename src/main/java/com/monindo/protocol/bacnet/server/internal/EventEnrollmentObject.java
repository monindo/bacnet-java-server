package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.ChangeOfReliabilityNotification;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.FaultParameter;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * An Event Enrollment object: the event algorithm of its Event_Parameters on a property of another object of this
 * server, with an event state of its own. When it cannot read the property, or the datatype is wrong, its Reliability
 * is configuration-error. Accessed under the {@link ObjectDatabase} lock.
 */
final class EventEnrollmentObject implements ServedObject, EventStateMachine.Subject, EnrollmentAlgorithm.Source {

    /** Reads a property of the served objects, as a client does. */
    @FunctionalInterface
    interface Reader {
        ServedObject find(ObjectIdentifier object) throws PropertyException;
    }

    final LocalObject spec;
    private final Reader reader;
    private final ObjectIdentifier device;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final EventStateMachine events;
    private DeviceObjectPropertyReference monitored;
    private EventParameter parameters;
    private EnrollmentAlgorithm algorithm;
    private FaultParameter faultParameters;
    private long timeDelayNormal;

    /**
     * @param device the server's own Device object
     * @throws IllegalArgumentException when a reference names another device, or a parameter is not valid
     */
    EventEnrollmentObject(LocalObject spec, ObjectIdentifier device, Reader reader,
                          LongFunction<NotificationClassObject> classes) {
        this.spec = spec;
        this.device = device;
        this.reader = reader;
        this.added = new AddedProperties(spec.addedProperties());
        this.monitored = local(spec.monitored().orElseThrow());
        this.timeDelayNormal = spec.timeDelayNormal().orElse(-1);
        this.events = new EventStateMachine(this, spec.eventReporting().orElseThrow(), classes);
        this.faultParameters = spec.faultParameters().orElse(null);
        if (faultParameters != null) {
            checkFault(faultParameters);
        }
        use(spec.eventParameters().orElseThrow());
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.EVENT_TYPE, PropertyIdentifier.NOTIFY_TYPE, PropertyIdentifier.EVENT_PARAMETERS,
                PropertyIdentifier.OBJECT_PROPERTY_REFERENCE, PropertyIdentifier.EVENT_STATE,
                PropertyIdentifier.EVENT_ENABLE, PropertyIdentifier.ACKED_TRANSITIONS,
                PropertyIdentifier.NOTIFICATION_CLASS, PropertyIdentifier.EVENT_TIME_STAMPS,
                PropertyIdentifier.EVENT_DETECTION_ENABLE, PropertyIdentifier.STATUS_FLAGS,
                PropertyIdentifier.RELIABILITY));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        if (timeDelayNormal >= 0) {
            p.add(PropertyIdentifier.TIME_DELAY_NORMAL);
        }
        if (faultParameters != null) {
            p.add(PropertyIdentifier.FAULT_TYPE);
            p.add(PropertyIdentifier.FAULT_PARAMETERS);
        }
        this.properties = added.after(p);
    }

    private EventEnrollmentObject(EventEnrollmentObject o) {
        this.spec = o.spec;
        this.device = o.device;
        this.reader = o.reader;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.monitored = o.monitored;
        this.faultParameters = o.faultParameters;
        this.timeDelayNormal = o.timeDelayNormal;
        this.events = new EventStateMachine(o.events, this);
        use(o.parameters());
        algorithm.memory(o.algorithm.memory());
    }

    private EventParameter parameters() {
        return algorithm.parameters(parameters);
    }

    /** Whether a transition changed Event_Parameters since the last call. */
    boolean takeParametersChanged() {
        EventParameter now = parameters();
        boolean changed = !now.equals(parameters);
        parameters = now;
        return changed;
    }

    /** Starts the algorithm of {@code p}. */
    private void use(EventParameter p) {
        EnrollmentAlgorithm.references(p).forEach(this::local);
        this.algorithm = EnrollmentAlgorithm.of(p, this);
        this.parameters = p;
    }

    private void checkFault(FaultParameter p) {
        EventAlgorithms.check(p);
        if (p instanceof FaultParameter.OfFaultStatusFlags f) {
            local(f.value().statusFlagsReference());
        }
    }

    /** Refuses a reference to another device, which this server does not read, and to an Event Enrollment. */
    private DeviceObjectPropertyReference local(DeviceObjectPropertyReference r) {
        if (r.deviceIdentifier().isPresent() && !r.deviceIdentifier().get().equals(device)) {
            throw new IllegalArgumentException("a reference to another device: " + r.deviceIdentifier().get());
        }
        if (r.objectIdentifier().type().equals(ObjectType.EVENT_ENROLLMENT)) {
            throw new IllegalArgumentException("an Event Enrollment cannot watch " + r.objectIdentifier());
        }
        return r;
    }

    @Override
    public ServedObject copy() {
        return new EventEnrollmentObject(this);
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
    public EventStateMachine events() {
        return events;
    }

    @Override
    public List<PropertyIdentifier> properties() {
        return properties;
    }

    @Override
    public boolean isOptional(PropertyIdentifier p) {
        return added.contains(p) || p.equals(PropertyIdentifier.DESCRIPTION)
                || p.equals(PropertyIdentifier.FAULT_TYPE) || p.equals(PropertyIdentifier.FAULT_PARAMETERS);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || p.equals(PropertyIdentifier.PROPERTY_LIST)
                || p.equals(PropertyIdentifier.EVENT_TIME_STAMPS);
    }

    /** The object that the enrollment monitors. */
    ObjectIdentifier monitoredObject() {
        return monitored.objectIdentifier();
    }

    /** Whether a change of {@code object} can change the state of this one. */
    boolean watches(ObjectIdentifier object) {
        return object.equals(monitored.objectIdentifier())
                || EnrollmentAlgorithm.references(parameters).stream().anyMatch(r -> r.objectIdentifier().equals(object))
                || faultParameters instanceof FaultParameter.OfFaultStatusFlags f
                && f.value().statusFlagsReference().objectIdentifier().equals(object);
    }

    // ---- what the algorithms read -------------------------------------------------------------------------------

    @Override
    public BACnetValue value() throws PropertyException {
        return value(monitored);
    }

    @Override
    public BACnetValue value(DeviceObjectPropertyReference r) throws PropertyException {
        PropertyReference p = r.propertyArrayIndex().isPresent()
                ? PropertyReference.of(r.propertyIdentifier(), r.propertyArrayIndex().get())
                : PropertyReference.of(r.propertyIdentifier());
        return ObjectDatabase.readLocked(find(r.objectIdentifier()), p);
    }

    /** An object to read. Never an Event Enrollment: two that watch each other would read without end. */
    private ServedObject find(ObjectIdentifier object) throws PropertyException {
        if (object.type().equals(ObjectType.EVENT_ENROLLMENT)) {
            throw PropertyException.valueOutOfRange();
        }
        return reader.find(object);
    }

    /** A property of the monitored object, or {@code null} when it has none that can be sent in one value. */
    private BACnetValue ofMonitored(PropertyIdentifier p) {
        try {
            BACnetValue v = ObjectDatabase.readLocked(find(monitored.objectIdentifier()), PropertyReference.of(p));
            return v instanceof BACnetValue.ValueList ? null : v;
        } catch (PropertyException e) {
            return null;
        }
    }

    @Override
    public Optional<BACnetValue> presentValue() {
        return Optional.ofNullable(ofMonitored(PropertyIdentifier.PRESENT_VALUE));
    }

    @Override
    public DeviceObjectPropertyReference reference() {
        return monitored;
    }

    @Override
    public long totalRecordCount() throws PropertyException {
        if (monitored.propertyIdentifier().equals(PropertyIdentifier.LOG_BUFFER)) {
            ServedObject log = find(monitored.objectIdentifier());
            if (log instanceof TrendLogObject t) {
                return t.totalRecordCount();
            }
            if (log instanceof EventLogObject e) {
                return e.totalRecordCount();
            }
        }
        throw PropertyException.invalidDatatype();
    }

    // ---- what the event state needs -----------------------------------------------------------------------------

    /** The monitored object goes first: with a fault there, the enrollment has nothing to compare. */
    @Override
    public long reliabilityValue() {
        try {
            algorithm.read();
            if (ofMonitored(PropertyIdentifier.RELIABILITY) instanceof BACnetValue.Enumerated r && r.value() != 0) {
                return EventAlgorithms.MONITORED_OBJECT_FAULT;
            }
            return faultParameters == null ? 0 : EventAlgorithms.fault(faultParameters, this);
        } catch (PropertyException e) {
            return EventAlgorithms.CONFIGURATION_ERROR;
        }
    }

    /** A fault waits when it comes from a point whose reliability, or measured value, is not known yet. */
    @Override
    public boolean waitsAfterRestart(long fault) {
        try {
            return reliabilityValue() != fault && find(monitored.objectIdentifier()) instanceof PointObject p
                    && !(isFaultOfValue(fault) ? p.valueKnown() || !p.spec.isInput() : p.reliabilityKnown());
        } catch (PropertyException e) {
            return false; // the monitored object is gone: that is a fault of its own
        }
    }

    @Override
    public boolean isFaultOfValue(long fault) {
        return fault != EventAlgorithms.MONITORED_OBJECT_FAULT;
    }

    /** The status flags of the monitored object. */
    @Override
    public StatusFlags flags() {
        return ofMonitored(PropertyIdentifier.STATUS_FLAGS) instanceof BACnetValue.BitString b && b.length() == 4
                ? new StatusFlags(b.get(0), b.get(1), b.get(2), b.get(3)) : new StatusFlags(false, false, false, false);
    }

    @Override
    public NotificationParameters faultValues() {
        List<PropertyValue> values = new ArrayList<>();
        values.add(value(PropertyIdentifier.OBJECT_PROPERTY_REFERENCE,
                DeviceObjectPropertyReference.TYPE.encode(monitored)));
        for (PropertyIdentifier p : new LinkedHashSet<>(List.of(monitored.propertyIdentifier(),
                PropertyIdentifier.RELIABILITY, PropertyIdentifier.STATUS_FLAGS))) {
            BACnetValue v = ofMonitored(p);
            if (v != null) {
                values.add(value(p, v));
            }
        }
        return new NotificationParameters.OfChangeOfReliability(new ChangeOfReliabilityNotification(
                reliabilityValue(), new StatusFlags(inAlarm(), true, false, false), values));
    }

    private static PropertyValue value(PropertyIdentifier p, BACnetValue v) {
        return new PropertyValue(PropertyReference.of(p), v, null);
    }

    private boolean inAlarm() {
        return !events.state().equals(EventState.NORMAL);
    }

    /** The application does not set the state of an enrollment. */
    @Override
    public NotificationParameters forcedValues() {
        return null;
    }

    @Override
    public EventAlgorithm algorithm() {
        return algorithm;
    }

    @Override
    public long timeDelayNormal() {
        return timeDelayNormal;
    }

    // ---- properties -----------------------------------------------------------------------------------------------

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
        } else if (p.equals(PropertyIdentifier.EVENT_TYPE)) {
            return new BACnetValue.Enumerated(algorithm.type().value());
        } else if (p.equals(PropertyIdentifier.EVENT_PARAMETERS)) {
            return EventParameter.TYPE.encode(parameters());
        } else if (p.equals(PropertyIdentifier.OBJECT_PROPERTY_REFERENCE)) {
            return DeviceObjectPropertyReference.TYPE.encode(monitored);
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(inAlarm(), reliability() != 0, false, false);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(reliability());
        } else if (p.equals(PropertyIdentifier.TIME_DELAY_NORMAL)) {
            return new BACnetValue.Unsigned(timeDelayNormal);
        } else if (p.equals(PropertyIdentifier.FAULT_TYPE)) {
            return new BACnetValue.Enumerated(faultType());
        } else if (p.equals(PropertyIdentifier.FAULT_PARAMETERS)) {
            return FaultParameter.TYPE.encode(faultParameters);
        }
        BACnetValue event = events.read(p);
        if (event != null) {
            return event;
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** Reliability as a client reads it: no-fault-detected while the object detects nothing. */
    private long reliability() {
        return events.detects() ? reliabilityValue() : 0;
    }

    /** The BACnetFaultType of the fault parameters: the number of the alternative. */
    private int faultType() {
        return switch (faultParameters) {
            case FaultParameter.OfFaultCharacterstring c -> 1;
            case FaultParameter.OfFaultState s -> 4;
            case FaultParameter.OfFaultStatusFlags f -> 5;
            case FaultParameter.OfFaultOutOfRange r -> 6;
            default -> 0;
        };
    }

    /** The properties that a permitted write changes. */
    boolean isWritable(PropertyIdentifier p) {
        return EventStateMachine.isWritable(p) || p.equals(PropertyIdentifier.EVENT_PARAMETERS)
                || p.equals(PropertyIdentifier.OBJECT_PROPERTY_REFERENCE)
                || p.equals(PropertyIdentifier.FAULT_PARAMETERS) && faultParameters != null
                || p.equals(PropertyIdentifier.TIME_DELAY_NORMAL) && timeDelayNormal >= 0;
    }

    /**
     * Writes one of the properties of {@link #isWritable}, then runs the algorithms again.
     *
     * @throws PropertyException the datatype or the range is wrong, the server does not have the algorithm, or a
     *                           reference names another device
     */
    void write(PropertyReference ref, BACnetValue value, LocalDateTime now) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        if (EventStateMachine.isWritable(p)) {
            events.write(p, value);
        } else {
            try {
                if (p.equals(PropertyIdentifier.EVENT_PARAMETERS)) {
                    use(EventParameter.TYPE.decode(value));
                } else if (p.equals(PropertyIdentifier.OBJECT_PROPERTY_REFERENCE)) {
                    monitored = local(DeviceObjectPropertyReference.TYPE.decode(value));
                    use(parameters); // what the algorithm compares with starts again
                } else if (p.equals(PropertyIdentifier.FAULT_PARAMETERS)) {
                    FaultParameter f = FaultParameter.TYPE.decode(value);
                    checkFault(f);
                    faultParameters = f;
                } else {
                    timeDelayNormal = ServerValues.unsigned(value, LocalObject.OutOfRange.MAX_TIME_DELAY);
                }
            } catch (BACnetProtocolException e) {
                throw PropertyException.invalidDatatype();
            } catch (IllegalArgumentException e) {
                throw PropertyException.valueOutOfRange();
            }
            events.clearPending();
        }
        events.evaluate(now);
    }
}
