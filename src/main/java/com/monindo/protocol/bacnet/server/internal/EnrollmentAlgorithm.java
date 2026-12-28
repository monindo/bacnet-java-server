package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.BufferReadyNotification;
import com.monindo.protocol.bacnet.type.BufferReadyParameter;
import com.monindo.protocol.bacnet.type.ChangeOfBitstringNotification;
import com.monindo.protocol.bacnet.type.ChangeOfBitstringParameter;
import com.monindo.protocol.bacnet.type.ChangeOfCharacterStringNotification;
import com.monindo.protocol.bacnet.type.ChangeOfCharacterStringParameter;
import com.monindo.protocol.bacnet.type.ChangeOfStateNotification;
import com.monindo.protocol.bacnet.type.ChangeOfStateParameter;
import com.monindo.protocol.bacnet.type.ChangeOfStatusFlagsNotification;
import com.monindo.protocol.bacnet.type.ChangeOfStatusFlagsParameter;
import com.monindo.protocol.bacnet.type.ChangeOfValueNewValue;
import com.monindo.protocol.bacnet.type.ChangeOfValueNotification;
import com.monindo.protocol.bacnet.type.ChangeOfValueParameter;
import com.monindo.protocol.bacnet.type.CommandFailureNotification;
import com.monindo.protocol.bacnet.type.CommandFailureParameter;
import com.monindo.protocol.bacnet.type.CovCriteria;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.FloatingLimitNotification;
import com.monindo.protocol.bacnet.type.FloatingLimitParameter;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.OutOfRangeNotification;
import com.monindo.protocol.bacnet.type.OutOfRangeParameter;
import com.monindo.protocol.bacnet.type.PropertyStates;
import com.monindo.protocol.bacnet.type.StatusFlags;
import com.monindo.protocol.bacnet.type.UnsignedRangeNotification;
import com.monindo.protocol.bacnet.type.UnsignedRangeParameter;
import java.util.List;
import java.util.Optional;

/**
 * The event algorithms of an Event Enrollment object: each one compares the monitored property with the
 * Event_Parameters. Accessed under the {@link ObjectDatabase} lock.
 */
abstract class EnrollmentAlgorithm implements EventAlgorithm {

    /** The object that the enrollment monitors. */
    interface Source {

        /** The monitored property. */
        BACnetValue value() throws PropertyException;

        /** Another property that the parameters name. */
        BACnetValue value(DeviceObjectPropertyReference reference) throws PropertyException;

        /** Present_Value of the monitored object when it has one that is not constructed. */
        Optional<BACnetValue> presentValue();

        /** The reference of the monitored property, and Total_Record_Count of the monitored Trend Log. */
        DeviceObjectPropertyReference reference();

        long totalRecordCount() throws PropertyException;
    }

    private final EventType type;
    private final long timeDelay;
    final Source source;

    private EnrollmentAlgorithm(EventType type, long timeDelay, Source source) {
        this.type = type;
        this.timeDelay = timeDelay;
        this.source = source;
    }

    /**
     * The algorithm of some Event_Parameters.
     *
     * @throws IllegalArgumentException when the server does not have this algorithm, or a parameter is not valid
     */
    static EnrollmentAlgorithm of(EventParameter p, Source source) {
        EnrollmentAlgorithm a = switch (p) {
            case EventParameter.OfChangeOfBitstring v -> new ChangeOfBitstring(v.value(), source);
            case EventParameter.OfChangeOfState v -> new ChangeOfState(v.value(), source);
            case EventParameter.OfChangeOfValue v -> new ChangeOfValue(v.value(), source);
            case EventParameter.OfCommandFailure v -> new CommandFailure(v.value(), source);
            case EventParameter.OfFloatingLimit v -> new FloatingLimit(v.value(), source);
            case EventParameter.OfOutOfRange v -> new OutOfRange(v.value(), source);
            case EventParameter.OfUnsignedRange v -> new UnsignedRange(v.value(), source);
            case EventParameter.OfChangeOfCharacterstring v -> new ChangeOfCharacterString(v.value(), source);
            case EventParameter.OfChangeOfStatusFlags v -> new ChangeOfStatusFlags(v.value(), source);
            case EventParameter.OfBufferReady v -> new BufferReady(v.value(), source);
            default -> throw new IllegalArgumentException("event algorithm not available: "
                    + p.getClass().getSimpleName());
        };
        if (a.timeDelay() < 0 || a.timeDelay() > LocalObject.OutOfRange.MAX_TIME_DELAY) {
            throw new IllegalArgumentException("time delay out of range");
        }
        return a;
    }

