package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.function.LongFunction;

/**
 * The event state of one object: Event_State, the time stamps, the acknowledgements and the delay of the next
 * transition. A fault (Reliability) goes before the event algorithm. Each transition is kept until the server takes it
 * to notify the recipients; a private copy of the object starts with none, so what is only tried notifies nobody.
 * Accessed under the {@link ObjectDatabase} lock.
 */
final class EventStateMachine {

    /** What the machine needs to know of its object. */
    interface Subject {
        ObjectIdentifier identifier();

        long reliabilityValue();

        StatusFlags flags();

        /** The event values of a transition to or from fault. */
        NotificationParameters faultValues();

        /** The event values of a transition that no algorithm of the object explains, or {@code null}. */
        NotificationParameters forcedValues();

        /** The event algorithm, or {@code null}: the application sets the state. */
        EventAlgorithm algorithm();

        /** Time_Delay_Normal of an object that keeps it itself, or -1. */
        default long timeDelayNormal() {
            return -1;
        }

        /** Whether a stored fault waits for the application, which gives the Reliability again after a restart. */
        default boolean waitsAfterRestart(long fault) {
            return reliabilityValue() != fault;
        }

        /** Whether {@code fault} comes from a value, and not from the reliability that the application gives. */
        default boolean isFaultOfValue(long fault) {
            return false;
        }
    }

    /** Transition index of to-offnormal, to-fault and to-normal (Event_Time_Stamps order, transition bit order). */
    static final int TO_OFFNORMAL = 0;
    static final int TO_FAULT = 1;
    static final int TO_NORMAL = 2;
    /** Transitions kept when nobody takes them; the oldest goes. */
    private static final int MAX_WAITING = 64;

    private final Subject subject;
    private final LocalObject.EventReporting reporting;
    private final LongFunction<NotificationClassObject> classes;
    private EventTransitions eventEnable;
    private long notificationClass;
    private EventState state = EventState.NORMAL;
    private boolean detectionEnable = true;
    private final boolean[] acked = {true, true, true};
    private final TimeStamp[] stamps = {ServerValues.UNSPECIFIED_STAMP, ServerValues.UNSPECIFIED_STAMP,
            ServerValues.UNSPECIFIED_STAMP};
    /** The event type of the last transition of each kind: its acknowledgement repeats it. */
    private final EventType[] types;
    /** The state of the last to-offnormal transition (the one an acknowledgement of it must name). */
    private EventState offnormalState;
    /** The Reliability that made the present fault, or 0. */
    private long faultReliability;
    /** A transition waiting for its delay: the state it leads to and when its condition began. */
    private EventState pendingState;
    private LocalDateTime pendingSince;
    private final Deque<EventTransition> occurred = new ArrayDeque<>();
    /** What {@link #stored} gives changed since {@link #takeChanged}. */
    private boolean changed;
    /** The stored state is being loaded: nothing is evaluated. */
    private boolean loading;
    /** After a restart: the present value is a placeholder, so the event algorithm does not run. */
    private boolean awaitingValue;
    /** After a restart: a fault is kept, or for an enrollment any state, until the application gives what made it. */
    private boolean awaiting;

    /** @param classes the Notification Class object of a number, or {@code null} */
    EventStateMachine(Subject subject, LocalObject.EventReporting reporting,
                      LongFunction<NotificationClassObject> classes) {
        this.subject = subject;
        this.reporting = reporting;
        this.classes = classes;
        this.eventEnable = reporting.eventEnable();
        this.notificationClass = reporting.notificationClass();
        this.types = new EventType[] {reporting.eventType(), EventType.CHANGE_OF_RELIABILITY, reporting.eventType()};
    }

    /** The state of {@code o} for a private copy of its object, without the transitions that wait. */
    EventStateMachine(EventStateMachine o, Subject subject) {
        this(subject, o.reporting, o.classes);
        this.eventEnable = o.eventEnable;
        this.notificationClass = o.notificationClass;
        this.state = o.state;
        this.detectionEnable = o.detectionEnable;
        System.arraycopy(o.acked, 0, acked, 0, acked.length);
        System.arraycopy(o.stamps, 0, stamps, 0, stamps.length);
        System.arraycopy(o.types, 0, types, 0, types.length);
        this.offnormalState = o.offnormalState;
        this.faultReliability = o.faultReliability;
        this.pendingState = o.pendingState;
        this.pendingSince = o.pendingSince;
        this.loading = o.loading;
        this.awaitingValue = o.awaitingValue;
        this.awaiting = o.awaiting;
    }

    // ---- reading ------------------------------------------------------------------------------------------------

    EventState state() {
        return state;
    }

    boolean detects() {
        return detectionEnable;
    }

