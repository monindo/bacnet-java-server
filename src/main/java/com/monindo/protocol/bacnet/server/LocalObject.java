package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Description of an object served by a {@link BACnetServer}: its type, identity and static properties, following the
 * property model of the standard. Immutable; build one with a type
 * factory such as {@link #analogInput(int, String)}.
 *
 * <p>Supported types: analog, binary and multi-state input, output and value; File ({@link #file(int, String)},
 * read with AtomicReadFile, written with AtomicWriteFile under the server's {@link FileWritePolicy}); Trend Log
 * ({@link #trendLog(int, String)}, fed by the application with {@code BACnetServer.logRecord} and read with
 * ReadRange). The File and Trend Log models and the event-reporting properties follow the standard.
 * Present_Value is a {@link
 * BACnetValue.Real} for analog objects, a {@link BACnetValue.Enumerated} 0 (inactive) or 1 (active)
 * for binary objects, and a {@link BACnetValue.Unsigned} in 1..Number_Of_States for multi-state objects.
 *
 * <p>How the network may change Present_Value ({@link Access}): inputs are {@link Access#READ_ONLY} and become
 * writable only while Out_Of_Service is TRUE; outputs are always {@link Access#COMMANDABLE}; value
 * objects are read-only unless built {@link Builder#writable()} or {@link Builder#commandable()}. Every write from the
 * network is also subject to the server's {@link WritePolicy}.
 */
public final class LocalObject {

    /** How the network may change Present_Value. */
    public enum Access {
        /** Not writable (inputs: writable while out of service). */
        READ_ONLY,
        /** Writable directly, without a priority array. */
        WRITABLE,
        /** Commandable: 16-slot priority array and relinquish default. */
        COMMANDABLE
    }

    /** The object types a server can hold. */
    public static final Set<ObjectType> SUPPORTED_TYPES = Set.of(ObjectType.ANALOG_INPUT, ObjectType.ANALOG_OUTPUT,
            ObjectType.ANALOG_VALUE, ObjectType.BINARY_INPUT, ObjectType.BINARY_OUTPUT, ObjectType.BINARY_VALUE,
            ObjectType.MULTI_STATE_INPUT, ObjectType.MULTI_STATE_OUTPUT, ObjectType.MULTI_STATE_VALUE,
            ObjectType.FILE, ObjectType.TREND_LOG);

    /** Default Buffer_Size of a Trend Log, in records. */
    public static final int DEFAULT_BUFFER_SIZE = 1_000;

    /**
     * Event reporting of an analog, binary or multi-state object, driven by the application
     * ({@code BACnetServer.setEventState}): the object gains Event_Enable, Acked_Transitions, Notify_Type,
     * Event_Time_Stamps, Notification_Class and Event_Detection_Enable, and is reported by GetEventInformation,
     * GetAlarmSummary and GetEnrollmentSummary and acknowledged with AcknowledgeAlarm. The server runs no event
     * algorithm and sends no event notification: the application decides the event state. There are no Notification
     * Class objects: the priorities and the transitions that need an acknowledgement are given here.
     *
     * @param notificationClass   Notification_Class (0..4294967295)
     * @param notifyType          Notify_Type: alarm or event
     * @param eventType           the event type reported by GetEnrollmentSummary
     * @param eventEnable         Event_Enable
     * @param ackRequired         the transitions that need an acknowledgement (cleared in Acked_Transitions when they
     *                            occur)
     * @param toOffnormalPriority priority of the to-offnormal transition (0..255)
     * @param toFaultPriority     priority of the to-fault transition (0..255)
     * @param toNormalPriority    priority of the to-normal transition (0..255)
     */
    public record EventReporting(long notificationClass, NotifyType notifyType, EventType eventType,
                                 EventTransitions eventEnable, EventTransitions ackRequired, int toOffnormalPriority,
                                 int toFaultPriority, int toNormalPriority) {

        public EventReporting {
            if (notificationClass < 0 || notificationClass > 0xFFFF_FFFFL) {
                throw new IllegalArgumentException("notification class out of range 0..4294967295");
            }
            Objects.requireNonNull(notifyType, "notifyType");
            Objects.requireNonNull(eventType, "eventType");
            Objects.requireNonNull(eventEnable, "eventEnable");
            Objects.requireNonNull(ackRequired, "ackRequired");
            for (int p : new int[] {toOffnormalPriority, toFaultPriority, toNormalPriority}) {
                if (p < 0 || p > 0xFF) {
                    throw new IllegalArgumentException("priority out of range 0..255: " + p);
                }
            }
        }

        /** Alarm reporting of every transition, each needing an acknowledgement, at one priority. */
        public static EventReporting alarm(long notificationClass, EventType eventType, int priority) {
            return new EventReporting(notificationClass, NotifyType.ALARM, eventType, EventTransitions.ALL,
                    EventTransitions.ALL, priority, priority, priority);
        }

        /** The priorities in transition order: to-offnormal, to-fault, to-normal. */
        public List<Long> priorities() {
            return List.of((long) toOffnormalPriority, (long) toFaultPriority, (long) toNormalPriority);
        }
    }

    /**
     * The out-of-range event algorithm of an analog object with {@link EventReporting}: the server evaluates
     * Present_Value against the limits and sets Event_State itself (the application can still force it with
     * {@code BACnetServer.setEventState}). No event notification is sent.
     *
     * @param highLimit        High_Limit: Present_Value above it is high-limit
     * @param lowLimit         Low_Limit: Present_Value below it is low-limit (not above the high limit)
     * @param deadband         Deadband (not negative): the return to normal needs Present_Value to cross the limit by
     *                         this much
     * @param highLimitEnable  Limit_Enable high-limit-enable
     * @param lowLimitEnable   Limit_Enable low-limit-enable
     * @param timeDelaySeconds Time_Delay in seconds, 0..{@value #MAX_TIME_DELAY}: the condition must hold this long
     *                         (the server checks once a second)
     */
    public record OutOfRange(float highLimit, float lowLimit, float deadband, boolean highLimitEnable,
                             boolean lowLimitEnable, long timeDelaySeconds) {

        /** Largest Time_Delay in seconds (one day). */
        public static final long MAX_TIME_DELAY = 86_400;

        public OutOfRange {
            if (!Float.isFinite(highLimit) || !Float.isFinite(lowLimit) || !Float.isFinite(deadband)) {
                throw new IllegalArgumentException("limits and deadband must be finite");
            }
            if (lowLimit > highLimit) {
                throw new IllegalArgumentException("low limit above high limit");
            }
            if (deadband < 0) {
                throw new IllegalArgumentException("deadband must not be negative");
            }
            if (timeDelaySeconds < 0 || timeDelaySeconds > MAX_TIME_DELAY) {
                throw new IllegalArgumentException("time delay out of range 0.." + MAX_TIME_DELAY);
            }
        }
    }

    /** Longest object name, description or state text accepted, in characters. */
    public static final int MAX_TEXT = 256;
    /** Most states of a multi-state object. */
    public static final int MAX_STATES = 1_024;
    /** BACnetEngineeringUnits no-units (95). */
    public static final int NO_UNITS = 95;
    /** The first proprietary object type; 1023 is the last. */
    public static final int FIRST_PROPRIETARY_TYPE = 128;
    /** The first proprietary property identifier. */
    public static final int FIRST_PROPRIETARY_PROPERTY = 512;
    /** The most properties an application adds to one object. */
    public static final int MAX_ADDED_PROPERTIES = 256;

    /**
     * A property the application added. A list and an array hold a {@link BACnetValue.ValueList}.
     *
     * @param writable whether a network write that the {@link WritePolicy} permits changes it
     * @param array    whether it is a BACnetARRAY: array indexes apply, and its size is fixed
     */
    public record Property(PropertyIdentifier identifier, BACnetValue value, boolean writable, boolean array) {

        public Property {
            Objects.requireNonNull(identifier, "identifier");
            Objects.requireNonNull(value, "value");
            if (array && !(value instanceof BACnetValue.ValueList)) {
                throw new IllegalArgumentException("an array holds a ValueList");
            }
        }
    }

    private final ObjectIdentifier identifier;
    private final String name;
    private final String description;
    private final Access access;
    private final BACnetValue presentValue;
    private final BACnetValue relinquishDefault;
    private final int units;
    private final float covIncrement;
    private final Float minPresValue;
    private final Float maxPresValue;
    private final boolean reversePolarity;
    private final String activeText;
    private final String inactiveText;
    private final int numberOfStates;
    private final List<String> stateText;
    private final EventReporting eventReporting;
    private final String fileType;
    private final boolean readOnly;
    private final int maxFileSize;
    private final byte[] fileContent;
    private final int bufferSize;
    private final boolean stopWhenFull;
    private final OutOfRange outOfRange;
    private final ObjectIdentifier logObject;
    private final PropertyIdentifier logProperty;
    private final Duration logInterval;
    private final boolean alignIntervals;
    private final Duration intervalOffset;
    private final LocalDateTime startTime;
    private final LocalDateTime stopTime;
    private final List<Property> addedProperties;

    private LocalObject(Builder b) {
        this.identifier = b.identifier;
        this.name = b.name;
        this.description = b.description;
        this.access = b.access;
        this.presentValue = b.presentValue;
        this.relinquishDefault = b.relinquishDefault;
        this.units = b.units;
        this.covIncrement = b.covIncrement;
        this.minPresValue = b.minPresValue;
        this.maxPresValue = b.maxPresValue;
        this.reversePolarity = b.reversePolarity;
        this.activeText = b.activeText;
        this.inactiveText = b.inactiveText;
        this.numberOfStates = b.numberOfStates;
        this.stateText = b.stateText;
        this.eventReporting = b.eventReporting;
        this.fileType = b.fileType;
        this.readOnly = b.readOnly;
        this.maxFileSize = b.maxFileSize;
        this.fileContent = b.fileContent;
        this.bufferSize = b.bufferSize;
        this.stopWhenFull = b.stopWhenFull;
        this.outOfRange = b.outOfRange;
        this.logObject = b.logObject;
        this.logProperty = b.logProperty;
        this.logInterval = b.logInterval;
        this.alignIntervals = b.alignIntervals;
        this.intervalOffset = b.intervalOffset;
        this.startTime = b.startTime;
        this.stopTime = b.stopTime;
        this.addedProperties = List.copyOf(b.addedProperties.values());
    }

    /**
     * An object of a proprietary type. It has Object_Identifier, Object_Name, Object_Type, Property_List, optionally
     * Description, and the properties added with {@link Builder#property} and its variants. It has no COV reporting of
     * its own.
     *
     * @param type a type of {@value #FIRST_PROPRIETARY_TYPE}..1023
     */
    public static Builder proprietary(ObjectType type, int instance, String name) {
        if (type.value() < FIRST_PROPRIETARY_TYPE || type.value() > 1023) {
            throw new IllegalArgumentException("a proprietary object type is " + FIRST_PROPRIETARY_TYPE + "..1023: "
                    + type.value());
        }
        return new Builder(type, instance, name);
    }

    public static Builder analogInput(int instance, String name) {
        return new Builder(ObjectType.ANALOG_INPUT, instance, name);
    }

    public static Builder analogOutput(int instance, String name) {
        return new Builder(ObjectType.ANALOG_OUTPUT, instance, name);
    }

    public static Builder analogValue(int instance, String name) {
        return new Builder(ObjectType.ANALOG_VALUE, instance, name);
    }

    public static Builder binaryInput(int instance, String name) {
        return new Builder(ObjectType.BINARY_INPUT, instance, name);
    }

    public static Builder binaryOutput(int instance, String name) {
        return new Builder(ObjectType.BINARY_OUTPUT, instance, name);
    }

    public static Builder binaryValue(int instance, String name) {
        return new Builder(ObjectType.BINARY_VALUE, instance, name);
    }

    /** A multi-state input with {@code states} states (1..{@value #MAX_STATES}). */
    public static Builder multiStateInput(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_INPUT, instance, name).states(states);
    }

    /** A multi-state output with {@code states} states (1..{@value #MAX_STATES}). */
    public static Builder multiStateOutput(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_OUTPUT, instance, name).states(states);
    }

    /** A multi-state value with {@code states} states (1..{@value #MAX_STATES}). */
    public static Builder multiStateValue(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_VALUE, instance, name).states(states);
    }

    /**
     * A File object (stream access), empty unless {@link Builder#content(byte[])} is given. AtomicReadFile reads it;
     * AtomicWriteFile writes it when the server's {@link FileWritePolicy} permits it and the file is not
     * {@link Builder#readOnly()}.
     */
    public static Builder file(int instance, String name) {
        return new Builder(ObjectType.FILE, instance, name);
    }

    /**
     * A Trend Log object: a circular buffer of {@link Builder#bufferSize(int)} records the application adds with
     * {@code BACnetServer.logRecord}, read with ReadRange.
     */
    public static Builder trendLog(int instance, String name) {
        return new Builder(ObjectType.TREND_LOG, instance, name);
    }

    public ObjectIdentifier identifier() {
        return identifier;
    }

    public ObjectType type() {
        return identifier.type();
    }

    public String name() {
        return name;
    }

    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    public Access access() {
        return access;
    }

    /** Initial Present_Value; {@code null} for a File or a Trend Log, which have none. */
    public BACnetValue presentValue() {
        return presentValue;
    }

    /** Relinquish_Default of a commandable object (its initial Present_Value), otherwise empty. */
    public Optional<BACnetValue> relinquishDefault() {
        return Optional.ofNullable(relinquishDefault);
    }

    /** BACnetEngineeringUnits of an analog object. */
    public int units() {
        return units;
    }

    /** COV_Increment of an analog object (0 = every change is notified). */
    public float covIncrement() {
        return covIncrement;
    }

    public Optional<Float> minPresValue() {
        return Optional.ofNullable(minPresValue);
    }

    public Optional<Float> maxPresValue() {
        return Optional.ofNullable(maxPresValue);
    }

    /** Polarity REVERSE (binary input and output). */
    public boolean reversePolarity() {
        return reversePolarity;
    }

    public Optional<String> activeText() {
        return Optional.ofNullable(activeText);
    }

    public Optional<String> inactiveText() {
        return Optional.ofNullable(inactiveText);
    }

    /** Number_Of_States of a multi-state object, 0 otherwise. */
    public int numberOfStates() {
        return numberOfStates;
    }

    /** State_Text of a multi-state object (empty when not set). */
    public List<String> stateText() {
        return stateText;
    }

    /** The event reporting of a point, if any. */
    public Optional<EventReporting> eventReporting() {
        return Optional.ofNullable(eventReporting);
    }

    /** File_Type of a File object (empty text when not set). */
    public String fileType() {
        return fileType;
    }

    /** Read_Only of a File object: AtomicWriteFile is refused whatever the policy says. */
    public boolean readOnly() {
        return readOnly;
    }

    /** The largest size of a File object in octets, or -1 for the server's {@link ServerLimits#maxFileSize()}. */
    public int maxFileSize() {
        return maxFileSize;
    }

    /** The initial content of a File object (a copy). */
    public byte[] fileContent() {
        return fileContent.clone();
    }

    /** Buffer_Size of a Trend Log, in records. */
    public int bufferSize() {
        return bufferSize;
    }

    /** Stop_When_Full of a Trend Log: a full log refuses new records instead of overwriting the oldest. */
    public boolean stopWhenFull() {
        return stopWhenFull;
    }

    /** The out-of-range algorithm of an analog point, if any. */
    public Optional<OutOfRange> outOfRange() {
        return Optional.ofNullable(outOfRange);
    }

    /** The local object a polled or triggered Trend Log samples (Log_DeviceObjectProperty), if any. */
    public Optional<ObjectIdentifier> logObject() {
        return Optional.ofNullable(logObject);
    }

    /** The property of {@link #logObject()} the Trend Log samples. */
    public Optional<PropertyIdentifier> logProperty() {
        return Optional.ofNullable(logProperty);
    }

    /** Log_Interval of a polled Trend Log, if any (a multiple of 10 ms, at least one second). */
    public Optional<Duration> logInterval() {
        return Optional.ofNullable(logInterval);
    }

    /** Align_Intervals of a polled Trend Log: samples fall on multiples of the interval from midnight. */
    public boolean alignIntervals() {
        return alignIntervals;
    }

    /** Interval_Offset of a polled Trend Log (zero when not set). */
    public Duration intervalOffset() {
        return intervalOffset == null ? Duration.ZERO : intervalOffset;
    }

    /** Start_Time of a sampling Trend Log, if set: nothing is logged before it. */
    public Optional<LocalDateTime> startTime() {
        return Optional.ofNullable(startTime);
    }

    /** Stop_Time of a sampling Trend Log, if set: nothing is logged after it. */
    public Optional<LocalDateTime> stopTime() {
        return Optional.ofNullable(stopTime);
    }

    /** The properties added to this object, in the order they were added. */
    public List<Property> addedProperties() {
        return addedProperties;
    }

    /** A File object. */
    public boolean isFile() {
        return type().equals(ObjectType.FILE);
    }

    /** A Trend Log object. */
    public boolean isTrendLog() {
        return type().equals(ObjectType.TREND_LOG);
    }

    /** An analog, binary or multi-state object (one with a Present_Value). */
    public boolean isPoint() {
        return isPoint(type());
    }

    static boolean isPoint(ObjectType t) {
        return isAnalog(t) || isBinary(t) || isMultiState(t);
    }

    public boolean isAnalog() {
        return isAnalog(type());
    }

    public boolean isBinary() {
        return isBinary(type());
    }

    public boolean isMultiState() {
        return isMultiState(type());
    }

    /** Input objects (analog, binary, multi-state). */
    public boolean isInput() {
        ObjectType t = type();
        return t.equals(ObjectType.ANALOG_INPUT) || t.equals(ObjectType.BINARY_INPUT)
                || t.equals(ObjectType.MULTI_STATE_INPUT);
    }

    static boolean isAnalog(ObjectType t) {
        return t.equals(ObjectType.ANALOG_INPUT) || t.equals(ObjectType.ANALOG_OUTPUT)
                || t.equals(ObjectType.ANALOG_VALUE);
    }

    static boolean isBinary(ObjectType t) {
        return t.equals(ObjectType.BINARY_INPUT) || t.equals(ObjectType.BINARY_OUTPUT)
                || t.equals(ObjectType.BINARY_VALUE);
    }

    static boolean isMultiState(ObjectType t) {
        return t.equals(ObjectType.MULTI_STATE_INPUT) || t.equals(ObjectType.MULTI_STATE_OUTPUT)
                || t.equals(ObjectType.MULTI_STATE_VALUE);
    }

    private static boolean isOutput(ObjectType t) {
        return t.equals(ObjectType.ANALOG_OUTPUT) || t.equals(ObjectType.BINARY_OUTPUT)
                || t.equals(ObjectType.MULTI_STATE_OUTPUT);
    }

    /**
     * Checks that {@code value} is a valid Present_Value for this object (datatype and range). Used by the server for
     * writes from the network and for local updates.
     *
     * @return {@code null} when valid, otherwise {@code "datatype"} or {@code "range"} ({@code "datatype"} for an
     *         object without Present_Value)
     */
    public String checkPresentValue(BACnetValue value) {
        Objects.requireNonNull(value, "value");
        if (!isPoint()) {
            return "datatype";
        }
        if (isAnalog()) {
            if (!(value instanceof BACnetValue.Real r)) {
                return "datatype";
            }
            float f = r.value();
            if (!Float.isFinite(f) || (minPresValue != null && f < minPresValue)
                    || (maxPresValue != null && f > maxPresValue)) {
                return "range";
            }
            return null;
        }
        if (isBinary()) {
            if (!(value instanceof BACnetValue.Enumerated e)) {
                return "datatype";
            }
            return e.value() == 0 || e.value() == 1 ? null : "range";
        }
        if (!(value instanceof BACnetValue.Unsigned u)) {
            return "datatype";
        }
        return u.value() >= 1 && u.value() <= numberOfStates ? null : "range";
    }

    @Override
    public String toString() {
        return "LocalObject[" + identifier + " \"" + name + "\" " + access + "]";
    }

    /** Builder of a {@link LocalObject}. */
    public static final class Builder {
        private final ObjectIdentifier identifier;
        private final String name;
        private String description;
        private Access access;
        private BACnetValue presentValue;
        private BACnetValue relinquishDefault;
        private int units = NO_UNITS;
        private float covIncrement;
        private Float minPresValue;
        private Float maxPresValue;
        private boolean reversePolarity;
        private String activeText;
        private String inactiveText;
        private int numberOfStates;
        private List<String> stateText = List.of();
        private EventReporting eventReporting;
        private String fileType = "";
        private boolean readOnly;
        private int maxFileSize = -1;
        private byte[] fileContent = new byte[0];
        private int bufferSize = DEFAULT_BUFFER_SIZE;
        private boolean stopWhenFull;
        private OutOfRange outOfRange;
        private ObjectIdentifier logObject;
        private PropertyIdentifier logProperty;
        private Duration logInterval;
        private boolean alignIntervals;
        private Duration intervalOffset;
        private LocalDateTime startTime;
        private LocalDateTime stopTime;
        private final Map<PropertyIdentifier, Property> addedProperties = new LinkedHashMap<>();

        private Builder(ObjectType type, int instance, String name) {
            this.identifier = ObjectIdentifier.of(type, instance);
            this.name = text(name, "name");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("object name must not be empty");
            }
            this.access = isOutput(type) ? Access.COMMANDABLE : Access.READ_ONLY;
        }

        private static String text(String s, String what) {
            Objects.requireNonNull(s, what);
            if (s.length() > MAX_TEXT) {
                throw new IllegalArgumentException(what + " longer than " + MAX_TEXT + " characters");
            }
            return s;
        }

        private void requireType(boolean ok, String what) {
            if (!ok) {
                throw new IllegalArgumentException(what + " does not apply to " + identifier.type().name());
            }
        }

        public Builder description(String description) {
            this.description = text(description, "description");
            return this;
        }

        /**
         * Event reporting driven by the application (analog, binary and multi-state objects), see
         * {@link EventReporting}.
         */
        public Builder eventReporting(EventReporting reporting) {
            requireType(isPoint(identifier.type()), "event reporting");
            this.eventReporting = Objects.requireNonNull(reporting, "reporting");
            return this;
        }

        /**
         * The out-of-range algorithm (analog objects with {@link #eventReporting(EventReporting)}): the server sets
         * Event_State from Present_Value, and High_Limit, Low_Limit, Deadband, Limit_Enable and Time_Delay become
         * properties the network can write when the server's {@link WritePolicy} permits it.
         */
        public Builder outOfRange(OutOfRange algorithm) {
            requireType(isAnalog(identifier.type()), "out-of-range algorithm");
            this.outOfRange = Objects.requireNonNull(algorithm, "algorithm");
            return this;
        }

        /**
         * The local object and property a Trend Log samples (Log_DeviceObjectProperty): with
         * {@link #logInterval(Duration)} it is polled by the server, without it the log is triggered (the network
         * writes Trigger, or the application adds records). Only objects of the same server can be logged; the
         * property must hold a boolean, real, enumerated, unsigned, signed, bit string or NULL value, else the log
         * records a failure.
         */
        public Builder logDeviceObjectProperty(ObjectIdentifier object, PropertyIdentifier property) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "log device object property");
            this.logObject = Objects.requireNonNull(object, "object");
            this.logProperty = Objects.requireNonNull(property, "property");
            return this;
        }

        /**
         * Log_Interval of a polled Trend Log: a multiple of 10 ms, at least one second (and at least the server's
         * {@link ServerLimits#minLogIntervalSeconds()}, checked when the object is added), at most one day. Needs
         * {@link #logDeviceObjectProperty(ObjectIdentifier, PropertyIdentifier)}.
         */
        public Builder logInterval(Duration interval) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "log interval");
            Objects.requireNonNull(interval, "interval");
            if (interval.compareTo(Duration.ofSeconds(1)) < 0 || interval.compareTo(Duration.ofDays(1)) > 0
                    || interval.toMillis() % 10 != 0 || interval.toNanos() % 1_000_000 != 0) {
                throw new IllegalArgumentException("log interval must be a multiple of 10 ms from 1 second to 1 day");
            }
            this.logInterval = interval;
            return this;
        }

        /** Align_Intervals TRUE with Interval_Offset: samples fall on multiples of the interval from midnight. */
        public Builder alignIntervals(Duration offset) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "align intervals");
            Objects.requireNonNull(offset, "offset");
            if (offset.isNegative() || offset.toMillis() % 10 != 0 || offset.toNanos() % 1_000_000 != 0) {
                throw new IllegalArgumentException("interval offset must be a multiple of 10 ms, not negative");
            }
            this.alignIntervals = true;
            this.intervalOffset = offset;
            return this;
        }

        /** Start_Time and Stop_Time of a sampling Trend Log (either may be {@code null}: unbounded). */
        public Builder logWindow(LocalDateTime start, LocalDateTime stop) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "log window");
            if (start != null && stop != null && start.isAfter(stop)) {
                throw new IllegalArgumentException("start time after stop time");
            }
            this.startTime = start;
            this.stopTime = stop;
            return this;
        }

        /** File_Type of a File object (at most {@value #MAX_TEXT} characters). */
        public Builder fileType(String type) {
            requireType(identifier.type().equals(ObjectType.FILE), "file type");
            this.fileType = text(type, "file type");
            return this;
        }

        /** Read_Only TRUE: AtomicWriteFile is refused whatever the server's {@link FileWritePolicy} says. */
        public Builder readOnly() {
            requireType(identifier.type().equals(ObjectType.FILE), "read only");
            this.readOnly = true;
            return this;
        }

        /**
         * The largest size of a File object, in octets; at most the server's {@link ServerLimits#maxFileSize()},
         * checked when the object is added. Default: that limit.
         */
        public Builder maxFileSize(int octets) {
            requireType(identifier.type().equals(ObjectType.FILE), "file size");
            if (octets < 0) {
                throw new IllegalArgumentException("file size must not be negative");
            }
            this.maxFileSize = octets;
            return this;
        }

        /** The initial content of a File object (copied). */
        public Builder content(byte[] content) {
            requireType(identifier.type().equals(ObjectType.FILE), "content");
            this.fileContent = Objects.requireNonNull(content, "content").clone();
            return this;
        }

        /**
         * Buffer_Size of a Trend Log, in records (at least 1); at most the server's
         * {@link ServerLimits#maxLogBufferSize()}, checked when the object is added. Default
         * {@value #DEFAULT_BUFFER_SIZE}.
         */
        public Builder bufferSize(int records) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "buffer size");
            if (records < 1) {
                throw new IllegalArgumentException("buffer size must be at least 1");
            }
            this.bufferSize = records;
            return this;
        }

        /** Stop_When_Full TRUE: a full Trend Log refuses new records instead of overwriting the oldest. */
        public Builder stopWhenFull() {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "stop when full");
            this.stopWhenFull = true;
            return this;
        }

        /** Present_Value writable by the network without a priority array (value objects only). */
        public Builder writable() {
            requireType(identifier.type().equals(ObjectType.ANALOG_VALUE)
                    || identifier.type().equals(ObjectType.BINARY_VALUE)
                    || identifier.type().equals(ObjectType.MULTI_STATE_VALUE), "writable()");
            this.access = Access.WRITABLE;
            return this;
        }

        /** Present_Value commandable through a priority array (value objects; outputs always are). */
        public Builder commandable() {
            requireType(isPoint(identifier.type()) && !LocalObject.isInputType(identifier.type()), "commandable()");
            this.access = Access.COMMANDABLE;
            return this;
        }

        /** Initial Present_Value; for a commandable object, its Relinquish_Default unless set separately. */
        public Builder presentValue(BACnetValue value) {
            this.presentValue = Objects.requireNonNull(value, "value");
            return this;
        }

        /** Initial Present_Value of an analog object. */
        public Builder presentValue(float value) {
            return presentValue(new BACnetValue.Real(value));
        }

        /** Initial Present_Value of a binary object. */
        public Builder presentValue(boolean active) {
            return presentValue(new BACnetValue.Enumerated(active ? 1 : 0));
        }

        /** Initial Present_Value of a multi-state object (1..Number_Of_States). */
        public Builder presentValue(int state) {
            return presentValue(new BACnetValue.Unsigned(state));
        }

        /** Relinquish_Default of a commandable object. */
        public Builder relinquishDefault(BACnetValue value) {
            this.relinquishDefault = Objects.requireNonNull(value, "value");
            return this;
        }

        /** BACnetEngineeringUnits (analog objects), 0..65535; default 95 (no-units). */
        public Builder units(int units) {
            requireType(isAnalog(identifier.type()), "units");
            if (units < 0 || units > 0xFFFF) {
                throw new IllegalArgumentException("units out of range 0..65535: " + units);
            }
            this.units = units;
            return this;
        }

        /** COV_Increment (analog objects), finite and not negative; default 0 (every change). */
        public Builder covIncrement(float increment) {
            requireType(isAnalog(identifier.type()), "covIncrement");
            if (!Float.isFinite(increment) || increment < 0) {
                throw new IllegalArgumentException("COV increment must be finite and >= 0");
            }
            this.covIncrement = increment;
            return this;
        }

        /** Min_Pres_Value and Max_Pres_Value (analog objects): writes outside are refused. */
        public Builder range(float min, float max) {
            requireType(isAnalog(identifier.type()), "range");
            if (!Float.isFinite(min) || !Float.isFinite(max) || min > max) {
                throw new IllegalArgumentException("range must be finite with min <= max");
            }
            this.minPresValue = min;
            this.maxPresValue = max;
            return this;
        }

        /** Polarity REVERSE (binary input and output). */
        public Builder reversePolarity() {
            requireType(identifier.type().equals(ObjectType.BINARY_INPUT)
                    || identifier.type().equals(ObjectType.BINARY_OUTPUT), "polarity");
            this.reversePolarity = true;
            return this;
        }

        /** Active_Text and Inactive_Text (binary objects). */
        public Builder texts(String active, String inactive) {
            requireType(isBinary(identifier.type()), "active/inactive text");
            this.activeText = text(active, "active text");
            this.inactiveText = text(inactive, "inactive text");
            return this;
        }

        private Builder states(int n) {
            if (n < 1 || n > MAX_STATES) {
                throw new IllegalArgumentException("number of states out of range 1.." + MAX_STATES + ": " + n);
            }
            this.numberOfStates = n;
            return this;
        }

        /** State_Text (multi-state objects): one text per state. */
        public Builder stateText(List<String> texts) {
            requireType(isMultiState(identifier.type()), "state text");
            List<String> copy = List.copyOf(texts);
            if (copy.size() != numberOfStates) {
                throw new IllegalArgumentException("state text needs " + numberOfStates + " entries");
            }
            for (String s : copy) {
                text(s, "state text");
            }
            this.stateText = copy;
            return this;
        }

        /**
         * Adds a property that network clients read. On a standard object type the identifier is proprietary
         * ({@value LocalObject#FIRST_PROPRIETARY_PROPERTY} and above); on a proprietary object type it is any
         * identifier the object does not already have. ReadPropertyMultiple returns it for ALL and OPTIONAL.
         */
        public Builder property(PropertyIdentifier property, BACnetValue value) {
            return add(new Property(property, value, false, false));
        }

        /**
         * As {@link #property}, and a network write that the {@link WritePolicy} permits changes it. The new value has
         * the datatype of {@code value}.
         */
        public Builder writableProperty(PropertyIdentifier property, BACnetValue value) {
            return add(new Property(property, value, true, false));
        }

        /** As {@link #property}, for a BACnetARRAY with these elements. */
        public Builder arrayProperty(PropertyIdentifier property, List<BACnetValue> elements) {
            return add(new Property(property, new BACnetValue.ValueList(elements), false, true));
        }

        /**
         * As {@link #writableProperty}, for a BACnetARRAY: a network client writes it whole or one element at a time.
         * Its size does not change.
         */
        public Builder writableArrayProperty(PropertyIdentifier property, List<BACnetValue> elements) {
            return add(new Property(property, new BACnetValue.ValueList(elements), true, true));
        }

        private Builder add(Property p) {
            long id = p.identifier().value();
            boolean proprietaryType = identifier.type().value() >= FIRST_PROPRIETARY_TYPE;
            if (!proprietaryType && id < FIRST_PROPRIETARY_PROPERTY) {
                throw new IllegalArgumentException("a property added to " + identifier.type().name()
                        + " has an identifier of " + FIRST_PROPRIETARY_PROPERTY + " or above");
            }
            if (RESERVED.contains(p.identifier())) {
                throw new IllegalArgumentException("property " + id + " cannot be added");
            }
            if (addedProperties.size() >= MAX_ADDED_PROPERTIES) {
                throw new IllegalStateException("at most " + MAX_ADDED_PROPERTIES + " added properties");
            }
            if (addedProperties.putIfAbsent(p.identifier(), p) != null) {
                throw new IllegalArgumentException("property " + id + " added twice");
            }
            return this;
        }

        /**
         * Builds the object.
         *
         * @throws IllegalArgumentException if the initial value or relinquish default has the wrong datatype or range
         */
        public LocalObject build() {
            ObjectType t = identifier.type();
            if (outOfRange != null && eventReporting == null) {
                throw new IllegalArgumentException("the out-of-range algorithm needs eventReporting(..)");
            }
            if (t.equals(ObjectType.TREND_LOG)) {
                if ((logInterval != null || alignIntervals) && logObject == null) {
                    throw new IllegalArgumentException("a log interval needs logDeviceObjectProperty(..)");
                }
                if (alignIntervals && (logInterval == null || intervalOffset.compareTo(logInterval) >= 0)) {
                    throw new IllegalArgumentException("interval offset must be shorter than the log interval");
                }
                if ((startTime != null || stopTime != null) && logObject == null) {
                    throw new IllegalArgumentException("a log window needs logDeviceObjectProperty(..)");
                }
            }
            if (!isPoint(t)) {
                if (presentValue != null || relinquishDefault != null) {
                    throw new IllegalArgumentException(t.name() + " has no Present_Value");
                }
                if (maxFileSize >= 0 && fileContent.length > maxFileSize) {
                    throw new IllegalArgumentException("content longer than the file size");
                }
                return new LocalObject(this);
            }
            BACnetValue fallback = isAnalog(t) ? new BACnetValue.Real(0f)
                    : isBinary(t) ? new BACnetValue.Enumerated(0) : new BACnetValue.Unsigned(1);
            if (presentValue == null) {
                presentValue = relinquishDefault != null ? relinquishDefault : fallback;
            }
            if (access == Access.COMMANDABLE) {
                if (relinquishDefault == null) {
                    relinquishDefault = presentValue;
                }
            } else if (relinquishDefault != null) {
                throw new IllegalArgumentException("relinquish default needs a commandable object");
            }
            LocalObject o = new LocalObject(this);
            String bad = o.checkPresentValue(presentValue);
            if (bad == null && relinquishDefault != null) {
                bad = o.checkPresentValue(relinquishDefault);
            }
            if (bad != null) {
                throw new IllegalArgumentException("initial value has the wrong " + bad + " for " + t.name());
            }
            return o;
        }
    }

    /** Properties every object manages itself, and the special identifiers of ReadPropertyMultiple. */
    private static final Set<PropertyIdentifier> RESERVED = Set.of(PropertyIdentifier.OBJECT_IDENTIFIER,
            PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.DESCRIPTION, PropertyIdentifier.ALL, PropertyIdentifier.REQUIRED,
            PropertyIdentifier.OPTIONAL);

    private static boolean isInputType(ObjectType t) {
        return t.equals(ObjectType.ANALOG_INPUT) || t.equals(ObjectType.BINARY_INPUT)
                || t.equals(ObjectType.MULTI_STATE_INPUT);
    }
}
