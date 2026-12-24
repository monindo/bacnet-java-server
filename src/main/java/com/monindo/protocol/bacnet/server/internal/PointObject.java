package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * State of one analog, binary or multi-state object, with its property model from the
 * standard. Not thread-safe: the {@link ObjectDatabase} lock guards every access.
 *
 * <p>An object built with {@link LocalObject.EventReporting} also has the event-reporting properties (taken from the
 * standard): Event_Enable, Acked_Transitions, Notify_Type, Event_Time_Stamps,
 * Notification_Class, Event_Detection_Enable. Its Event_State is the one the application sets; the transitions are
 * to-offnormal (any state but normal and fault), to-fault and to-normal, in that order in Event_Time_Stamps and in the
 * transition bits.
 *
 * <p>An analog object built with {@link LocalObject.OutOfRange} also has High_Limit, Low_Limit, Deadband, Limit_Enable
 * and Time_Delay, and {@link #evaluate} moves Event_State between normal, high-limit and low-limit from Present_Value:
 * a condition must hold for Time_Delay seconds (the {@link ObjectDatabase} ticks once a second), and the return to
 * normal needs Present_Value to cross the limit by Deadband. The algorithm is skipped in any other state (a fault or
 * an offnormal state the application set) and while Event_Detection_Enable is FALSE.
 */
final class PointObject implements ServedObject {

    /** Properties classified "O" in the property model; every other property present is required (R, W or C). */
    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.RELIABILITY,
            PropertyIdentifier.DESCRIPTION, PropertyIdentifier.MIN_PRES_VALUE, PropertyIdentifier.MAX_PRES_VALUE,
            PropertyIdentifier.ACTIVE_TEXT, PropertyIdentifier.INACTIVE_TEXT, PropertyIdentifier.STATE_TEXT,
            PropertyIdentifier.EVENT_ENABLE, PropertyIdentifier.ACKED_TRANSITIONS, PropertyIdentifier.NOTIFY_TYPE,
            PropertyIdentifier.EVENT_TIME_STAMPS, PropertyIdentifier.NOTIFICATION_CLASS,
            PropertyIdentifier.EVENT_DETECTION_ENABLE);

    private static final Set<PropertyIdentifier> ARRAYS = Set.of(PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.PRIORITY_ARRAY, PropertyIdentifier.STATE_TEXT, PropertyIdentifier.EVENT_TIME_STAMPS);

    /** Transition index of to-offnormal, to-fault and to-normal (Event_Time_Stamps order, transition bit order). */
    static final int TO_OFFNORMAL = 0;
    static final int TO_FAULT = 1;
    static final int TO_NORMAL = 2;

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
    /** Event reporting state; meaningful only when {@code spec.eventReporting()} is present. */
    private EventState eventState = EventState.NORMAL;
    private final boolean[] acked = {true, true, true};
    private final TimeStamp[] eventTimeStamps = {ServerValues.UNSPECIFIED_STAMP, ServerValues.UNSPECIFIED_STAMP,
            ServerValues.UNSPECIFIED_STAMP};
    /** The state of the last to-offnormal transition (the one an acknowledgement of it must name). */
    private EventState offnormalState;
    private boolean eventDetectionEnable = true;
    /** The out-of-range algorithm's parameters (writable); meaningful only when {@code spec.outOfRange()} is set. */
    private float highLimit;
    private float lowLimit;
    private float deadband;
    private boolean highLimitEnable;
    private boolean lowLimitEnable;
    private long timeDelay;
    /** A transition waiting for its Time_Delay: the state it leads to and when its condition began. */
    private EventState pendingState;
    private LocalDateTime pendingSince;

    PointObject(LocalObject spec) {
        this.spec = spec;
        this.presentValue = spec.presentValue();
        this.measuredValue = spec.presentValue();
        this.priorityArray = spec.access() == LocalObject.Access.COMMANDABLE ? new BACnetValue[16] : null;
        this.added = new AddedProperties(spec.addedProperties());
        this.properties = added.after(buildPropertyList(spec));
        spec.outOfRange().ifPresent(o -> {
            this.highLimit = o.highLimit();
            this.lowLimit = o.lowLimit();
            this.deadband = o.deadband();
            this.highLimitEnable = o.highLimitEnable();
            this.lowLimitEnable = o.lowLimitEnable();
            this.timeDelay = o.timeDelaySeconds();
        });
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
        this.eventState = o.eventState;
        System.arraycopy(o.acked, 0, this.acked, 0, acked.length);
        System.arraycopy(o.eventTimeStamps, 0, this.eventTimeStamps, 0, eventTimeStamps.length);
        this.offnormalState = o.offnormalState;
        this.eventDetectionEnable = o.eventDetectionEnable;
        this.highLimit = o.highLimit;
        this.lowLimit = o.lowLimit;
        this.deadband = o.deadband;
        this.highLimitEnable = o.highLimitEnable;
        this.lowLimitEnable = o.lowLimitEnable;
        this.timeDelay = o.timeDelay;
        this.pendingState = o.pendingState;
        this.pendingSince = o.pendingSince;
    }

    @Override
    public ServedObject copy() {
        return new PointObject(this);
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
        return new BACnetValue.BitString(!eventState.equals(EventState.NORMAL), reliability != 0, overridden,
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
            return new BACnetValue.Enumerated(eventState.value()); // normal unless the application set another
        } else if (p.equals(PropertyIdentifier.EVENT_ENABLE)) {
            return reporting().eventEnable().toBitString();
        } else if (p.equals(PropertyIdentifier.ACKED_TRANSITIONS)) {
            return ackedTransitions().toBitString();
        } else if (p.equals(PropertyIdentifier.NOTIFY_TYPE)) {
            return new BACnetValue.Enumerated(reporting().notifyType().value());
        } else if (p.equals(PropertyIdentifier.EVENT_TIME_STAMPS)) {
            List<BACnetValue> stamps = new ArrayList<>(3);
            for (TimeStamp ts : eventTimeStamps) {
                stamps.add(ServerValues.timeStampValue(ts));
            }
            return new BACnetValue.ValueList(stamps);
        } else if (p.equals(PropertyIdentifier.NOTIFICATION_CLASS)) {
            return new BACnetValue.Unsigned(reporting().notificationClass());
        } else if (p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE)) {
            return new BACnetValue.Bool(eventDetectionEnable);
        } else if (p.equals(PropertyIdentifier.HIGH_LIMIT)) {
            return new BACnetValue.Real(highLimit);
        } else if (p.equals(PropertyIdentifier.LOW_LIMIT)) {
            return new BACnetValue.Real(lowLimit);
        } else if (p.equals(PropertyIdentifier.DEADBAND)) {
            return new BACnetValue.Real(deadband);
        } else if (p.equals(PropertyIdentifier.LIMIT_ENABLE)) {
            return new BACnetValue.BitString(lowLimitEnable, highLimitEnable); // low-limit-enable, high-limit-enable
        } else if (p.equals(PropertyIdentifier.TIME_DELAY)) {
            return new BACnetValue.Unsigned(timeDelay);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            return new BACnetValue.Bool(outOfService);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(reliability);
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
        return spec.eventReporting().isPresent();
    }

    private LocalObject.EventReporting reporting() {
        return spec.eventReporting().orElseThrow();
    }

    EventState eventState() {
        return eventState;
    }

    EventTransitions ackedTransitions() {
        return new EventTransitions(acked[TO_OFFNORMAL], acked[TO_FAULT], acked[TO_NORMAL]);
    }

    List<TimeStamp> eventTimeStamps() {
        return List.of(eventTimeStamps);
    }

    /** The transition that leads to {@code state}: to-normal, to-fault, or to-offnormal for any other state. */
    static int transition(EventState state) {
        if (state.equals(EventState.NORMAL)) {
            return TO_NORMAL;
        }
        return state.equals(EventState.FAULT) ? TO_FAULT : TO_OFFNORMAL;
    }

    /**
     * Sets Event_State: a change records the transition's time stamp and clears its acknowledged bit when the object's
     * event reporting requires an acknowledgement of it.
     *
     * @return {@code false} when the state did not change, or Event_Detection_Enable is FALSE
     */
    boolean setEventState(EventState state, LocalDateTime time) {
        if (!eventDetectionEnable || state.equals(eventState)) {
            return false;
        }
        int t = transition(state);
        eventState = state;
        eventTimeStamps[t] = ServerValues.stamp(time);
        EventTransitions required = reporting().ackRequired();
        acked[t] = !(t == TO_OFFNORMAL ? required.toOffnormal() : t == TO_FAULT ? required.toFault()
                : required.toNormal());
        if (t == TO_OFFNORMAL) {
            offnormalState = state;
        }
        return true;
    }

    /** Whether Event_Detection_Enable is TRUE: only then does the object detect and summarise events. */
    boolean detectsEvents() {
        return eventDetectionEnable;
    }

    /**
     * Puts Event_State, the time stamps and Acked_Transitions back to their initial values. This is not a transition.
     *
     * @return {@code true} when Event_State changed
     */
    private boolean resetEvents() {
        boolean changed = !eventState.equals(EventState.NORMAL);
        eventState = EventState.NORMAL;
        offnormalState = null;
        Arrays.fill(acked, true);
        Arrays.fill(eventTimeStamps, ServerValues.UNSPECIFIED_STAMP);
        return changed;
    }

    /** Whether the object carries the out-of-range algorithm. */
    boolean hasOutOfRange() {
        return spec.outOfRange().isPresent();
    }

    /**
     * Runs the out-of-range algorithm at {@code now}: arms, keeps or fires a transition after Time_Delay.
     *
     * @return {@code true} when Event_State changed
     */
    boolean evaluate(LocalDateTime now) {
        if (!hasOutOfRange() || !eventDetectionEnable) {
            return false;
        }
        EventState current = eventState;
        if (!current.equals(EventState.NORMAL) && !current.equals(EventState.HIGH_LIMIT)
                && !current.equals(EventState.LOW_LIMIT)) {
            clearPending();
            return false; // a fault or an offnormal state the application set: not this algorithm's
        }
        float pv = ((BACnetValue.Real) effectivePresentValue()).value();
        EventState wanted = wantedState(current, pv);
        if (wanted.equals(current)) {
            clearPending();
            return false;
        }
        if (timeDelay == 0) {
            clearPending();
            return setEventState(wanted, now);
        }
        if (!wanted.equals(pendingState)) {
            pendingState = wanted;
            pendingSince = now;
            return false;
        }
        if (now.isBefore(pendingSince.plusSeconds(timeDelay))) {
            return false;
        }
        clearPending();
        return setEventState(wanted, now);
    }

    private EventState wantedState(EventState current, float pv) {
        boolean above = highLimitEnable && pv > highLimit;
        boolean below = lowLimitEnable && pv < lowLimit;
        if (current.equals(EventState.HIGH_LIMIT)) {
            if (highLimitEnable && pv >= highLimit - deadband) {
                return below ? EventState.LOW_LIMIT : EventState.HIGH_LIMIT;
            }
            return below ? EventState.LOW_LIMIT : EventState.NORMAL;
        }
        if (current.equals(EventState.LOW_LIMIT)) {
            if (lowLimitEnable && pv <= lowLimit + deadband) {
                return above ? EventState.HIGH_LIMIT : EventState.LOW_LIMIT;
            }
            return above ? EventState.HIGH_LIMIT : EventState.NORMAL;
        }
        return above ? EventState.HIGH_LIMIT : below ? EventState.LOW_LIMIT : EventState.NORMAL;
    }

    private void clearPending() {
        pendingState = null;
        pendingSince = null;
    }

    /**
     * Writes one of Event_Detection_Enable, High_Limit, Low_Limit, Deadband, Limit_Enable or Time_Delay, then runs the
     * algorithm again.
     *
     * @return {@code true} when Event_State changed
     * @throws PropertyException property / invalid-data-type, property / value-out-of-range
     */
    boolean writeEventProperty(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE)) {
            if (!(value instanceof BACnetValue.Bool b)) {
                throw PropertyException.invalidDatatype();
            }
            eventDetectionEnable = b.value();
            clearPending();
            return !eventDetectionEnable && resetEvents();
        }
        if (p.equals(PropertyIdentifier.LIMIT_ENABLE)) {
            if (!(value instanceof BACnetValue.BitString bits)) {
                throw PropertyException.invalidDatatype();
            }
            if (bits.length() != 2) {
                throw PropertyException.valueOutOfRange();
            }
            lowLimitEnable = bits.get(0);
            highLimitEnable = bits.get(1);
        } else if (p.equals(PropertyIdentifier.TIME_DELAY)) {
            if (!(value instanceof BACnetValue.Unsigned u)) {
                throw PropertyException.invalidDatatype();
            }
            if (u.value() < 0 || u.value() > LocalObject.OutOfRange.MAX_TIME_DELAY) {
                throw PropertyException.valueOutOfRange();
            }
            timeDelay = u.value();
        } else {
            if (!(value instanceof BACnetValue.Real r)) {
                throw PropertyException.invalidDatatype();
            }
            float v = r.value();
            if (!Float.isFinite(v)) {
                throw PropertyException.valueOutOfRange();
            }
            if (p.equals(PropertyIdentifier.HIGH_LIMIT)) {
                if (v < lowLimit) {
                    throw PropertyException.valueOutOfRange();
                }
                highLimit = v;
            } else if (p.equals(PropertyIdentifier.LOW_LIMIT)) {
                if (v > highLimit) {
                    throw PropertyException.valueOutOfRange();
                }
                lowLimit = v;
            } else {
                if (v < 0) {
                    throw PropertyException.valueOutOfRange();
                }
                deadband = v;
            }
        }
        clearPending();
        return evaluate(now);
    }

    /** The properties {@link #writeEventProperty} accepts on this object. */
    boolean isEventWritable(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE)) {
            return hasEventReporting();
        }
        return hasOutOfRange() && (p.equals(PropertyIdentifier.HIGH_LIMIT) || p.equals(PropertyIdentifier.LOW_LIMIT)
                || p.equals(PropertyIdentifier.DEADBAND) || p.equals(PropertyIdentifier.LIMIT_ENABLE)
                || p.equals(PropertyIdentifier.TIME_DELAY));
    }

    /**
     * AcknowledgeAlarm: the state acknowledged must be the one of the transition's last occurrence (for a to-offnormal
     * transition, {@code offnormal} stands for any of them), and the time stamp the one recorded for it.
     *
     * @return {@code true} when the transition was unacknowledged and now is acknowledged, {@code false} when it
     *         already was
     * @throws PropertyException services / invalid-timestamp for a time stamp that is not the transition's, services /
     *                           invalid-event-state for a to-offnormal state other than the one that occurred
     */
    boolean acknowledge(EventState state, TimeStamp timeStamp) throws PropertyException {
        int t = transition(state);
        TimeStamp recorded = eventTimeStamps[t];
        if (recorded.equals(ServerValues.UNSPECIFIED_STAMP) || !recorded.equals(timeStamp)) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_TIMESTAMP);
        }
        if (t == TO_OFFNORMAL && !state.equals(EventState.OFFNORMAL) && !state.equals(offnormalState)) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_EVENT_STATE);
        }
        if (acked[t]) {
            return false;
        }
        acked[t] = true;
        return true;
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