    EventTransitions acked() {
        return new EventTransitions(acked[TO_OFFNORMAL], acked[TO_FAULT], acked[TO_NORMAL]);
    }

    List<TimeStamp> stamps() {
        return List.of(stamps);
    }

    NotifyType notifyType() {
        return reporting.notifyType();
    }

    /** The event reporting as it is now: the values of the Notification Class object replace those of the object. */
    LocalObject.EventReporting effective() {
        NotificationClassObject c = classes.apply(notificationClass);
        EventAlgorithm algorithm = subject.algorithm();
        EventType eventType = algorithm == null ? reporting.eventType() : algorithm.type();
        return c == null
                ? new LocalObject.EventReporting(notificationClass, reporting.notifyType(), eventType,
                        eventEnable, reporting.ackRequired(), reporting.toOffnormalPriority(),
                        reporting.toFaultPriority(), reporting.toNormalPriority())
                : new LocalObject.EventReporting(notificationClass, reporting.notifyType(), eventType,
                        eventEnable, c.ackRequired(), c.priority(TO_OFFNORMAL), c.priority(TO_FAULT),
                        c.priority(TO_NORMAL));
    }

    /** The event reporting as the application gave it. */
    LocalObject.EventReporting declared() {
        return reporting;
    }

    /** The transition that leads to {@code state}: to-normal, to-fault, or to-offnormal for any other state. */
    static int transition(EventState state) {
        if (state.equals(EventState.NORMAL)) {
            return TO_NORMAL;
        }
        return state.equals(EventState.FAULT) ? TO_FAULT : TO_OFFNORMAL;
    }

    static boolean bit(EventTransitions bits, int transition) {
        return transition == TO_OFFNORMAL ? bits.toOffnormal() : transition == TO_FAULT ? bits.toFault()
                : bits.toNormal();
    }

    /** The transitions since the last call. */
    List<EventTransition> take() {
        if (occurred.isEmpty()) {
            return List.of();
        }
        List<EventTransition> out = new ArrayList<>(occurred);
        occurred.clear();
        return out;
    }

