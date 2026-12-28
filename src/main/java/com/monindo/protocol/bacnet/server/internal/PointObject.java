package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.type.ChangeOfReliabilityNotification;
import com.monindo.protocol.bacnet.type.ChangeOfStateNotification;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.PropertyStates;
import com.monindo.protocol.bacnet.type.StatusFlags;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * State of one analog, binary or multi-state object, with its property model from the
 * standard. Not thread-safe: the {@link ObjectDatabase} lock guards every access.
 *
 * <p>An object built with {@link LocalObject.EventReporting} also has the event-reporting properties, kept by an
 * {@link EventStateMachine}. An object built with an event algorithm also has its parameters, kept by a
 * {@link PointAlgorithm}.
 */
final class PointObject implements ServedObject, EventStateMachine.Subject {

    /** Properties classified "O" in the property model; every other property present is required (R, W or C). */
    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.RELIABILITY,
            PropertyIdentifier.DESCRIPTION, PropertyIdentifier.MIN_PRES_VALUE, PropertyIdentifier.MAX_PRES_VALUE,
            PropertyIdentifier.ACTIVE_TEXT, PropertyIdentifier.INACTIVE_TEXT, PropertyIdentifier.STATE_TEXT,
            PropertyIdentifier.EVENT_ENABLE, PropertyIdentifier.ACKED_TRANSITIONS, PropertyIdentifier.NOTIFY_TYPE,
            PropertyIdentifier.EVENT_TIME_STAMPS, PropertyIdentifier.NOTIFICATION_CLASS,
            PropertyIdentifier.EVENT_DETECTION_ENABLE, PropertyIdentifier.FEEDBACK_VALUE);

    private static final Set<PropertyIdentifier> ARRAYS = Set.of(PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.PRIORITY_ARRAY, PropertyIdentifier.STATE_TEXT, PropertyIdentifier.EVENT_TIME_STAMPS);

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    /** Present_Value of a non-commandable object (an input's network value while out of service). */
    private BACnetValue presentValue;
    /** The value an input measures (applied when it is not out of service). */
    private BACnetValue measuredValue;
    /** Priority array slots 1..16 (index 0..15); {@code null} = NULL. Commandable objects only. */
    private final BACnetValue[] priorityArray;
    private boolean outOfService;
    private int reliability;
    private boolean overridden;
    /** The present value, or the reliability, was given since the object was made: it is not a placeholder. */
    private boolean valueKnown;
    private boolean reliabilityKnown;
    /** The event reporting, or {@code null} without {@code spec.eventReporting()}. */
    private final EventStateMachine events;
    /** The event algorithm with its parameters, or {@code null}: the application sets the event state. */
    private final PointAlgorithm algorithm;

    /** A point that no Notification Class object applies to. */
    PointObject(LocalObject spec) {
        this(spec, number -> null);
    }

    /** @param classes the Notification Class object of a number, or {@code null} */
    PointObject(LocalObject spec, LongFunction<NotificationClassObject> classes) {
        this.spec = spec;
        this.presentValue = spec.presentValue();
        this.measuredValue = spec.presentValue();
        this.priorityArray = spec.access() == LocalObject.Access.COMMANDABLE ? new BACnetValue[16] : null;
        this.added = new AddedProperties(spec.addedProperties());
        this.properties = added.after(buildPropertyList(spec));
        this.events = spec.eventReporting().map(r -> new EventStateMachine(this, r, classes)).orElse(null);
        this.algorithm = PointAlgorithm.of(this);
    }

    private PointObject(PointObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.presentValue = o.presentValue;
        this.measuredValue = o.measuredValue;
        this.priorityArray = o.priorityArray == null ? null : o.priorityArray.clone();
        this.outOfService = o.outOfService;
        this.reliability = o.reliability;
        this.overridden = o.overridden;
        this.valueKnown = o.valueKnown;
        this.reliabilityKnown = o.reliabilityKnown;
        this.events = o.events == null ? null : new EventStateMachine(o.events, this);
        this.algorithm = o.algorithm == null ? null : o.algorithm.copy(this);
    }

    @Override
    public ServedObject copy() {
        return new PointObject(this);
    }

    /** The application gave the value, or the network gave it to an object that is out of service. */
    void valueGiven() {
        valueKnown = true;
        if (events != null) {
            events.valueGiven();
        }
    }

    /** The application gave the reliability. */
    void reliabilityGiven() {
        reliabilityKnown = true;
        if (events != null) {
            events.reliabilityGiven();
        }
    }

    /** Whether the present value is only the one that the object was made with. */
    boolean valueKnown() {
        return valueKnown;
    }

    /** Whether the application can still tell that the object has a fault. */
    boolean reliabilityKnown() {
        return valueKnown || reliabilityKnown;
    }

    @Override
    public boolean waitsAfterRestart(long fault) {
        return reliabilityValue() != fault && !(isFaultOfValue(fault) ? valueKnown : reliabilityKnown());
    }

    @Override
    public boolean isFaultOfValue(long fault) {
        return fault == EventAlgorithms.MULTI_STATE_FAULT && spec.changeOfState().isPresent();
    }

    /** The command in a priority-array slot (1..16) of a commandable object, NULL when empty. */
    BACnetValue slot(int priority) {
        BACnetValue v = priorityArray[priority - 1];
        return v == null ? BACnetValue.Null.INSTANCE : v;
    }

    static List<PropertyIdentifier> buildPropertyList(LocalObject spec) {
        List<PropertyIdentifier> p = new ArrayList<>();
        p.add(PropertyIdentifier.OBJECT_IDENTIFIER);
        p.add(PropertyIdentifier.OBJECT_NAME);
        p.add(PropertyIdentifier.OBJECT_TYPE);
        p.add(PropertyIdentifier.PROPERTY_LIST);
        p.add(PropertyIdentifier.PRESENT_VALUE);
        p.add(PropertyIdentifier.STATUS_FLAGS);
        p.add(PropertyIdentifier.EVENT_STATE);
        p.add(PropertyIdentifier.OUT_OF_SERVICE);
        p.add(PropertyIdentifier.RELIABILITY);
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        if (spec.isAnalog()) {
            p.add(PropertyIdentifier.UNITS);
            if (spec.minPresValue().isPresent()) {
                p.add(PropertyIdentifier.MIN_PRES_VALUE);
                p.add(PropertyIdentifier.MAX_PRES_VALUE);
            }
            p.add(PropertyIdentifier.COV_INCREMENT);
        }
        if (spec.isBinary()) {
            if (!spec.type().equals(com.monindo.protocol.bacnet.ObjectType.BINARY_VALUE)) {
                p.add(PropertyIdentifier.POLARITY);
            }
            if (spec.activeText().isPresent()) {
                p.add(PropertyIdentifier.INACTIVE_TEXT);
                p.add(PropertyIdentifier.ACTIVE_TEXT);
            }
        }
        if (spec.isMultiState()) {
            p.add(PropertyIdentifier.NUMBER_OF_STATES);
            if (!spec.stateText().isEmpty()) {
                p.add(PropertyIdentifier.STATE_TEXT);
            }
        }
        if (spec.access() == LocalObject.Access.COMMANDABLE) {
            p.add(PropertyIdentifier.PRIORITY_ARRAY);
            p.add(PropertyIdentifier.RELINQUISH_DEFAULT);
            p.add(PropertyIdentifier.CURRENT_COMMAND_PRIORITY);
        }
        if (spec.eventReporting().isPresent()) {
            p.add(PropertyIdentifier.EVENT_ENABLE);
            p.add(PropertyIdentifier.ACKED_TRANSITIONS);
            p.add(PropertyIdentifier.NOTIFY_TYPE);
            p.add(PropertyIdentifier.EVENT_TIME_STAMPS);
            p.add(PropertyIdentifier.NOTIFICATION_CLASS);
            p.add(PropertyIdentifier.EVENT_DETECTION_ENABLE);
            if (spec.outOfRange().isPresent()) {
                p.add(PropertyIdentifier.HIGH_LIMIT);
                p.add(PropertyIdentifier.LOW_LIMIT);
                p.add(PropertyIdentifier.DEADBAND);
                p.add(PropertyIdentifier.LIMIT_ENABLE);
                p.add(PropertyIdentifier.TIME_DELAY);
            } else if (spec.changeOfState().isPresent()) {
                if (spec.isBinary()) {
                    p.add(PropertyIdentifier.ALARM_VALUE);
                } else {
                    p.add(PropertyIdentifier.ALARM_VALUES);
                    p.add(PropertyIdentifier.FAULT_VALUES);
                }
                p.add(PropertyIdentifier.TIME_DELAY);
            } else if (spec.commandFailureTimeDelay().isPresent()) {
                p.add(PropertyIdentifier.FEEDBACK_VALUE);
                p.add(PropertyIdentifier.TIME_DELAY);
            }
            if (spec.timeDelayNormal().isPresent()) {
                p.add(PropertyIdentifier.TIME_DELAY_NORMAL);
            }
        }
        return p;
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
        return added.isArray(property) || ARRAYS.contains(property);
    }

    boolean isCommandable() {
        return priorityArray != null;
    }

    /** Present_Value: the highest-priority command, else Relinquish_Default. */
    BACnetValue effectivePresentValue() {
        if (priorityArray != null) {
            for (BACnetValue v : priorityArray) {
                if (v != null) {
                    return v;
                }
            }
            return spec.relinquishDefault().orElseThrow();
        }
        return presentValue;
    }

    /** Current_Command_Priority: the active slot (1..16), or 0 when every slot is NULL. */
    int currentCommandPriority() {
        if (priorityArray != null) {
            for (int i = 0; i < priorityArray.length; i++) {
                if (priorityArray[i] != null) {
                    return i + 1;
                }
            }
        }
        return 0;
    }

    /** Status_Flags {in-alarm, fault, overridden, out-of-service}; in-alarm: Event_State not normal. */
    BACnetValue.BitString statusFlags() {
        return new BACnetValue.BitString(!eventState().equals(EventState.NORMAL), reliabilityValue() != 0, overridden,
                outOfService);
    }

    boolean outOfService() {
        return outOfService;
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
        } else if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            return effectivePresentValue();
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return statusFlags();
        } else if (p.equals(PropertyIdentifier.EVENT_STATE)) {
            return new BACnetValue.Enumerated(eventState().value());
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            return new BACnetValue.Bool(outOfService);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(reliabilityValue());
        } else if (p.equals(PropertyIdentifier.DESCRIPTION)) {
            return BACnetValue.CharacterString.of(spec.description().orElseThrow());
        } else if (p.equals(PropertyIdentifier.UNITS)) {
            return new BACnetValue.Enumerated(spec.units());
        } else if (p.equals(PropertyIdentifier.MIN_PRES_VALUE)) {
            return new BACnetValue.Real(spec.minPresValue().orElseThrow());
        } else if (p.equals(PropertyIdentifier.MAX_PRES_VALUE)) {
            return new BACnetValue.Real(spec.maxPresValue().orElseThrow());
        } else if (p.equals(PropertyIdentifier.COV_INCREMENT)) {
            return new BACnetValue.Real(spec.covIncrement());
        } else if (p.equals(PropertyIdentifier.POLARITY)) {
            return new BACnetValue.Enumerated(spec.reversePolarity() ? 1 : 0);
        } else if (p.equals(PropertyIdentifier.ACTIVE_TEXT)) {
            return BACnetValue.CharacterString.of(spec.activeText().orElseThrow());
        } else if (p.equals(PropertyIdentifier.INACTIVE_TEXT)) {
            return BACnetValue.CharacterString.of(spec.inactiveText().orElseThrow());
        } else if (p.equals(PropertyIdentifier.NUMBER_OF_STATES)) {
            return new BACnetValue.Unsigned(spec.numberOfStates());
        } else if (p.equals(PropertyIdentifier.STATE_TEXT)) {
            List<BACnetValue> texts = new ArrayList<>();
            for (String s : spec.stateText()) {
                texts.add(BACnetValue.CharacterString.of(s));
            }
            return new BACnetValue.ValueList(texts);
        } else if (p.equals(PropertyIdentifier.PRIORITY_ARRAY)) {
            List<BACnetValue> slots = new ArrayList<>(16);
            for (BACnetValue v : priorityArray) {
                slots.add(v == null ? BACnetValue.Null.INSTANCE : v);
            }
            return new BACnetValue.ValueList(slots);
        } else if (p.equals(PropertyIdentifier.RELINQUISH_DEFAULT)) {
            return spec.relinquishDefault().orElseThrow();
        } else if (p.equals(PropertyIdentifier.CURRENT_COMMAND_PRIORITY)) {
            int prio = currentCommandPriority();
            return prio == 0 ? BACnetValue.Null.INSTANCE : new BACnetValue.Unsigned(prio);
        }
        BACnetValue event = events == null ? null : events.read(p);
        if (event != null) {
            return event;
        }
        BACnetValue parameter = algorithm == null ? null : algorithm.read(p);
        if (parameter != null) {
            return parameter;
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** Present_Value is writable by the network now. */
    boolean presentValueWritable() {
        return switch (spec.access()) {
            case COMMANDABLE, WRITABLE -> true;
            case READ_ONLY -> spec.isInput() && outOfService;
        };
    }

    // ---- event reporting --------------------------------------------------------------------------------------

    boolean hasEventReporting() {
        return events != null;
    }

    @Override
    public EventStateMachine events() {
        return events;
    }

    EventState eventState() {
        return events == null ? EventState.NORMAL : events.state();
    }

    EventTransitions ackedTransitions() {
        return events.acked();
    }

    List<TimeStamp> eventTimeStamps() {
        return events.stamps();
    }

    /** Sets Event_State for the application, see {@link EventStateMachine#force}. */
    boolean setEventState(EventState state, LocalDateTime time) {
        return events.force(state, time);
    }

    /** Reliability: the fault that the application gave, else the one that the fault algorithm finds. */
    @Override
    public long reliabilityValue() {
        return reliability != 0 || algorithm == null || !events.detects() ? reliability : algorithm.fault();
    }

    @Override
    public StatusFlags flags() {
        return new StatusFlags(!eventState().equals(EventState.NORMAL), reliabilityValue() != 0, overridden,
                outOfService);
    }

    @Override
    public EventAlgorithm algorithm() {
        return algorithm;
    }

    /** The property values of a fault: Present_Value, then Feedback_Value of an output that has it. */
    @Override
    public NotificationParameters faultValues() {
        List<PropertyValue> values = new ArrayList<>();
        values.add(new PropertyValue(PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), effectivePresentValue(),
                null));
        if (algorithm instanceof CommandFailureAlgorithm c) {
            values.add(new PropertyValue(PropertyReference.of(PropertyIdentifier.FEEDBACK_VALUE), c.feedbackValue(),
                    null));
        }
        return new NotificationParameters.OfChangeOfReliability(
                new ChangeOfReliabilityNotification(reliabilityValue(), flags(), values));
    }

    /** The new state of a binary or multi-state point that declares change-of-state; nothing for any other point. */
    @Override
    public NotificationParameters forcedValues() {
        return spec.isAnalog()
                || !spec.eventReporting().orElseThrow().eventType().equals(EventType.CHANGE_OF_STATE) ? null
                : changeOfState(flags());
    }

    /** Present_Value of a binary or multi-state point as the values of a change-of-state notification. */
    NotificationParameters changeOfState(StatusFlags flags) {
        PropertyStates state = spec.isBinary() ? new PropertyStates.OfBinaryValue(stateNumber())
                : new PropertyStates.OfUnsignedValue(stateNumber());
        return new NotificationParameters.OfChangeOfState(new ChangeOfStateNotification(state, flags));
    }

    /** Present_Value of a binary point (0 or 1) or of a multi-state point (from 1). */
    int stateNumber() {
        BACnetValue pv = effectivePresentValue();
        return (int) (pv instanceof BACnetValue.Enumerated e ? e.value() : ((BACnetValue.Unsigned) pv).value());
    }

    /** Checks a written value that has the datatype and the range of Present_Value. */
    void checkState(BACnetValue value) throws PropertyException {
        String bad = spec.checkPresentValue(value);
        if (bad != null) {
            throw "datatype".equals(bad) ? PropertyException.invalidDatatype() : PropertyException.valueOutOfRange();
        }
    }

    /**
     * Takes Feedback_Value from the application.
     *
     * @throws IllegalArgumentException when the object has no Feedback_Value, or the value does not fit
     */
    void feedback(BACnetValue value) {
        if (!(algorithm instanceof CommandFailureAlgorithm c)) {
            throw new IllegalArgumentException(spec.identifier() + " has no command-failure algorithm");
        }
        String bad = spec.checkPresentValue(value);
        if (bad != null) {
            throw new IllegalArgumentException("feedback has the wrong " + bad + " for " + spec.identifier());
        }
        c.feedback(value);
    }

    /**
     * Writes one of the properties that {@link #isEventWritable} names, then runs the algorithms again.
     *
     * @return {@code true} when Event_State changed
     * @throws PropertyException property / invalid-data-type, property / value-out-of-range
     */
    boolean writeEventProperty(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (EventStateMachine.isWritable(p)) {
            return events.write(p, value);
        }
        algorithm.write(p, value);
        events.clearPending();
        return events.evaluate(now);
    }

    /** The properties {@link #writeEventProperty} accepts on this object. */
    boolean isEventWritable(PropertyIdentifier p) {
        if (EventStateMachine.isWritable(p)) {
            return hasEventReporting();
        }
        return algorithm != null && algorithm.isWritable(p);
    }

    // ---- mutations (database lock held) -----------------------------------------------------------------------

    /** Writes Present_Value at {@code priority} (1..16) for a commandable object; NULL clears the slot. */
    void command(BACnetValue value, int priority) {
        priorityArray[priority - 1] = value instanceof BACnetValue.Null ? null : value;
    }

    void setPresentValue(BACnetValue value) {
        this.presentValue = value;
    }

    /** The value an input measures: it becomes Present_Value unless the input is out of service. */
    void measure(BACnetValue value) {
        this.measuredValue = value;
        if (!outOfService) {
            this.presentValue = value;
        }
    }

    void setOutOfService(boolean oos) {
        boolean wasOos = this.outOfService;
        this.outOfService = oos;
        if (wasOos && !oos && spec.isInput()) {
            this.presentValue = measuredValue; // coupled to the input again
        }
    }

    void setReliability(int reliability) {
        this.reliability = reliability;
    }

    void setOverridden(boolean overridden) {
        this.overridden = overridden;
    }
}