    /** The properties besides the monitored one that some Event_Parameters name. */
    static List<DeviceObjectPropertyReference> references(EventParameter p) {
        return switch (p) {
            case EventParameter.OfCommandFailure v -> List.of(v.value().feedbackPropertyReference());
            case EventParameter.OfFloatingLimit v -> List.of(v.value().setpointReference());
            default -> List.of();
        };
    }

    @Override
    public final EventType type() {
        return type;
    }

    @Override
    public final long timeDelay() {
        return timeDelay;
    }

    /**
     * Reads what the algorithm compares.
     *
     * @throws PropertyException when a property does not exist, or does not have the datatype of the algorithm
     */
    abstract void read() throws PropertyException;

    /** What the algorithm keeps from the last transition, or {@code null}. */
    BACnetValue memory() {
        return null;
    }

    /** Takes over the {@link #memory} of the same algorithm on another copy of the object. */
    void memory(BACnetValue kept) {
    }

    /** Event_Parameters now: buffer-ready counts from the last transition. */
    EventParameter parameters(EventParameter given) {
        return given;
    }

    private static <T extends BACnetValue> T as(BACnetValue value, Class<T> type) throws PropertyException {
        if (!type.isInstance(value)) {
            throw PropertyException.invalidDatatype();
        }
        return type.cast(value);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new IllegalArgumentException(what);
        }
    }

    private static EventState alarm(boolean on) {
        return on ? EventState.OFFNORMAL : EventState.NORMAL;
    }

    /** The state whose limit a notification gives: the new one, or the one left on a return to normal. */
    private static boolean high(EventState from, EventState to) {
        return (to.equals(EventState.NORMAL) ? from : to).equals(EventState.HIGH_LIMIT);
    }

    private static final class ChangeOfBitstring extends EnrollmentAlgorithm {
        private final BACnetValue.BitString mask;
        private final List<BACnetValue.BitString> alarms;
        private BACnetValue.BitString value;

        ChangeOfBitstring(ChangeOfBitstringParameter p, Source source) {
            super(EventType.CHANGE_OF_BITSTRING, p.timeDelay(), source);
            this.mask = p.bitmask();
            this.alarms = p.listOfBitstringValues().stream().map(a -> masked(a, p.bitmask())).toList();
        }

        /** The bits of {@code bits} that {@code mask} selects, with the length of the mask. */
        static BACnetValue.BitString masked(BACnetValue.BitString bits, BACnetValue.BitString mask) {
            boolean[] out = new boolean[mask.length()];
            for (int i = 0; i < out.length; i++) {
                out[i] = mask.get(i) && i < bits.length() && bits.get(i);
            }
            return new BACnetValue.BitString(out);
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.BitString.class);
        }

        @Override
        public EventState indicate(EventState current) {
            return alarm(alarms.contains(masked(value, mask)));
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfChangeOfBitstring(new ChangeOfBitstringNotification(value, flags));
        }
    }

    /** A property state as its alternative (the context tag) and its octets. */
    static BACnetValue.Context context(PropertyStates state) {
        if (PropertyStates.TYPE.encode(state) instanceof BACnetValue.Context c) {
            return c;
        }
        throw new IllegalArgumentException("not a property state: " + state);
    }

    /**
     * The monitored value as the alternative of {@code like}.
     *
     * @throws PropertyException when the datatype of the value does not fit the alternative
     */
    static PropertyStates stateLike(PropertyStates like, BACnetValue value) throws PropertyException {
        long number = switch (value) {
            case BACnetValue.Bool b when like instanceof PropertyStates.OfBooleanValue -> b.value() ? 1 : 0;
            case BACnetValue.Unsigned u when like instanceof PropertyStates.OfUnsignedValue -> u.value();
            case BACnetValue.Signed s when like instanceof PropertyStates.OfIntegerValue -> s.value();
            case BACnetValue.Enumerated e when !(like instanceof PropertyStates.OfBooleanValue)
                    && !(like instanceof PropertyStates.OfUnsignedValue)
                    && !(like instanceof PropertyStates.OfIntegerValue) -> e.value();
            default -> throw PropertyException.invalidDatatype();
        };
        try {
            return PropertyStates.TYPE.decode(new BACnetValue.Context(context(like).tagNumber(),
                    octets(number, value instanceof BACnetValue.Signed)));
        } catch (BACnetProtocolException e) {
            throw PropertyException.valueOutOfRange();
        }
    }

    /** The shortest octets of a number, the most significant first. */
    private static byte[] octets(long number, boolean signed) {
        int n = 1;
        while (n < 8 && (signed ? number < -(1L << 8 * n - 1) || number >= 1L << 8 * n - 1 : number >>> 8 * n != 0)) {
            n++;
        }
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) (number >> 8 * (n - 1 - i));
        }
        return out;
    }

    /** Checks that a list of states is not empty and holds one alternative only. */
    static List<PropertyStates> sameKind(List<PropertyStates> states) {
        check(!states.isEmpty(), "the list of values is empty");
        int tag = context(states.getFirst()).tagNumber();
        check(states.stream().allMatch(s -> context(s).tagNumber() == tag), "the values have several types");
        return List.copyOf(states);
    }

    private static final class ChangeOfState extends EnrollmentAlgorithm {
        private final List<PropertyStates> alarms;
        private PropertyStates value;

        ChangeOfState(ChangeOfStateParameter p, Source source) {
            super(EventType.CHANGE_OF_STATE, p.timeDelay(), source);
            this.alarms = sameKind(p.listOfValues());
        }

        @Override
        void read() throws PropertyException {
            value = stateLike(alarms.getFirst(), source.value());
        }

        @Override
        public EventState indicate(EventState current) {
            return alarm(alarms.contains(value));
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfChangeOfState(new ChangeOfStateNotification(value, flags));
        }
    }

    /** NORMAL to NORMAL each time that the value moved by the increment, or that a masked bit changed. */
    private static final class ChangeOfValue extends EnrollmentAlgorithm {
        private final CovCriteria criteria;
        private BACnetValue value;
        private BACnetValue reported;

        ChangeOfValue(ChangeOfValueParameter p, Source source) {
            super(EventType.CHANGE_OF_VALUE, p.timeDelay(), source);
            this.criteria = p.covCriteria();
            check(criteria instanceof CovCriteria.OfBitmask
                    || criteria instanceof CovCriteria.OfReferencedPropertyIncrement i && Float.isFinite(i.value())
                    && i.value() >= 0, "the criteria are not valid");
        }

        @Override
        void read() throws PropertyException {
            BACnetValue now = source.value();
            if (criteria instanceof CovCriteria.OfBitmask) {
                as(now, BACnetValue.BitString.class);
            } else {
                number(now);
            }
            value = now;
            if (reported == null) {
                reported = now; // the first value is where the changes start
            }
        }

        private static double number(BACnetValue v) throws PropertyException {
            return switch (v) {
                case BACnetValue.Real r -> r.value();
                case BACnetValue.DoubleValue d -> d.value();
                case BACnetValue.Unsigned u -> u.value();
                case BACnetValue.Signed s -> s.value();
                default -> throw PropertyException.invalidDatatype();
            };
        }

        @Override
        BACnetValue memory() {
            return reported;
        }

        @Override
        void memory(BACnetValue kept) {
            reported = kept;
        }

        @Override
        public EventState indicate(EventState current) {
            return EventState.NORMAL;
        }

        @Override
        public boolean again(EventState current) {
            if (criteria instanceof CovCriteria.OfBitmask m) {
                return !ChangeOfBitstring.masked((BACnetValue.BitString) value, m.value())
                        .equals(ChangeOfBitstring.masked((BACnetValue.BitString) reported, m.value()));
            }
            try {
                double moved = Math.abs(number(value) - number(reported));
                return moved > 0 && moved >= ((CovCriteria.OfReferencedPropertyIncrement) criteria).value();
            } catch (PropertyException e) {
                throw new IllegalStateException(e); // read() checked both
            }
        }

        @Override
        public void accepted() {
            reported = value;
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            ChangeOfValueNewValue changed;
            try {
                changed = value instanceof BACnetValue.BitString b ? new ChangeOfValueNewValue.OfChangedBits(b)
                        : new ChangeOfValueNewValue.OfChangedValue((float) number(value));
            } catch (PropertyException e) {
                throw new IllegalStateException(e);
            }
            return new NotificationParameters.OfChangeOfValue(new ChangeOfValueNotification(changed, flags));
        }
    }

    private static final class CommandFailure extends EnrollmentAlgorithm {
        private final DeviceObjectPropertyReference feedbackReference;
        private BACnetValue value = new BACnetValue.Unsigned(0);
        private BACnetValue feedback = value;

        CommandFailure(CommandFailureParameter p, Source source) {
            super(EventType.COMMAND_FAILURE, p.timeDelay(), source);
            this.feedbackReference = p.feedbackPropertyReference();
        }

        @Override
        void read() throws PropertyException {
            value = source.value();
            feedback = source.value(feedbackReference);
            if (value instanceof BACnetValue.ValueList || value.getClass() != feedback.getClass()) {
                throw PropertyException.invalidDatatype();
            }
        }

        @Override
        public EventState indicate(EventState current) {
            return alarm(!value.equals(feedback));
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfCommandFailure(
                    new CommandFailureNotification(value, flags, feedback));
        }
    }

    private static final class FloatingLimit extends EnrollmentAlgorithm {
        private final FloatingLimitParameter p;
        private float value;
        private float setpoint;

        FloatingLimit(FloatingLimitParameter p, Source source) {
            super(EventType.FLOATING_LIMIT, p.timeDelay(), source);
            check(p.lowDiffLimit() >= 0 && p.highDiffLimit() >= 0 && p.deadband() >= 0
                    && Float.isFinite(p.lowDiffLimit() + p.highDiffLimit() + p.deadband()),
                    "the limits must be finite and not negative");
            this.p = p;
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.Real.class).value();
            setpoint = as(source.value(p.setpointReference()), BACnetValue.Real.class).value();
        }

        @Override
        public EventState indicate(EventState current) {
            float high = setpoint + p.highDiffLimit();
            float low = setpoint - p.lowDiffLimit();
            return EventAlgorithms.range(current, value, high, high - p.deadband(), low, low + p.deadband());
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfFloatingLimit(new FloatingLimitNotification(value, flags, setpoint,
                    high(from, to) ? p.highDiffLimit() : p.lowDiffLimit()));
        }
    }

    private static final class OutOfRange extends EnrollmentAlgorithm {
        private final OutOfRangeParameter p;
        private float value;

        OutOfRange(OutOfRangeParameter p, Source source) {
            super(EventType.OUT_OF_RANGE, p.timeDelay(), source);
            check(Float.isFinite(p.lowLimit()) && Float.isFinite(p.highLimit()) && Float.isFinite(p.deadband())
                    && p.lowLimit() <= p.highLimit() && p.deadband() >= 0, "the limits are not valid");
            this.p = p;
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.Real.class).value();
        }

        @Override
        public EventState indicate(EventState current) {
            return EventAlgorithms.range(current, value, p.highLimit(), p.highLimit() - p.deadband(), p.lowLimit(),
                    p.lowLimit() + p.deadband());
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfOutOfRange(new OutOfRangeNotification(value, flags, p.deadband(),
                    high(from, to) ? p.highLimit() : p.lowLimit()));
        }
    }

    private static final class UnsignedRange extends EnrollmentAlgorithm {
        private final UnsignedRangeParameter p;
        private long value;

        UnsignedRange(UnsignedRangeParameter p, Source source) {
            super(EventType.UNSIGNED_RANGE, p.timeDelay(), source);
            check(p.lowLimit() <= p.highLimit(), "the low limit is above the high limit");
            this.p = p;
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.Unsigned.class).value();
        }

        @Override
        public EventState indicate(EventState current) {
            return value > p.highLimit() ? EventState.HIGH_LIMIT
                    : value < p.lowLimit() ? EventState.LOW_LIMIT : EventState.NORMAL;
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfUnsignedRange(new UnsignedRangeNotification(value, flags,
                    high(from, to) ? p.highLimit() : p.lowLimit()));
        }
    }

    private static final class ChangeOfCharacterString extends EnrollmentAlgorithm {
        private final List<BACnetValue.CharacterString> alarms;
        private BACnetValue.CharacterString value;
        /** The alarm value found last: a return to normal names it. */
        private BACnetValue.CharacterString found = BACnetValue.CharacterString.of("");

        ChangeOfCharacterString(ChangeOfCharacterStringParameter p, Source source) {
            super(EventType.CHANGE_OF_CHARACTERSTRING, p.timeDelay(), source);
            this.alarms = List.copyOf(p.listOfAlarmValues());
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.CharacterString.class);
        }

        @Override
        BACnetValue memory() {
            return found;
        }

        @Override
        void memory(BACnetValue kept) {
            found = (BACnetValue.CharacterString) kept;
        }

        @Override
        public EventState indicate(EventState current) {
            Optional<BACnetValue.CharacterString> match = EventAlgorithms.match(value, alarms);
            match.ifPresent(m -> found = m);
            return alarm(match.isPresent());
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfChangeOfCharacterstring(
                    new ChangeOfCharacterStringNotification(value, flags, found));
        }
    }

    /** Offnormal while a selected flag is set; again when the set of these flags changes. */
    private static final class ChangeOfStatusFlags extends EnrollmentAlgorithm {
        private final BACnetValue.BitString selected;
        private BACnetValue.BitString value = new BACnetValue.BitString(false, false, false, false);
        private BACnetValue.BitString reported;

        ChangeOfStatusFlags(ChangeOfStatusFlagsParameter p, Source source) {
            super(EventType.CHANGE_OF_STATUS_FLAGS, p.timeDelay(), source);
            StatusFlags s = p.selectedFlags();
            this.selected = new BACnetValue.BitString(s.inAlarm(), s.fault(), s.overridden(), s.outOfService());
        }

        @Override
        void read() throws PropertyException {
            value = as(source.value(), BACnetValue.BitString.class);
            if (value.length() != selected.length()) {
                throw PropertyException.invalidDatatype();
            }
            if (reported == null) {
                reported = set(); // after a restart in alarm: the changes start here
            }
        }

        @Override
        BACnetValue memory() {
            return reported;
        }

        @Override
        void memory(BACnetValue kept) {
            reported = (BACnetValue.BitString) kept;
        }

        private BACnetValue.BitString set() {
            return ChangeOfBitstring.masked(value, selected);
        }

        @Override
        public EventState indicate(EventState current) {
            BACnetValue.BitString now = set();
            return alarm(now.get(0) || now.get(1) || now.get(2) || now.get(3));
        }

        @Override
        public boolean again(EventState current) {
            return current.equals(EventState.OFFNORMAL) && !set().equals(reported);
        }

        @Override
        public void accepted() {
            reported = set();
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfChangeOfStatusFlags(new ChangeOfStatusFlagsNotification(
                    source.presentValue(), new StatusFlags(value.get(0), value.get(1), value.get(2), value.get(3))));
        }
    }

    /** NORMAL to NORMAL each time that a Trend Log took as many records as the threshold; 0 is never. */
    private static final class BufferReady extends EnrollmentAlgorithm {
        private final long threshold;
        private long previous;
        private long count;

        BufferReady(BufferReadyParameter p, Source source) {
            super(EventType.BUFFER_READY, 0, source);
            this.threshold = p.notificationThreshold();
            this.previous = p.previousNotificationCount();
        }

        @Override
        void read() throws PropertyException {
            count = source.totalRecordCount();
        }

        @Override
        EventParameter parameters(EventParameter given) {
            return new EventParameter.OfBufferReady(new BufferReadyParameter(threshold, previous));
        }

        @Override
        public EventState indicate(EventState current) {
            return EventState.NORMAL;
        }

        @Override
        public boolean again(EventState current) {
            return threshold > 0 && (count - previous & 0xFFFF_FFFFL) >= threshold; // the count is an Unsigned32
        }

        @Override
        public void accepted() {
            previous = count;
        }

        @Override
        public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
            return new NotificationParameters.OfBufferReady(
                    new BufferReadyNotification(source.reference(), previous, count));
        }
    }
}