    /** The value of an event property that every event object has, or {@code null} for another property. */
    BACnetValue read(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.EVENT_STATE)) {
            return new BACnetValue.Enumerated(state.value());
        } else if (p.equals(PropertyIdentifier.EVENT_ENABLE)) {
            return eventEnable.toBitString();
        } else if (p.equals(PropertyIdentifier.ACKED_TRANSITIONS)) {
            return acked().toBitString();
        } else if (p.equals(PropertyIdentifier.NOTIFY_TYPE)) {
            return new BACnetValue.Enumerated(reporting.notifyType().value());
        } else if (p.equals(PropertyIdentifier.EVENT_TIME_STAMPS)) {
            return new BACnetValue.ValueList(Arrays.stream(stamps).map(ServerValues::timeStampValue).toList());
        } else if (p.equals(PropertyIdentifier.NOTIFICATION_CLASS)) {
            return new BACnetValue.Unsigned(notificationClass);
        } else if (p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE)) {
            return new BACnetValue.Bool(detectionEnable);
        }
        return null;
    }

    /** The properties that {@link #write} takes. */
    static boolean isWritable(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE) || p.equals(PropertyIdentifier.EVENT_ENABLE)
                || p.equals(PropertyIdentifier.NOTIFICATION_CLASS);
    }

    /** Writes one of the properties of {@link #isWritable}; {@code true} when Event_State changed. */
    boolean write(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        if (p.equals(PropertyIdentifier.EVENT_DETECTION_ENABLE)) {
            if (!(value instanceof BACnetValue.Bool b)) {
                throw PropertyException.invalidDatatype();
            }
            return detect(b.value());
        }
        if (p.equals(PropertyIdentifier.EVENT_ENABLE)) {
            eventEnable = ServerValues.transitions(value);
        } else {
            notificationClass = ServerValues.unsigned(value, ObjectIdentifier.WILDCARD_INSTANCE - 1L);
        }
        return false;
    }

    // ---- changes ------------------------------------------------------------------------------------------------

    /**
     * Sets Event_State for the application.
     *
     * @return {@code false} when nothing changed: the same state, detection disabled, or a fault that Reliability holds
     */
    boolean force(EventState wanted, LocalDateTime now) {
        if (!detectionEnable || wanted.equals(state) || subject.reliabilityValue() != 0) {
            return false;
        }
        clearPending();
        transit(wanted, now);
        return true;
    }

    /**
     * Informs the recipients of something that is no state: a transition from normal to normal.
     *
     * @return {@code false} when detection is disabled
     */
    boolean inform(NotificationParameters values, LocalDateTime now) {
        if (!detectionEnable) {
            return false;
        }
        stamps[TO_NORMAL] = ServerValues.stamp(now);
        changed = true;
        if (eventEnable.toNormal()) {
            record(new EventTransition(subject.identifier(), EventState.NORMAL, EventState.NORMAL, now,
                    stamps[TO_NORMAL], notificationClass, reporting.eventType(), reporting.notifyType(), values));
        }
        return true;
    }

    /**
     * Compares the object with its fault and event conditions at {@code now}: arms, keeps or makes a transition.
     *
     * @return {@code true} when a transition occurred
     */
    boolean evaluate(LocalDateTime now) {
        if (!detectionEnable || loading || awaiting) {
            return false;
        }
        long reliability = subject.reliabilityValue();
        if (reliability != 0) {
            clearPending();
            if (state.equals(EventState.FAULT) && faultReliability == reliability) {
                return false;
            }
            faultReliability = reliability;
            transit(EventState.FAULT, now);
            return true;
        }
        boolean occurredNow = false;
        if (faultReliability != 0) {
            faultReliability = 0;
            transit(EventState.NORMAL, now); // never directly to an offnormal state
            occurredNow = true;
        }
        EventAlgorithm algorithm = subject.algorithm();
        if (algorithm == null || awaitingValue || state.equals(EventState.FAULT)) {
            return occurredNow;
        }
        EventState wanted = algorithm.indicate(state);
        if (wanted.equals(state) && !algorithm.again(state)) {
            clearPending();
            return occurredNow;
        }
        long delay = !wanted.equals(EventState.NORMAL) ? algorithm.timeDelay()
                : subject.timeDelayNormal() >= 0 ? subject.timeDelayNormal() : algorithm.timeDelayNormal();
        if (delay > 0) {
            if (!wanted.equals(pendingState)) {
                pendingState = wanted;
                pendingSince = now;
                return occurredNow;
            }
            if (now.isBefore(pendingSince.plusSeconds(delay))) {
                return occurredNow;
            }
        }
        clearPending();
        transit(wanted, now);
        algorithm.accepted();
        return true;
    }

    /** What a transition does: the state, its time stamp, its acknowledgement bit, and its notification. */
    private void transit(EventState to, LocalDateTime now) {
        EventState from = state;
        int t = transition(to);
        state = to;
        changed = true;
        stamps[t] = ServerValues.stamp(now);
        LocalObject.EventReporting effective = effective();
        acked[t] = !bit(effective.ackRequired(), t);
        if (t == TO_OFFNORMAL) {
            offnormalState = to;
        }
        boolean fault = to.equals(EventState.FAULT) || from.equals(EventState.FAULT);
        EventAlgorithm algorithm = subject.algorithm();
        EventType type = fault ? EventType.CHANGE_OF_RELIABILITY
                : algorithm != null ? algorithm.type() : reporting.eventType();
        types[t] = type;
        if (!bit(eventEnable, t)) {
            return; // Event_Enable stops the notification only
        }
        NotificationParameters values = fault ? subject.faultValues()
                : algorithm != null ? algorithm.values(from, to, subject.flags()) : subject.forcedValues();
        record(new EventTransition(subject.identifier(), from, to, now, stamps[t], notificationClass, type,
                reporting.notifyType(), values));
    }

    private void record(EventTransition transition) {
        if (occurred.size() >= MAX_WAITING) {
            occurred.removeFirst();
        }
        occurred.addLast(transition);
    }

    void clearPending() {
        pendingState = null;
        pendingSince = null;
    }

    /**
     * Writes Event_Detection_Enable. FALSE puts Event_State, the time stamps and Acked_Transitions back to their
     * initial values; this is not a transition.
     *
     * @return {@code true} when Event_State changed
     */
    private boolean detect(boolean enable) {
        detectionEnable = enable;
        clearPending();
        if (enable) {
            return false;
        }
        boolean left = !state.equals(EventState.NORMAL);
        changed = true;
        state = EventState.NORMAL;
        offnormalState = null;
        faultReliability = 0;
        Arrays.fill(acked, true);
        Arrays.fill(stamps, ServerValues.UNSPECIFIED_STAMP);
        return left;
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
    boolean acknowledge(EventState acknowledged, TimeStamp timeStamp, LocalDateTime now) throws PropertyException {
        int t = transition(acknowledged);
        TimeStamp recorded = stamps[t];
        if (recorded.equals(ServerValues.UNSPECIFIED_STAMP) || !recorded.equals(timeStamp)) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_TIMESTAMP);
        }
        if (t == TO_OFFNORMAL && !acknowledged.equals(EventState.OFFNORMAL) && !acknowledged.equals(offnormalState)) {
            throw new PropertyException(ErrorClass.SERVICES, ErrorCode.INVALID_EVENT_STATE);
        }
        if (acked[t]) {
            return false;
        }
        acked[t] = true;
        changed = true;
        if (bit(eventEnable, t)) {
            // To the recipients of the transition itself: their time window is compared with its time.
            record(new EventTransition(subject.identifier(), null, t == TO_OFFNORMAL ? offnormalState : acknowledged,
                    ServerValues.localDateTime(recorded), ServerValues.stamp(now), notificationClass, types[t], NotifyType.ACK_NOTIFICATION, null));
        }
        return true;
    }

    // ---- the state store ------------------------------------------------------------------------------------------

    /** Whether the state that is stored changed since the last call. */
    boolean takeChanged() {
        boolean was = changed;
        changed = false;
        return was;
    }

    void markChanged() {
        changed = true;
    }

    /** The value of the object was given: it is evaluated from now on. */
    void valueGiven() {
        awaitingValue = false;
        awaiting = false;
    }

    /** The application gave the reliability: a stored fault waits no longer, but a value that is unknown does. */
    void reliabilityGiven() {
        if (!awaitingValue || !subject.isFaultOfValue(faultReliability) || subject.reliabilityValue() != 0) {
            awaiting = false;
        }
    }

    /** Takes the transitions that wait in {@code o}, of which this is the machine from now on. */
    void inherit(EventStateMachine o) {
        occurred.addAll(o.occurred);
    }

    /** Stops the evaluation while stored values are applied: they are not transitions. */
    void loading(boolean on) {
        loading = on;
    }

    /**
     * What a state store keeps: Event_State, the last offnormal state, Acked_Transitions, the fault, then the event
     * type, date and time of each transition.
     */
    List<BACnetValue> stored() {
        List<BACnetValue> out = new ArrayList<>(List.of(new BACnetValue.Enumerated(state.value()),
                new BACnetValue.Enumerated(offnormalState == null ? 0 : offnormalState.value()),
                acked().toBitString(), new BACnetValue.Unsigned(faultReliability)));
        for (int t = 0; t < stamps.length; t++) {
            TimeStamp.OfDateTime stamp = (TimeStamp.OfDateTime) stamps[t];
            out.add(new BACnetValue.Enumerated(types[t].value()));
            out.add(stamp.date());
            out.add(stamp.time());
        }
        return out;
    }

    /**
     * Takes what {@link #stored} gave before a restart. No transition occurs and nobody is notified.
     *
     * @param valueUnknown the present value is only a placeholder: the object keeps its state until a value is given.
     *                     A fault that the application gave waits too, because Reliability is not stored
     * @throws DecodeException when the values are not those of {@link #stored}
     */
    void restore(List<BACnetValue> values, boolean valueUnknown) throws DecodeException {
        EventState restored = EventState.of(StateCodec.element(values, 0, BACnetValue.Enumerated.class).value());
        long offnormal = StateCodec.element(values, 1, BACnetValue.Enumerated.class).value();
        BACnetValue.BitString bits = StateCodec.element(values, 2, BACnetValue.BitString.class);
        long fault = StateCodec.element(values, 3, BACnetValue.Unsigned.class).value();
        if (bits.length() != acked.length || values.size() != 4 + 3 * stamps.length
                || fault != 0 && !restored.equals(EventState.FAULT)) {
            throw StateCodec.invalid("event state");
        }
        TimeStamp[] times = new TimeStamp[stamps.length];
        EventType[] kinds = new EventType[stamps.length];
        for (int t = 0; t < times.length; t++) {
            kinds[t] = EventType.of(StateCodec.element(values, 4 + 3 * t, BACnetValue.Enumerated.class).value());
            BACnetValue.Date date = StateCodec.element(values, 5 + 3 * t, BACnetValue.Date.class);
            BACnetValue.Time time = StateCodec.element(values, 6 + 3 * t, BACnetValue.Time.class);
            if (!ServerValues.isUnspecified(date, time) && ServerValues.localDateTime(date, time) == null) {
                throw StateCodec.invalid("event time stamp");
            }
            times[t] = new TimeStamp.OfDateTime(date, time);
        }
        state = restored;
        offnormalState = offnormal == 0 ? null : EventState.of(offnormal);
        faultReliability = fault;
        for (int t = 0; t < times.length; t++) {
            stamps[t] = times[t];
            types[t] = kinds[t];
            acked[t] = bits.get(t);
        }
        clearPending();
        awaitingValue = valueUnknown;
        awaiting = restored.equals(EventState.FAULT) && subject.waitsAfterRestart(fault);
        occurred.clear(); // what was found before the stored state was loaded does not follow from it
    }
}
