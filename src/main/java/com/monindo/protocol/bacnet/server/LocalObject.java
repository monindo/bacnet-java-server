package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.internal.ScheduleRules;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.DateRange;
import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.FaultParameter;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * An object that a {@link BACnetServer} serves: its type, its identity and its static properties, as the property
 * model of the standard defines them. Make one with the method of its type, such as {@link #analogInput(int, String)},
 * then give it to {@link BACnetServer#addObject(LocalObject)}. Instances are immutable.
 *
 * {@snippet class=JavadocSnippetsTest region=add-objects}
 *
 * <p>Supported types: analog, binary and multi-state input, output and value; File ({@link #file(int, String)},
 * read with AtomicReadFile, written with AtomicWriteFile under the server's {@link FileWritePolicy});
 * {@linkplain #trendLog Trend Log} and {@linkplain #trendLogMultiple Trend Log Multiple}, which the server fills or the
 * application feeds, and which are read with ReadRange; {@linkplain #notificationClass Notification Class}, {@linkplain #eventEnrollment Event Enrollment},
 * {@linkplain #alertEnrollment Alert Enrollment}, {@linkplain #eventLog Event Log} and
 * {@linkplain #notificationForwarder Notification Forwarder}; {@linkplain #schedule Schedule} and
 * {@linkplain #calendar Calendar}, which the server executes. The File and Trend Log models and the event-reporting
 * properties follow the standard.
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
            ObjectType.FILE, ObjectType.TREND_LOG, ObjectType.TREND_LOG_MULTIPLE, ObjectType.NOTIFICATION_CLASS,
            ObjectType.EVENT_ENROLLMENT, ObjectType.EVENT_LOG, ObjectType.ALERT_ENROLLMENT,
            ObjectType.NOTIFICATION_FORWARDER, ObjectType.SCHEDULE, ObjectType.CALENDAR);

    /** Default Buffer_Size of a Trend Log, a Trend Log Multiple or an Event Log, in records. */
    public static final int DEFAULT_BUFFER_SIZE = 1_000;
    /** The smallest Buffer_Size of an Event Log, in records: some are for the records about the log itself. */
    public static final int MIN_EVENT_LOG_BUFFER_SIZE = 4;

    /**
     * Event reporting of an analog, binary or multi-state object, or of an Event Enrollment. An event algorithm
     * ({@link Builder#outOfRange}, {@link Builder#changeOfState}, {@link Builder#commandFailure},
     * {@link Builder#eventParameters}) computes the state; without one, the application sets it with
     * {@link BACnetServer#setEventState}. The object gains Event_Enable, Acked_Transitions, Notify_Type,
     * Event_Time_Stamps, Notification_Class and Event_Detection_Enable, and is reported by GetEventInformation,
     * GetAlarmSummary and GetEnrollmentSummary and acknowledged with AcknowledgeAlarm.
     *
     * <p>The server sends event notifications when it has the {@linkplain LocalObject#notificationClass Notification
     * Class object} with the number {@code notificationClass}: this object holds the recipients, and its priorities and
     * its Ack_Required replace the values given here. Without this object the values given here apply, and the server
     * sends nothing.
     *
     * <p>A fault goes first: while the {@linkplain BACnetServer#setReliability reliability} is not 0, Event_State is
     * {@code fault}. It goes back to {@code normal} when the reliability is 0 again.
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

        /**
         * Checks the components.
         *
         * @throws NullPointerException     if a component is {@code null}
         * @throws IllegalArgumentException if the notification class or a priority is out of range
         */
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

        /**
         * Alarm reporting of every transition, each needing an acknowledgement, at one priority.
         *
         * @param notificationClass the Notification_Class, 0 to 4294967295
         * @param eventType         the event type that GetEnrollmentSummary reports
         * @param priority          the priority of each transition, 0 to 255
         * @return the event reporting
         * @throws IllegalArgumentException if a number is out of range
         */
        public static EventReporting alarm(long notificationClass, EventType eventType, int priority) {
            return new EventReporting(notificationClass, NotifyType.ALARM, eventType, EventTransitions.ALL,
                    EventTransitions.ALL, priority, priority, priority);
        }

        /**
         * Reporting for an {@linkplain LocalObject#alertEnrollment Alert Enrollment}: Notify_Type event, no
         * acknowledgement.
         *
         * @param notificationClass the Notification_Class, 0 to 4294967295
         * @param priority          the priority of an alert, 0 to 255, when the server has no Notification Class object
         *                          with this number
         * @return the event reporting
         * @throws IllegalArgumentException if a number is out of range
         */
        public static EventReporting alerts(long notificationClass, int priority) {
            return new EventReporting(notificationClass, NotifyType.EVENT, EventType.EXTENDED, EventTransitions.ALL,
                    EventTransitions.NONE, priority, priority, priority);
        }

        /**
         * The priorities in transition order: to-offnormal, to-fault, to-normal.
         *
         * @return the three priorities
         */
        public List<Long> priorities() {
            return List.of((long) toOffnormalPriority, (long) toFaultPriority, (long) toNormalPriority);
        }
    }

    /**
     * The out-of-range event algorithm of an analog object with {@link EventReporting}: the server evaluates
     * Present_Value against the limits and sets Event_State itself (the application can still force it with
     * {@code BACnetServer.setEventState}).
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

        /**
         * Checks the components.
         *
         * @throws IllegalArgumentException if a limit or the deadband is not finite, the low limit is above the high
         *                                  limit, the deadband is negative, or the time delay is out of range
         */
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
            checkTimeDelay(timeDelaySeconds);
        }
    }

    /**
     * The change-of-state event algorithm of a binary input or value or of a multi-state input or value with
     * {@link EventReporting}: the object is {@code offnormal} while its Present_Value is an alarm value.
     *
     * @param alarmValues      Alarm_Value of a binary object: exactly one value, 0 (inactive) or 1 (active).
     *                         Alarm_Values of a multi-state object: states from 1 to the number of states
     * @param faultValues      Fault_Values of a multi-state object: states that set the Reliability to
     *                         multi-state-fault and the event state to {@code fault}. No state is in both lists.
     *                         Empty for a binary object
     * @param timeDelaySeconds Time_Delay in seconds, 0 to {@value OutOfRange#MAX_TIME_DELAY}: the condition must hold
     *                         this long (the server checks once a second)
     */
    public record ChangeOfState(List<Integer> alarmValues, List<Integer> faultValues, long timeDelaySeconds) {

        /**
         * Checks the components. The object checks the states when it is built.
         *
         * @throws NullPointerException     if a list or an element is {@code null}
         * @throws IllegalArgumentException if a state is in both lists, or the time delay is out of range
         */
        public ChangeOfState {
            alarmValues = List.copyOf(alarmValues);
            faultValues = List.copyOf(faultValues);
            if (alarmValues.stream().anyMatch(faultValues::contains)) {
                throw new IllegalArgumentException("a state is an alarm value or a fault value, not both");
            }
            checkTimeDelay(timeDelaySeconds);
        }
    }

    private static void checkTimeDelay(long seconds) {
        if (seconds < 0 || seconds > OutOfRange.MAX_TIME_DELAY) {
            throw new IllegalArgumentException("time delay out of range 0.." + OutOfRange.MAX_TIME_DELAY);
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
     * @param identifier the property identifier
     * @param value      the value
     */
    public record Property(PropertyIdentifier identifier, BACnetValue value, boolean writable, boolean array) {

        /**
         * Checks the components.
         *
         * @throws NullPointerException     if {@code identifier} or {@code value} is {@code null}
         * @throws IllegalArgumentException if an array does not hold a {@link BACnetValue.ValueList}
         */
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
    private final ChangeOfState changeOfState;
    private final Long commandFailureTimeDelay;
    private final Long timeDelayNormal;
    private final DeviceObjectPropertyReference monitored;
    private final EventParameter eventParameters;
    private final FaultParameter faultParameters;
    private final List<DeviceObjectPropertyReference> logMembers;
    private final Duration logInterval;
    private final boolean logsChanges;
    private final Float logCovIncrement;
    private final boolean alignIntervals;
    private final Duration intervalOffset;
    private final LocalDateTime startTime;
    private final LocalDateTime stopTime;
    private final List<Integer> notificationPriorities;
    private final EventTransitions notificationAckRequired;
    private final List<Destination> recipients;
    private final Long processIdentifierFilter;
    private final boolean localEventsOnly;
    private final BACnetValue scheduleDefault;
    private final List<DailySchedule> weeklySchedule;
    private final List<SpecialEvent> exceptionSchedule;
    private final DateRange effectivePeriod;
    private final List<DeviceObjectPropertyReference> scheduleTargets;
    private final Priority priorityForWriting;
    private final Priority highestPriorityForWriting;
    private final Boolean writeEveryScheduledAction;
    private final List<CalendarEntry> dateList;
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
        this.changeOfState = b.changeOfState;
        this.commandFailureTimeDelay = b.commandFailureTimeDelay;
        this.timeDelayNormal = b.timeDelayNormal;
        this.monitored = b.monitored;
        this.eventParameters = b.eventParameters;
        this.faultParameters = b.faultParameters;
        this.logMembers = b.logMembers;
        this.logInterval = b.logInterval;
        this.logsChanges = b.logsChanges;
        this.logCovIncrement = b.logCovIncrement;
        this.alignIntervals = b.alignIntervals;
        this.intervalOffset = b.intervalOffset;
        this.startTime = b.startTime;
        this.stopTime = b.stopTime;
        this.notificationPriorities = b.notificationPriorities;
        this.notificationAckRequired = b.notificationAckRequired;
        this.recipients = b.recipients;
        this.processIdentifierFilter = b.processIdentifierFilter;
        this.localEventsOnly = b.localEventsOnly;
        this.scheduleDefault = b.scheduleDefault;
        this.weeklySchedule = b.weeklySchedule;
        this.exceptionSchedule = b.exceptionSchedule;
        this.effectivePeriod = b.effectivePeriod;
        this.scheduleTargets = b.scheduleTargets;
        this.priorityForWriting = b.priorityForWriting;
        this.highestPriorityForWriting = b.highestPriorityForWriting != null ? b.highestPriorityForWriting
                : b.priorityForWriting;
        this.writeEveryScheduledAction = b.writeEveryScheduledAction;
        this.dateList = b.dateList;
        this.addedProperties = List.copyOf(b.addedProperties.values());
    }

    /**
     * An object of a proprietary type. It has Object_Identifier, Object_Name, Object_Type, Property_List, optionally
     * Description, and the properties added with {@link Builder#property} and its variants. It has no COV reporting of
     * its own.
     *
     * @param type a type of {@value #FIRST_PROPRIETARY_TYPE}..1023
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the type, the instance or the name is out of range
     */
    public static Builder proprietary(ObjectType type, int instance, String name) {
        if (type.value() < FIRST_PROPRIETARY_TYPE || type.value() > 1023) {
            throw new IllegalArgumentException("a proprietary object type is " + FIRST_PROPRIETARY_TYPE + "..1023: "
                    + type.value());
        }
        return new Builder(type, instance, name);
    }

    /**
     * Starts an Analog Input object: a measured value, as a {@link BACnetValue.Real}.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder analogInput(int instance, String name) {
        return new Builder(ObjectType.ANALOG_INPUT, instance, name);
    }

    /**
     * Starts an Analog Output object: a commandable value, as a {@link BACnetValue.Real}.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder analogOutput(int instance, String name) {
        return new Builder(ObjectType.ANALOG_OUTPUT, instance, name);
    }

    /**
     * Starts an Analog Value object: a value of the application, as a {@link BACnetValue.Real}.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder analogValue(int instance, String name) {
        return new Builder(ObjectType.ANALOG_VALUE, instance, name);
    }

    /**
     * Starts a Binary Input object: a measured state, inactive (0) or active (1).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder binaryInput(int instance, String name) {
        return new Builder(ObjectType.BINARY_INPUT, instance, name);
    }

    /**
     * Starts a Binary Output object: a commandable state, inactive (0) or active (1).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder binaryOutput(int instance, String name) {
        return new Builder(ObjectType.BINARY_OUTPUT, instance, name);
    }

    /**
     * Starts a Binary Value object: a state of the application, inactive (0) or active (1).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder binaryValue(int instance, String name) {
        return new Builder(ObjectType.BINARY_VALUE, instance, name);
    }

    /**
     * A multi-state input with {@code states} states (1..{@value #MAX_STATES}).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @param states   the Number_Of_States
     * @return a builder of the object
     * @throws IllegalArgumentException if a number is out of range, or the name is empty or too long
     */
    public static Builder multiStateInput(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_INPUT, instance, name).states(states);
    }

    /**
     * A multi-state output with {@code states} states (1..{@value #MAX_STATES}).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @param states   the Number_Of_States
     * @return a builder of the object
     * @throws IllegalArgumentException if a number is out of range, or the name is empty or too long
     */
    public static Builder multiStateOutput(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_OUTPUT, instance, name).states(states);
    }

    /**
     * A multi-state value with {@code states} states (1..{@value #MAX_STATES}).
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @param states   the Number_Of_States
     * @return a builder of the object
     * @throws IllegalArgumentException if a number is out of range, or the name is empty or too long
     */
    public static Builder multiStateValue(int instance, String name, int states) {
        return new Builder(ObjectType.MULTI_STATE_VALUE, instance, name).states(states);
    }

    /**
     * A File object (stream access), empty unless {@link Builder#content(byte[])} is given. AtomicReadFile reads it;
     * AtomicWriteFile writes it when the server's {@link FileWritePolicy} permits it and the file is not
     * {@link Builder#readOnly()}.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder file(int instance, String name) {
        return new Builder(ObjectType.FILE, instance, name);
    }

    /**
     * A Trend Log object: a circular buffer of {@link Builder#bufferSize(int)} records with the values of one property,
     * read with ReadRange. There are four ways to fill it:
     *
     * <table class="striped">
     * <caption>Who adds a record, and when</caption>
     * <thead><tr><th scope="col">Way</th><th scope="col">Options</th><th scope="col">Records</th></tr></thead>
     * <tbody>
     * <tr><th scope="row">The application</th><td>none</td><td>each {@code BACnetServer.logRecord}</td></tr>
     * <tr><th scope="row">Polled</th><td>{@link Builder#logDeviceObjectProperty(ObjectIdentifier, PropertyIdentifier)
     * logDeviceObjectProperty} and {@link Builder#logInterval logInterval}</td><td>one in each interval</td></tr>
     * <tr><th scope="row">Change of value</th><td>{@code logDeviceObjectProperty} and {@link Builder#logChanges()
     * logChanges}</td><td>one for each change of the value or of the Status_Flags</td></tr>
     * <tr><th scope="row">Triggered</th><td>{@code logDeviceObjectProperty} only</td><td>one for each write of Trigger
     * by a client</td></tr>
     * </tbody>
     * </table>
     *
     * <p>The application can add records in each case. A client changes Enable, the interval, the size and the other
     * control properties only when the {@link WritePolicy} permits it. After a restart, the log has its newest records
     * again when the server has a {@link StateStore}, and is empty otherwise.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder trendLog(int instance, String name) {
        return new Builder(ObjectType.TREND_LOG, instance, name);
    }

    /**
     * A Trend Log Multiple object: it logs several properties together. Each record has one time and one entry for each
     * {@linkplain Builder#logMembers member}, in their order. A client reads it with ReadRange.
     *
     * {@snippet class=JavadocSnippetsTest region=trend-log-multiple}
     *
     * <p>With a {@linkplain Builder#logInterval log interval} the server adds a record in each interval; without one, it
     * adds a record each time that a client writes Trigger. The application can add records too. Change-of-value logging
     * does not exist for this type.
     *
     * <h4>A member that cannot be read</h4>
     * Its entry holds the class and the code of the error, and the other entries keep their values. The value of a member
     * on another device comes with ReadProperty, and the record waits for it for at most five seconds: then the entry
     * holds {@code communication/timeout}, or {@code communication/unknown-device} when the device was not found. The log
     * takes no other sample while it waits.
     *
     * <h4>What a client can change</h4>
     * When the {@link WritePolicy} permits it: Enable, Logging_Type (polled or triggered), Log_Interval, Start_Time,
     * Stop_Time, Stop_When_Full, Buffer_Size, Record_Count, Trigger and the members. Other members, another Buffer_Size
     * and a Record_Count of 0 empty the log. A client can log each property of this server that it can read. It can log a
     * property of another device only with {@link BACnetServer.Builder#allowRemoteLogMembers}.
     *
     * <p>After a restart, the log has its newest records again when the server has a {@link StateStore}, unless the
     * application gave it other members.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder trendLogMultiple(int instance, String name) {
        return new Builder(ObjectType.TREND_LOG_MULTIPLE, instance, name);
    }

    /**
     * A Notification Class object: who receives the event notifications of the objects that name its number, with
     * which priority, and which transitions need an acknowledgement. Its number (Notification_Class) is its instance;
     * an object names it with {@link EventReporting#notificationClass()}.
     *
     * <p>A network client changes Recipient_List, Priority and Ack_Required only when the {@link WritePolicy} or the
     * {@link ListElementPolicy} permits it. BACnet/IP does not authenticate a recipient: whoever can write the list
     * receives the alarms.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder notificationClass(int instance, String name) {
        return new Builder(ObjectType.NOTIFICATION_CLASS, instance, name);
    }

    /**
     * An Event Enrollment object: it applies an event algorithm to a property of another object of this server, and
     * reports with an event state of its own. Use it for an object without an event algorithm, or for a second alarm
     * on the same property.
     *
     * <p>It needs {@link Builder#eventReporting}, {@link Builder#monitors} and {@link Builder#eventParameters}. When
     * the property does not exist, or does not have the datatype of the algorithm, the Reliability of the object is
     * configuration-error and its event state is {@code fault}. A fault of the monitored object is a fault here too.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder eventEnrollment(int instance, String name) {
        return new Builder(ObjectType.EVENT_ENROLLMENT, instance, name);
    }

    /**
     * An Alert Enrollment object: it sends the alerts that the application issues with
     * {@link BACnetServer#issueAlert}. An alert is information without a state; for an alarm, use event reporting on
     * the object, or an {@linkplain #eventEnrollment Event Enrollment}.
     *
     * <p>It needs {@link Builder#eventReporting} with the event type extended:
     * {@link EventReporting#alerts EventReporting.alerts(..)} gives it. The recipients are those of its Notification
     * Class. Event_State is always normal.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder alertEnrollment(int instance, String name) {
        return new Builder(ObjectType.ALERT_ENROLLMENT, instance, name);
    }

    /**
     * An Event Log object: it keeps the event notifications of this server and those that other devices send to it. A
     * client reads it with ReadRange.
     *
     * <p>The buffer holds {@link Builder#bufferSize} records of up to about 1500 octets each. After a restart, the log
     * has its newest records again when the server has a {@link StateStore}, and is empty otherwise. A full log drops its oldest record, or stops when {@link Builder#stopWhenFull} is set.
     * The time of a record is the time at which this server logged it.
     *
     * <p>With this object the server answers the event notifications of every device that it serves. BACnet/IP does not
     * authenticate the sender, so a record from another device proves nothing. Use {@link Builder#localEventsOnly} to
     * log the events of this server only, and {@link BACnetServer.Builder#peerFilter} to choose the senders.
     *
     * <p>A network client enables, empties or configures the log only when the {@link WritePolicy} permits it.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder eventLog(int instance, String name) {
        return new Builder(ObjectType.EVENT_LOG, instance, name);
    }

    /**
     * A Notification Forwarder object: it sends the event notifications that this server receives to its own
     * recipients. The other devices then need one recipient only, and an operator station subscribes in one place.
     *
     * <p>There are two lists. {@linkplain Builder#recipients Recipient_List} holds permanent recipients.
     * Subscribed_Recipients starts empty: a client adds itself for a time of 1 to 10080 minutes and does it again
     * before the time ends. A forwarded notification keeps its content, also the device that made it: a recipient
     * acknowledges an alarm to that device. The process identifier becomes the one of the recipient.
     *
     * <p>To pass on the events of this server too, put its own Device object in the recipients of the
     * {@linkplain #notificationClass Notification Class}.
     *
     * <p>Security: BACnet/IP does not authenticate a sender. A forwarder passes on what it receives, so a forged
     * notification reaches its recipients. Choose the senders with {@link BACnetServer.Builder#peerFilter}. A network
     * client changes the two lists only when the {@link WritePolicy} or the {@link ListElementPolicy} permits it.
     *
     * <p>The server makes no loop with broadcasts: it does not forward a notification that every network received, nor
     * send one back as a broadcast to the network that it came from. It does not forward the same notification twice
     * within 10 seconds.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder notificationForwarder(int instance, String name) {
        return new Builder(ObjectType.NOTIFICATION_FORWARDER, instance, name);
    }

    /**
     * A Schedule object: the server calculates its Present_Value from the time, and writes it to its members when it
     * changes.
     *
     * {@snippet class=JavadocSnippetsTest region=schedule}
     *
     * <h4>The value</h4>
     * On a date outside the {@linkplain Builder#effectivePeriod effective period}, the value is the
     * {@linkplain Builder#scheduleDefault default}. On any other date, the server takes the first of these that has a
     * value:
     * <ol>
     *   <li>the special events of today in the {@linkplain Builder#exceptionSchedule exception schedule}: the one with
     *       the lowest priority number, then the one with the lowest index;</li>
     *   <li>the {@linkplain Builder#weeklySchedule weekly schedule} of today;</li>
     *   <li>the default.</li>
     * </ol>
     * The value of a list of time values is the one with the latest time that is not after now. There is no value
     * before the first time, when that value is {@link BACnetValue.Null}, or from the day before: put a time value at
     * 00:00 for a value that starts with the day.
     *
     * <p>The server calculates the value once each second. So a change of the clock or of daylight saving time has its
     * effect within one second, and the server does not make up for the times that a jump of the clock skipped.
     *
     * <h4>The members</h4>
     * The server writes the value to each {@linkplain Builder#scheduleTargets member} with the
     * {@linkplain Builder#priorityForWriting priority for writing}: when the value changes, after
     * {@link BACnetServer#start()}, and when the member is new. {@link BACnetValue.Null} releases the priority of a
     * commandable property. A member that is not commandable keeps its value then. A member that fails does not stop the
     * others: the Reliability becomes configuration-error (the member refuses the value) or communication-failure (its
     * device does not answer), and the server tries again. A Calendar that does not exist, or values of different
     * datatypes, also give configuration-error.
     *
     * <p>A priority for writing that changes, or a member that leaves the list, leaves the last value in the priority
     * array of the member. Write {@link BACnetValue.Null} there if it has to go.
     *
     * <h4>What the network can change</h4>
     * With the {@link WritePolicy}, a client writes the whole configuration. A client that adds a member needs the
     * policy to permit two things: the write to the schedule, and a write of its own to the new member. The priority
     * stays between {@link Builder#highestPriorityForWriting} and 16. A member on another device needs
     * {@link BACnetServer.Builder#allowRemoteScheduleTargets}. Present_Value is writable while Out_Of_Service is TRUE:
     * the server then writes it to the members, and calculates nothing.
     *
     * <p>{@link BACnetServer#setProperty} changes the configuration at run time, and
     * {@link BACnetServer.Builder#scheduledWriteListener} tells about each write. With a {@link StateStore}, the
     * configuration survives a restart.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder schedule(int instance, String name) {
        return new Builder(ObjectType.SCHEDULE, instance, name);
    }

    /**
     * A Calendar object: a list of dates, such as public holidays. Its Present_Value is {@code true} on a date that an
     * entry of its {@linkplain Builder#dateList date list} matches, by the clock of the server. A special event of a
     * {@linkplain #schedule Schedule object} of this server can refer to it.
     *
     * <p>A network client changes the list with WriteProperty when the {@link WritePolicy} permits it, and with
     * AddListElement and RemoveListElement when the {@link ListElementPolicy} permits it. The application changes it
     * with {@link BACnetServer#setProperty}.
     *
     * @param instance the instance, 0 to 4194302
     * @param name     the Object_Name, not empty, at most {@value #MAX_TEXT} characters
     * @return a builder of the object
     * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
     */
    public static Builder calendar(int instance, String name) {
        return new Builder(ObjectType.CALENDAR, instance, name);
    }

    /**
     * The Object_Identifier.
     *
     * @return the identifier
     */
    public ObjectIdentifier identifier() {
        return identifier;
    }

    /**
     * The Object_Type.
     *
     * @return the type
     */
    public ObjectType type() {
        return identifier.type();
    }

    /**
     * The Object_Name.
     *
     * @return the name, not empty
     */
    public String name() {
        return name;
    }

    /**
     * The Description.
     *
     * @return the description, or empty if not set
     */
    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    /**
     * How the network can change the Present_Value.
     *
     * @return the access
     */
    public Access access() {
        return access;
    }

    /**
     * Initial Present_Value; {@code null} for a File or a Trend Log, which have none.
     *
     * @return the value, or {@code null}
     */
    public BACnetValue presentValue() {
        return presentValue;
    }

    /**
     * Relinquish_Default of a commandable object (its initial Present_Value), otherwise empty.
     *
     * @return the value, or empty
     */
    public Optional<BACnetValue> relinquishDefault() {
        return Optional.ofNullable(relinquishDefault);
    }

    /**
     * BACnetEngineeringUnits of an analog object.
     *
     * @return the units, 0 to 65535; default {@value #NO_UNITS} (no-units)
     */
    public int units() {
        return units;
    }

    /**
     * COV_Increment of an analog object (0 = every change is notified).
     *
     * @return the increment, 0 or more
     */
    public float covIncrement() {
        return covIncrement;
    }

    /**
     * The Min_Pres_Value of an analog object: the server refuses a write below it.
     *
     * @return the value, or empty if not set
     */
    public Optional<Float> minPresValue() {
        return Optional.ofNullable(minPresValue);
    }

    /**
     * The Max_Pres_Value of an analog object: the server refuses a write above it.
     *
     * @return the value, or empty if not set
     */
    public Optional<Float> maxPresValue() {
        return Optional.ofNullable(maxPresValue);
    }

    /**
     * Polarity REVERSE (binary input and output).
     *
     * @return {@code true} for a reverse polarity
     */
    public boolean reversePolarity() {
        return reversePolarity;
    }

    /**
     * The Active_Text of a binary object.
     *
     * @return the text, or empty if not set
     */
    public Optional<String> activeText() {
        return Optional.ofNullable(activeText);
    }

    /**
     * The Inactive_Text of a binary object.
     *
     * @return the text, or empty if not set
     */
    public Optional<String> inactiveText() {
        return Optional.ofNullable(inactiveText);
    }

    /**
     * Number_Of_States of a multi-state object, 0 otherwise.
     *
     * @return the number of states
     */
    public int numberOfStates() {
        return numberOfStates;
    }

    /**
     * State_Text of a multi-state object (empty when not set).
     *
     * @return the texts, one for each state, or an empty list
     */
    public List<String> stateText() {
        return stateText;
    }

    /**
     * The event reporting of a point, if any.
     *
     * @return the event reporting, or empty
     */
    public Optional<EventReporting> eventReporting() {
        return Optional.ofNullable(eventReporting);
    }

    /**
     * File_Type of a File object (empty text when not set).
     *
     * @return the file type
     */
    public String fileType() {
        return fileType;
    }

    /**
     * Read_Only of a File object: AtomicWriteFile is refused whatever the policy says.
     *
     * @return {@code true} if the file is read-only
     */
    public boolean readOnly() {
        return readOnly;
    }

    /**
     * The largest size of a File object in octets, or -1 for the server's {@link ServerLimits#maxFileSize()}.
     *
     * @return the size in octets, or -1
     */
    public int maxFileSize() {
        return maxFileSize;
    }

    /**
     * The initial content of a File object (a copy).
     *
     * @return a copy of the content
     */
    public byte[] fileContent() {
        return fileContent.clone();
    }

    /**
     * Buffer_Size of a Trend Log or an Event Log, in records.
     *
     * @return the number of records
     */
    public int bufferSize() {
        return bufferSize;
    }

    /**
     * Stop_When_Full of a Trend Log or an Event Log: a full log keeps its records instead of overwriting the oldest.
     *
     * @return {@code true} if a full log refuses new records
     */
    public boolean stopWhenFull() {
        return stopWhenFull;
    }

    /**
     * The out-of-range algorithm of an analog point, if any.
     *
     * @return the algorithm, or empty
     */
    public Optional<OutOfRange> outOfRange() {
        return Optional.ofNullable(outOfRange);
    }

    /**
     * The change-of-state algorithm of a binary or multi-state point, if any.
     *
     * @return the algorithm, or empty
     */
    public Optional<ChangeOfState> changeOfState() {
        return Optional.ofNullable(changeOfState);
    }

    /**
     * Time_Delay of the command-failure algorithm of an output, if it has this algorithm.
     *
     * @return the time delay in seconds, or empty
     */
    public OptionalLong commandFailureTimeDelay() {
        return commandFailureTimeDelay == null ? OptionalLong.empty() : OptionalLong.of(commandFailureTimeDelay);
    }

    /**
     * Time_Delay_Normal of a point with an event algorithm, if set.
     *
     * @return the time delay in seconds, or empty: Time_Delay applies
     */
    public OptionalLong timeDelayNormal() {
        return timeDelayNormal == null ? OptionalLong.empty() : OptionalLong.of(timeDelayNormal);
    }

    /**
     * Object_Property_Reference of an Event Enrollment.
     *
     * @return the monitored property, or empty for another object
     */
    public Optional<DeviceObjectPropertyReference> monitored() {
        return Optional.ofNullable(monitored);
    }

    /**
     * Event_Parameters of an Event Enrollment: the event algorithm.
     *
     * @return the parameters, or empty for another object
     */
    public Optional<EventParameter> eventParameters() {
        return Optional.ofNullable(eventParameters);
    }

    /**
     * Fault_Parameters of an Event Enrollment: the fault algorithm.
     *
     * @return the parameters, or empty if not set
     */
    public Optional<FaultParameter> faultParameters() {
        return Optional.ofNullable(faultParameters);
    }

    /**
     * The properties that a Trend Log or a Trend Log Multiple samples (Log_DeviceObjectProperty), in the order of the
     * entries of a record. A Trend Log has one at most.
     *
     * @return the properties; empty when only the application adds records
     */
    public List<DeviceObjectPropertyReference> logMembers() {
        return logMembers;
    }

    /**
     * The object that a Trend Log samples (Log_DeviceObjectProperty), if any.
     *
     * @return the object, or empty; always empty for a Trend Log Multiple, which has {@link #logMembers()}
     */
    public Optional<ObjectIdentifier> logObject() {
        return logMembers.stream().filter(m -> isTrendLog()).findFirst()
                .map(DeviceObjectPropertyReference::objectIdentifier);
    }

    /**
     * The property of {@link #logObject()} that a Trend Log samples.
     *
     * @return the property, or empty; always empty for a Trend Log Multiple, which has {@link #logMembers()}
     */
    public Optional<PropertyIdentifier> logProperty() {
        return logMembers.stream().filter(m -> isTrendLog()).findFirst()
                .map(DeviceObjectPropertyReference::propertyIdentifier);
    }

    /**
     * Whether a Trend Log records the changes of its property (Logging_Type cov).
     *
     * @return {@code true} after {@link Builder#logChanges()}
     */
    public boolean logsChanges() {
        return logsChanges;
    }

    /**
     * Client_COV_Increment of a Trend Log that records the changes: how much a REAL value has to change.
     *
     * @return the increment; empty for the COV_Increment of the logged object
     */
    public Optional<Float> logCovIncrement() {
        return Optional.ofNullable(logCovIncrement);
    }

    /**
     * Log_Interval of a polled Trend Log or Trend Log Multiple, if any (a multiple of 10 ms, at least one second).
     *
     * @return the interval, or empty
     */
    public Optional<Duration> logInterval() {
        return Optional.ofNullable(logInterval);
    }

    /**
     * Align_Intervals of a polled log: samples fall on multiples of the interval from midnight.
     *
     * @return {@code true} if the samples are aligned
     */
    public boolean alignIntervals() {
        return alignIntervals;
    }

    /**
     * Interval_Offset of a polled log (zero when not set).
     *
     * @return the offset
     */
    public Duration intervalOffset() {
        return intervalOffset == null ? Duration.ZERO : intervalOffset;
    }

    /**
     * Start_Time of a sampling Trend Log, a Trend Log Multiple or an Event Log, if set: nothing is logged before it.
     *
     * @return the start time, or empty
     */
    public Optional<LocalDateTime> startTime() {
        return Optional.ofNullable(startTime);
    }

    /**
     * Stop_Time of a sampling Trend Log, a Trend Log Multiple or an Event Log, if set: nothing is logged after it.
     *
     * @return the stop time, or empty
     */
    public Optional<LocalDateTime> stopTime() {
        return Optional.ofNullable(stopTime);
    }

    /**
     * Priority of a Notification Class: of the to-offnormal, to-fault and to-normal transitions.
     *
     * @return the three priorities, 0 (the most urgent) to 255
     */
    public List<Integer> notificationPriorities() {
        return notificationPriorities;
    }

    /**
     * Ack_Required of a Notification Class: the transitions that need an acknowledgement.
     *
     * @return the transitions; default none
     */
    public EventTransitions notificationAckRequired() {
        return notificationAckRequired;
    }

    /**
     * The first Recipient_List of a Notification Class or a Notification Forwarder.
     *
     * @return the recipients, in an unmodifiable list; default empty
     */
    public List<Destination> recipients() {
        return recipients;
    }

    /**
     * Process_Identifier_Filter of a Notification Forwarder.
     *
     * @return the only process identifier that it forwards, or empty: it forwards all
     */
    public OptionalLong processIdentifierFilter() {
        return processIdentifierFilter == null ? OptionalLong.empty() : OptionalLong.of(processIdentifierFilter);
    }

    /**
     * Whether an Event Log or a Notification Forwarder takes the events of this server only.
     *
     * @return {@code true} if it takes nothing from other devices; default {@code false}
     */
    public boolean localEventsOnly() {
        return localEventsOnly;
    }

    /**
     * The first Schedule_Default of a Schedule.
     *
     * @return the value; default {@link BACnetValue.Null}
     */
    public BACnetValue scheduleDefault() {
        return scheduleDefault;
    }

    /**
     * The first Weekly_Schedule of a Schedule.
     *
     * @return the seven days, Monday first, in an unmodifiable list; default seven days without a time value
     */
    public List<DailySchedule> weeklySchedule() {
        return weeklySchedule;
    }

    /**
     * The first Exception_Schedule of a Schedule.
     *
     * @return the special events, in an unmodifiable list; default empty
     */
    public List<SpecialEvent> exceptionSchedule() {
        return exceptionSchedule;
    }

    /**
     * The first Effective_Period of a Schedule.
     *
     * @return the period; default always: no field of the two dates is specified
     */
    public DateRange effectivePeriod() {
        return effectivePeriod;
    }

    /**
     * The first List_Of_Object_Property_References of a Schedule.
     *
     * @return the members, in an unmodifiable list; default empty
     */
    public List<DeviceObjectPropertyReference> scheduleTargets() {
        return scheduleTargets;
    }

    /**
     * The first Priority_For_Writing of a Schedule.
     *
     * @return the priority; default 16
     */
    public Priority priorityForWriting() {
        return priorityForWriting;
    }

    /**
     * The most urgent Priority_For_Writing that a network client can write to a Schedule.
     *
     * @return the priority; default the first Priority_For_Writing
     */
    public Priority highestPriorityForWriting() {
        return highestPriorityForWriting;
    }

    /**
     * The first Write_Every_Scheduled_Action of a Schedule.
     *
     * @return the value, or empty when the object does not have the property
     */
    public Optional<Boolean> writeEveryScheduledAction() {
        return Optional.ofNullable(writeEveryScheduledAction);
    }

    /**
     * The first Date_List of a Calendar.
     *
     * @return the entries, in an unmodifiable list; default empty
     */
    public List<CalendarEntry> dateList() {
        return dateList;
    }

    /**
     * The properties added to this object, in the order they were added.
     *
     * @return the properties, in an unmodifiable list
     */
    public List<Property> addedProperties() {
        return addedProperties;
    }

    /**
     * A File object.
     *
     * @return {@code true} for a File object
     */
    public boolean isFile() {
        return type().equals(ObjectType.FILE);
    }

    /**
     * A Trend Log object.
     *
     * @return {@code true} for a Trend Log object
     */
    public boolean isTrendLog() {
        return type().equals(ObjectType.TREND_LOG);
    }

    /**
     * Whether the object is a Trend Log Multiple.
     *
     * @return {@code true} for a Trend Log Multiple
     */
    public boolean isTrendLogMultiple() {
        return type().equals(ObjectType.TREND_LOG_MULTIPLE);
    }

    /**
     * An Event Enrollment object.
     *
     * @return {@code true} for an Event Enrollment object
     */
    public boolean isEventEnrollment() {
        return type().equals(ObjectType.EVENT_ENROLLMENT);
    }

    /**
     * An Alert Enrollment object.
     *
     * @return {@code true} for an Alert Enrollment object
     */
    public boolean isAlertEnrollment() {
        return type().equals(ObjectType.ALERT_ENROLLMENT);
    }

    /**
     * An Event Log object.
     *
     * @return {@code true} for an Event Log object
     */
    public boolean isEventLog() {
        return type().equals(ObjectType.EVENT_LOG);
    }

    /**
     * A Notification Forwarder object.
     *
     * @return {@code true} for a Notification Forwarder object
     */
    public boolean isNotificationForwarder() {
        return type().equals(ObjectType.NOTIFICATION_FORWARDER);
    }

    /**
     * A Notification Class object.
     *
     * @return {@code true} for a Notification Class object
     */
    public boolean isNotificationClass() {
        return type().equals(ObjectType.NOTIFICATION_CLASS);
    }

    /**
     * A Schedule object.
     *
     * @return {@code true} for a Schedule object
     */
    public boolean isSchedule() {
        return type().equals(ObjectType.SCHEDULE);
    }

    /**
     * A Calendar object.
     *
     * @return {@code true} for a Calendar object
     */
    public boolean isCalendar() {
        return type().equals(ObjectType.CALENDAR);
    }

    /**
     * An analog, binary or multi-state object: one with a Present_Value that the application or the network gives.
     *
     * @return {@code true} for an analog, binary or multi-state object
     */
    public boolean isPoint() {
        return isPoint(type());
    }

    static boolean isPoint(ObjectType t) {
        return isAnalog(t) || isBinary(t) || isMultiState(t);
    }

    /**
     * Whether this is an analog object: input, output or value.
     *
     * @return {@code true} for an analog object
     */
    public boolean isAnalog() {
        return isAnalog(type());
    }

    /**
     * Whether this is a binary object: input, output or value.
     *
     * @return {@code true} for a binary object
     */
    public boolean isBinary() {
        return isBinary(type());
    }

    /**
     * Whether this is a multi-state object: input, output or value.
     *
     * @return {@code true} for a multi-state object
     */
    public boolean isMultiState() {
        return isMultiState(type());
    }

    /**
     * Input objects (analog, binary, multi-state).
     *
     * @return {@code true} for an input object
     */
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
     * @param value the value to check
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
        private List<Integer> notificationPriorities = List.of(255, 255, 255);
        private EventTransitions notificationAckRequired = EventTransitions.NONE;
        private List<Destination> recipients = List.of();
        private Long processIdentifierFilter;
        private boolean localEventsOnly;
        private BACnetValue scheduleDefault = BACnetValue.Null.INSTANCE;
        private List<DailySchedule> weeklySchedule = Collections.nCopies(ScheduleRules.DAYS,
                new DailySchedule(List.of()));
        private List<SpecialEvent> exceptionSchedule = List.of();
        private DateRange effectivePeriod = new DateRange(ANY_DATE, ANY_DATE);
        private List<DeviceObjectPropertyReference> scheduleTargets = List.of();
        private Priority priorityForWriting = Priority.LOWEST;
        private Priority highestPriorityForWriting;
        private Boolean writeEveryScheduledAction;
        private List<CalendarEntry> dateList = List.of();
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
        private ChangeOfState changeOfState;
        private Long commandFailureTimeDelay;
        private Long timeDelayNormal;
        private DeviceObjectPropertyReference monitored;
        private EventParameter eventParameters;
        private FaultParameter faultParameters;
        private List<DeviceObjectPropertyReference> logMembers = List.of();
        private Duration logInterval;
        private boolean logsChanges;
        private Float logCovIncrement;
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

        private boolean isLog() {
            return isTrend() || identifier.type().equals(ObjectType.EVENT_LOG);
        }

        private boolean isTrend() {
            return identifier.type().equals(ObjectType.TREND_LOG)
                    || identifier.type().equals(ObjectType.TREND_LOG_MULTIPLE);
        }

        private void requireType(boolean ok, String what) {
            if (!ok) {
                throw new IllegalArgumentException(what + " does not apply to " + identifier.type().name());
            }
        }

        /**
         * The Description of the object.
         *
         * @param description the description, at most {@value #MAX_TEXT} characters
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder description(String description) {
            this.description = text(description, "description");
            return this;
        }

        /**
         * Event reporting of an analog, binary or multi-state object, an Event Enrollment or an Alert Enrollment, see
         * {@link EventReporting}. Without an event algorithm, the application sets the event state.
         *
         * @param reporting the event reporting
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder eventReporting(EventReporting reporting) {
            requireType(isPoint(identifier.type()) || identifier.type().equals(ObjectType.EVENT_ENROLLMENT)
                    || identifier.type().equals(ObjectType.ALERT_ENROLLMENT), "event reporting");
            this.eventReporting = Objects.requireNonNull(reporting, "reporting");
            return this;
        }

        /**
         * The out-of-range algorithm (analog objects with {@link #eventReporting(EventReporting)}): the server sets
         * Event_State from Present_Value, and High_Limit, Low_Limit, Deadband, Limit_Enable and Time_Delay become
         * properties the network can write when the server's {@link WritePolicy} permits it.
         *
         * @param algorithm the limits of the algorithm
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder outOfRange(OutOfRange algorithm) {
            requireType(isAnalog(identifier.type()), "out-of-range algorithm");
            this.outOfRange = Objects.requireNonNull(algorithm, "algorithm");
            return this;
        }

        /**
         * The object and the property of this server that a Trend Log samples (Log_DeviceObjectProperty). With
         * {@link #logInterval(Duration)} the server polls it, with {@link #logChanges()} it records each change, and
         * without one of them the log is triggered: a client writes Trigger, or the application adds records.
         *
         * <p>The property must hold a boolean, real, enumerated, unsigned, signed, bit string or NULL value. For another
         * value, or for a property that does not exist, the log records a failure.
         *
         * @param object   an object of the same server
         * @param property the property to log
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder logDeviceObjectProperty(ObjectIdentifier object, PropertyIdentifier property) {
            return logDeviceObjectProperty(reference(object, property));
        }

        /**
         * As {@link #logDeviceObjectProperty(ObjectIdentifier, PropertyIdentifier)}, for an element of an array or a
         * property of another device. Such a property needs {@link BACnetServer.Builder#allowRemoteLogMembers}, checked
         * when the object is added, and a log interval or a trigger: change-of-value logging is for this server only.
         *
         * @param reference the property; without a device identifier, a property of this server
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder logDeviceObjectProperty(DeviceObjectPropertyReference reference) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "log device object property");
            this.logMembers = List.of(reference);
            return this;
        }

        private static DeviceObjectPropertyReference reference(ObjectIdentifier object, PropertyIdentifier property) {
            return new DeviceObjectPropertyReference(object, property, Optional.empty(), Optional.empty());
        }

        /**
         * The members of a Trend Log Multiple (Log_DeviceObjectProperty): the properties that it logs together. They
         * replace the ones given before. At most {@link ServerLimits#maxLogMembers()}, and no other device unless
         * {@link BACnetServer.Builder#allowRemoteLogMembers} permits it; both are checked when the object is added. A
         * member can hold the same values as the property of a {@linkplain #logDeviceObjectProperty Trend Log}.
         *
         * @param members the properties; without a device identifier, a property of this server
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder logMembers(List<DeviceObjectPropertyReference> members) {
            requireType(identifier.type().equals(ObjectType.TREND_LOG_MULTIPLE), "log members");
            this.logMembers = List.copyOf(members);
            return this;
        }

        /**
         * Adds a property of this server to the {@linkplain #logMembers members} of a Trend Log Multiple.
         *
         * @param object   an object of the same server
         * @param property the property to log
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder logMember(ObjectIdentifier object, PropertyIdentifier property) {
            List<DeviceObjectPropertyReference> all = new ArrayList<>(logMembers);
            all.add(reference(object, property));
            return logMembers(all);
        }

        /**
         * Makes a Trend Log record the changes of its property (Logging_Type cov) in place of polling it: the first
         * value, each change of the value, and each change of the Status_Flags of the object. A REAL value has to change
         * by the COV_Increment of the logged object. Needs a property of this server.
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder logChanges() {
            requireType(identifier.type().equals(ObjectType.TREND_LOG), "log changes");
            this.logsChanges = true;
            return this;
        }

        /**
         * As {@link #logChanges()}, with an increment of the log's own (Client_COV_Increment).
         *
         * @param increment how much a REAL value has to change, 0 or more; 0 records every change
         * @return this builder
         * @throws IllegalArgumentException if the increment is negative or not finite, or the option does not apply to
         *                                  this object type
         */
        public Builder logChanges(float increment) {
            if (!Float.isFinite(increment) || increment < 0) {
                throw new IllegalArgumentException("log increment must be finite, 0 or more");
            }
            logChanges();
            this.logCovIncrement = increment;
            return this;
        }

        /**
         * Log_Interval of a polled Trend Log or Trend Log Multiple: a multiple of 10 ms, at least one second (and at least the server's
         * {@link ServerLimits#minLogIntervalSeconds()}, checked when the object is added), at most one day. A
         * Trend Log needs {@link #logDeviceObjectProperty(ObjectIdentifier, PropertyIdentifier)}.
         *
         * @param interval the interval, a multiple of 10 ms, from 1 s to 1 day
         * @return this builder
         * @throws IllegalArgumentException if the interval is out of range, or the option does not apply to this object
         *                                  type
         */
        public Builder logInterval(Duration interval) {
            requireType(isTrend(), "log interval");
            Objects.requireNonNull(interval, "interval");
            if (interval.compareTo(Duration.ofSeconds(1)) < 0 || interval.compareTo(Duration.ofDays(1)) > 0
                    || interval.toMillis() % 10 != 0 || interval.toNanos() % 1_000_000 != 0) {
                throw new IllegalArgumentException("log interval must be a multiple of 10 ms from 1 second to 1 day");
            }
            this.logInterval = interval;
            return this;
        }

        /**
         * Align_Intervals TRUE with Interval_Offset: samples fall on multiples of the interval from midnight.
         *
         * @param offset the Interval_Offset, a multiple of 10 ms, 0 or more, shorter than the interval
         * @return this builder
         * @throws IllegalArgumentException if the offset is not valid, or the option does not apply to this object type
         */
        public Builder alignIntervals(Duration offset) {
            requireType(isTrend(), "align intervals");
            Objects.requireNonNull(offset, "offset");
            if (offset.isNegative() || offset.toMillis() % 10 != 0 || offset.toNanos() % 1_000_000 != 0) {
                throw new IllegalArgumentException("interval offset must be a multiple of 10 ms, not negative");
            }
            this.alignIntervals = true;
            this.intervalOffset = offset;
            return this;
        }

        /**
         * Start_Time and Stop_Time of a sampling Trend Log, a Trend Log Multiple or an Event Log (either may be
         * {@code null}: unbounded).
         *
         * @param start the Start_Time, or {@code null} for no start
         * @param stop  the Stop_Time, or {@code null} for no stop
         * @return this builder
         * @throws IllegalArgumentException if the start is after the stop, or the option does not apply to this object
         *                                  type
         */
        public Builder logWindow(LocalDateTime start, LocalDateTime stop) {
            requireType(isLog(), "log window");
            if (start != null && stop != null && start.isAfter(stop)) {
                throw new IllegalArgumentException("start time after stop time");
            }
            this.startTime = start;
            this.stopTime = stop;
            return this;
        }

        /**
         * The change-of-state algorithm of a binary input, binary value, multi-state input or multi-state value: the
         * object is in alarm while its Present_Value is an alarm value. Needs {@link #eventReporting}.
         *
         * @param algorithm the alarm values, the fault values and the time delay
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder changeOfState(ChangeOfState algorithm) {
            requireType((isBinary(identifier.type()) || isMultiState(identifier.type()))
                    && !isOutput(identifier.type()), "change-of-state algorithm");
            this.changeOfState = Objects.requireNonNull(algorithm, "algorithm");
            return this;
        }

        /**
         * The command-failure algorithm of a binary output or a multi-state output: the object is in alarm while the
         * feedback of the equipment differs from its Present_Value. The application gives the feedback with
         * {@link BACnetServer#updateFeedbackValue}. Needs {@link #eventReporting}.
         *
         * @param timeDelaySeconds Time_Delay in seconds, 0 to {@value OutOfRange#MAX_TIME_DELAY}: the time that the
         *                         equipment has to follow the command
         * @return this builder
         * @throws IllegalArgumentException if the time delay is out of range, or the option does not apply to this
         *                                  object type
         */
        public Builder commandFailure(long timeDelaySeconds) {
            requireType(identifier.type().equals(ObjectType.BINARY_OUTPUT)
                    || identifier.type().equals(ObjectType.MULTI_STATE_OUTPUT), "command-failure algorithm");
            checkTimeDelay(timeDelaySeconds);
            this.commandFailureTimeDelay = timeDelaySeconds;
            return this;
        }

        /**
         * Time_Delay_Normal of a point with an event algorithm: how long the condition for the return to normal must
         * hold. Default: the Time_Delay of the algorithm applies to both directions.
         *
         * @param seconds the time in seconds, 0 to {@value OutOfRange#MAX_TIME_DELAY}
         * @return this builder
         * @throws IllegalArgumentException if the time is out of range, or the option does not apply to this object
         *                                  type
         */
        public Builder timeDelayNormal(long seconds) {
            requireType(isPoint(identifier.type()) || identifier.type().equals(ObjectType.EVENT_ENROLLMENT),
                    "time delay normal");
            checkTimeDelay(seconds);
            this.timeDelayNormal = seconds;
            return this;
        }

        /**
         * Object_Property_Reference of an Event Enrollment: the property that it monitors, in this server.
         *
         * @param object   the object, not an Event Enrollment. Add it before this one: with a state store, an alarm
         *                 then waits for the first value after a restart
         * @param property the property: for buffer-ready, the Log_Buffer of a Trend Log or an
         *                 Event Log
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder monitors(ObjectIdentifier object, PropertyIdentifier property) {
            requireType(identifier.type().equals(ObjectType.EVENT_ENROLLMENT), "monitors");
            this.monitored = new DeviceObjectPropertyReference(Objects.requireNonNull(object, "object"),
                    Objects.requireNonNull(property, "property"), Optional.empty(), Optional.empty());
            return this;
        }

        /**
         * Event_Parameters of an Event Enrollment: the event algorithm and its limits. The algorithms are
         * change-of-bitstring, change-of-state, change-of-value, command-failure, floating-limit, out-of-range,
         * unsigned-range, change-of-characterstring, change-of-status-flags and buffer-ready. The server checks the
         * parameters when the object is added, and refuses another algorithm or a reference to another device.
         *
         * @param parameters the parameters
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder eventParameters(EventParameter parameters) {
            requireType(identifier.type().equals(ObjectType.EVENT_ENROLLMENT), "event parameters");
            this.eventParameters = Objects.requireNonNull(parameters, "parameters");
            return this;
        }

        /**
         * Fault_Parameters of an Event Enrollment: when the monitored value is a fault. The algorithms are
         * fault-characterstring, fault-state, fault-status-flags and fault-out-of-range. The server checks the
         * parameters when the object is added. Default: no fault algorithm.
         *
         * @param parameters the parameters
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder faultParameters(FaultParameter parameters) {
            requireType(identifier.type().equals(ObjectType.EVENT_ENROLLMENT), "fault parameters");
            this.faultParameters = Objects.requireNonNull(parameters, "parameters");
            return this;
        }

        /**
         * Priority of a Notification Class. The priority also gives the network priority of the notification: 0 to 63
         * life safety, 64 to 127 critical equipment, 128 to 191 urgent, 192 to 255 normal. Default 255 for each.
         *
         * @param toOffnormal the priority of a transition to an offnormal state, 0 to 255
         * @param toFault     the priority of a transition to fault, 0 to 255
         * @param toNormal    the priority of a transition to normal, 0 to 255
         * @return this builder
         * @throws IllegalArgumentException if a priority is out of range, or the option does not apply to this object
         *                                  type
         */
        public Builder priorities(int toOffnormal, int toFault, int toNormal) {
            requireType(identifier.type().equals(ObjectType.NOTIFICATION_CLASS), "priorities");
            for (int p : new int[] {toOffnormal, toFault, toNormal}) {
                if (p < 0 || p > 0xFF) {
                    throw new IllegalArgumentException("priority out of range 0..255: " + p);
                }
            }
            this.notificationPriorities = List.of(toOffnormal, toFault, toNormal);
            return this;
        }

        /**
         * Ack_Required of a Notification Class: the transitions that need an acknowledgement. Default none.
         *
         * @param transitions the transitions
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder ackRequired(EventTransitions transitions) {
            requireType(identifier.type().equals(ObjectType.NOTIFICATION_CLASS), "ack required");
            this.notificationAckRequired = Objects.requireNonNull(transitions, "transitions");
            return this;
        }

        /**
         * Recipient_List of a Notification Class or a Notification Forwarder. Default empty: a client can add itself
         * when the {@link ListElementPolicy} permits it. The server checks the recipients when the object is added: at
         * most {@link ServerLimits#maxRecipientsPerClass()}, no multicast address, not an address of the server itself,
         * and no broadcast address without {@link BACnetServer.Builder#allowBroadcastRecipients}.
         *
         * <p>In a Notification Class, the server's own Device object as a recipient stands for the
         * {@linkplain LocalObject#notificationForwarder Notification Forwarder} objects of the server. A Notification
         * Forwarder takes neither the server's own Device object nor a broadcast to every network.
         *
         * @param recipients the recipients; the object keeps a copy
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder recipients(List<Destination> recipients) {
            requireType(identifier.type().equals(ObjectType.NOTIFICATION_CLASS)
                    || identifier.type().equals(ObjectType.NOTIFICATION_FORWARDER), "recipients");
            this.recipients = List.copyOf(recipients);
            return this;
        }

        /**
         * Process_Identifier_Filter of a Notification Forwarder: it forwards only the notifications with this process
         * identifier. Default: all of them.
         *
         * @param processIdentifier the process identifier, 0 to 4294967295; 0 also means all
         * @return this builder
         * @throws IllegalArgumentException if the number is out of range, or the option does not apply to this object
         *                                  type
         */
        public Builder processIdentifierFilter(long processIdentifier) {
            requireType(identifier.type().equals(ObjectType.NOTIFICATION_FORWARDER), "process identifier filter");
            if (processIdentifier < 0 || processIdentifier > 0xFFFF_FFFFL) {
                throw new IllegalArgumentException("process identifier out of range 0..4294967295");
            }
            this.processIdentifierFilter = processIdentifier;
            return this;
        }

        private void requireSchedule(String what) {
            requireType(identifier.type().equals(ObjectType.SCHEDULE), what);
        }

        private static void requireValid(ScheduleRules.Problem problem) {
            if (problem != null) {
                throw new IllegalArgumentException(problem.text());
            }
        }

        /**
         * Schedule_Default of a Schedule: the value when no time value applies. Default {@link BACnetValue.Null}, which
         * releases the priority of a commandable member.
         *
         * @param value a primitive value, with the datatype of the members
         * @return this builder
         * @throws IllegalArgumentException if the value is not primitive, or the option does not apply to this object
         *                                  type
         */
        public Builder scheduleDefault(BACnetValue value) {
            requireSchedule("schedule default");
            if (!ScheduleRules.isPrimitive(Objects.requireNonNull(value, "value"))) {
                throw new IllegalArgumentException("a schedule has primitive values");
            }
            this.scheduleDefault = value;
            return this;
        }

        /**
         * Weekly_Schedule of a Schedule: the time values of each day of the week. Default: no time value.
         *
         * @param days exactly seven days, Monday first. In one day, each time is complete and is there once. The order
         *             of the times has no effect. The values are primitive; {@link BACnetValue.Null} means no value
         * @return this builder
         * @throws IllegalArgumentException if there are not seven days, a time or a value is not valid, a time is twice
         *                                  in one day, or the option does not apply to this object type
         */
        public Builder weeklySchedule(List<DailySchedule> days) {
            requireSchedule("weekly schedule");
            if (days.size() != ScheduleRules.DAYS) {
                throw new IllegalArgumentException("a weekly schedule has seven days, Monday first: " + days.size());
            }
            days.forEach(d -> requireValid(ScheduleRules.problem(d.daySchedule())));
            this.weeklySchedule = List.copyOf(days);
            return this;
        }

        /**
         * Exception_Schedule of a Schedule: the time values of special days, which replace those of the week. Default
         * empty.
         *
         * @param events the special events: each has a date, a period, a week-and-day pattern or a reference to a
         *               {@linkplain LocalObject#calendar Calendar object} of this server, its time values as in
         *               {@link #weeklySchedule}, and a priority of 1 (first) to 16
         * @return this builder
         * @throws IllegalArgumentException if a period, a priority, a time or a value is not valid, a time is twice in
         *                                  one event, or the option does not apply to this object type
         */
        public Builder exceptionSchedule(List<SpecialEvent> events) {
            requireSchedule("exception schedule");
            events.forEach(e -> requireValid(ScheduleRules.problem(e)));
            this.exceptionSchedule = List.copyOf(events);
            return this;
        }

        /**
         * Effective_Period of a Schedule: the dates on which the weekly schedule and the exception schedule apply.
         * Default: always.
         *
         * @param period the first and the last date, both included. A date is complete, or none of its fields is
         *               specified: no limit on that side
         * @return this builder
         * @throws IllegalArgumentException if a date is not complete or does not exist, or the option does not apply to
         *                                  this object type
         */
        public Builder effectivePeriod(DateRange period) {
            requireSchedule("effective period");
            requireValid(ScheduleRules.problem(period));
            this.effectivePeriod = period;
            return this;
        }

        /**
         * List_Of_Object_Property_References of a Schedule: the members, which get its value. Default none: the
         * application reads the value with {@link BACnetServer#presentValue}.
         *
         * <p>The server checks the members when the object is added: at most
         * {@link ServerLimits#maxScheduleTargets()}, no Schedule object, and no other device unless
         * {@link BACnetServer.Builder#allowRemoteScheduleTargets} permits it. A member can be written when the network
         * could write it: a commandable or writable Present_Value, or a writable property.
         *
         * @param targets the members; without a device identifier, a property of this server
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder scheduleTargets(List<DeviceObjectPropertyReference> targets) {
            requireSchedule("schedule targets");
            this.scheduleTargets = List.copyOf(targets);
            return this;
        }

        /**
         * Adds the Present_Value of an object of this server to the {@linkplain #scheduleTargets members} of a
         * Schedule.
         *
         * @param object the object
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder scheduleTarget(ObjectIdentifier object) {
            requireSchedule("schedule targets");
            List<DeviceObjectPropertyReference> all = new ArrayList<>(scheduleTargets);
            all.add(new DeviceObjectPropertyReference(object, PropertyIdentifier.PRESENT_VALUE, Optional.empty(),
                    Optional.empty()));
            this.scheduleTargets = List.copyOf(all);
            return this;
        }

        /**
         * Priority_For_Writing of a Schedule. Default 16, the least urgent.
         *
         * @param priority the slot of the priority array that the schedule writes in a commandable member
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder priorityForWriting(Priority priority) {
            requireSchedule("priority for writing");
            this.priorityForWriting = Objects.requireNonNull(priority, "priority");
            return this;
        }

        /**
         * The most urgent Priority_For_Writing that a network client can write to a Schedule. Default: the value of
         * {@link #priorityForWriting}, so that a client can only make the schedule less urgent. The application itself
         * has no such limit.
         *
         * @param priority the lowest priority number that a client can write
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder highestPriorityForWriting(Priority priority) {
            requireSchedule("highest priority for writing");
            this.highestPriorityForWriting = Objects.requireNonNull(priority, "priority");
            return this;
        }

        /**
         * Gives a Schedule the property Write_Every_Scheduled_Action. Without it, the schedule writes its members only
         * when its value changes.
         *
         * @param every the first value: {@code true} to write the members at the time of each time value, also when the
         *              value stays the same
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder writeEveryScheduledAction(boolean every) {
            requireSchedule("write every scheduled action");
            this.writeEveryScheduledAction = every;
            return this;
        }

        /**
         * Date_List of a Calendar: the dates on which its Present_Value is {@code true}. Default empty.
         *
         * @param entries the entries: dates, date ranges and week-and-day patterns. A field that is not specified
         *                matches every date. Each end of a range is a complete date, or has no specified field
         * @return this builder
         * @throws IllegalArgumentException if an entry is not valid, or the option does not apply to this object type
         */
        public Builder dateList(List<CalendarEntry> entries) {
            requireType(identifier.type().equals(ObjectType.CALENDAR), "date list");
            entries.forEach(e -> requireValid(ScheduleRules.problem(e)));
            this.dateList = List.copyOf(entries);
            return this;
        }

        /**
         * An Event Log or a Notification Forwarder that takes the events of this server only (for a forwarder:
         * Local_Forwarding_Only TRUE). When each of these objects has this option, the server refuses the event
         * notifications of other devices. Default: it takes them. The network cannot change this option.
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder localEventsOnly() {
            requireType(identifier.type().equals(ObjectType.EVENT_LOG)
                    || identifier.type().equals(ObjectType.NOTIFICATION_FORWARDER), "local events only");
            this.localEventsOnly = true;
            return this;
        }

        /**
         * File_Type of a File object (at most {@value #MAX_TEXT} characters).
         *
         * @param type the file type
         * @return this builder
         * @throws IllegalArgumentException if the text is too long, or the option does not apply to this object type
         */
        public Builder fileType(String type) {
            requireType(identifier.type().equals(ObjectType.FILE), "file type");
            this.fileType = text(type, "file type");
            return this;
        }

        /**
         * Read_Only TRUE: AtomicWriteFile is refused whatever the server's {@link FileWritePolicy} says.
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder readOnly() {
            requireType(identifier.type().equals(ObjectType.FILE), "read only");
            this.readOnly = true;
            return this;
        }

        /**
         * The largest size of a File object, in octets; at most the server's {@link ServerLimits#maxFileSize()},
         * checked when the object is added. Default: that limit.
         *
         * @param octets the size, 0 or more
         * @return this builder
         * @throws IllegalArgumentException if the size is negative, or the option does not apply to this object type
         */
        public Builder maxFileSize(int octets) {
            requireType(identifier.type().equals(ObjectType.FILE), "file size");
            if (octets < 0) {
                throw new IllegalArgumentException("file size must not be negative");
            }
            this.maxFileSize = octets;
            return this;
        }

        /**
         * The initial content of a File object (copied).
         *
         * @param content the content
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder content(byte[] content) {
            requireType(identifier.type().equals(ObjectType.FILE), "content");
            this.fileContent = Objects.requireNonNull(content, "content").clone();
            return this;
        }

        /**
         * Buffer_Size of a Trend Log or a Trend Log Multiple (at least 1) or an Event Log (at least
         * {@value LocalObject#MIN_EVENT_LOG_BUFFER_SIZE}), in records; at most the server's
         * {@link ServerLimits#maxLogBufferSize()}, checked when the object is added. Default
         * {@value #DEFAULT_BUFFER_SIZE}.
         *
         * @param records the number of records, 1 or more
         * @return this builder
         * @throws IllegalArgumentException if the number is less than 1, or the option does not apply to this object
         *                                  type
         */
        public Builder bufferSize(int records) {
            requireType(isLog(), "buffer size");
            if (records < 1) {
                throw new IllegalArgumentException("buffer size must be at least 1");
            }
            this.bufferSize = records;
            return this;
        }

        /**
         * Stop_When_Full TRUE: a full log keeps its records instead of overwriting the oldest. A Trend Log or a Trend Log Multiple refuses
         * new records. An Event Log sets its Enable property to FALSE; empty it, then enable it again.
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder stopWhenFull() {
            requireType(isLog(), "stop when full");
            this.stopWhenFull = true;
            return this;
        }

        /**
         * Present_Value writable by the network without a priority array (value objects only).
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder writable() {
            requireType(identifier.type().equals(ObjectType.ANALOG_VALUE)
                    || identifier.type().equals(ObjectType.BINARY_VALUE)
                    || identifier.type().equals(ObjectType.MULTI_STATE_VALUE), "writable()");
            this.access = Access.WRITABLE;
            return this;
        }

        /**
         * Present_Value commandable through a priority array (value objects; outputs always are).
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder commandable() {
            requireType(isPoint(identifier.type()) && !LocalObject.isInputType(identifier.type()), "commandable()");
            this.access = Access.COMMANDABLE;
            return this;
        }

        /**
         * Initial Present_Value; for a commandable object, its Relinquish_Default unless set separately.
         *
         * @param value the value; {@link #build()} checks its datatype and range
         * @return this builder
         */
        public Builder presentValue(BACnetValue value) {
            this.presentValue = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Initial Present_Value of an analog object.
         *
         * @param value the value
         * @return this builder
         */
        public Builder presentValue(float value) {
            return presentValue(new BACnetValue.Real(value));
        }

        /**
         * Initial Present_Value of a binary object.
         *
         * @param active {@code true} for active
         * @return this builder
         */
        public Builder presentValue(boolean active) {
            return presentValue(new BACnetValue.Enumerated(active ? 1 : 0));
        }

        /**
         * Initial Present_Value of a multi-state object (1..Number_Of_States).
         *
         * @param state the state
         * @return this builder
         */
        public Builder presentValue(int state) {
            return presentValue(new BACnetValue.Unsigned(state));
        }

        /**
         * Relinquish_Default of a commandable object.
         *
         * @param value the value; {@link #build()} checks its datatype and range
         * @return this builder
         */
        public Builder relinquishDefault(BACnetValue value) {
            this.relinquishDefault = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * BACnetEngineeringUnits (analog objects), 0..65535; default 95 (no-units).
         *
         * @param units the BACnetEngineeringUnits number
         * @return this builder
         * @throws IllegalArgumentException if the number is out of range, or the option does not apply to this object
         *                                  type
         */
        public Builder units(int units) {
            requireType(isAnalog(identifier.type()), "units");
            if (units < 0 || units > 0xFFFF) {
                throw new IllegalArgumentException("units out of range 0..65535: " + units);
            }
            this.units = units;
            return this;
        }

        /**
         * COV_Increment (analog objects), finite and not negative; default 0 (every change).
         *
         * @param increment the increment
         * @return this builder
         * @throws IllegalArgumentException if the increment is negative or not finite, or the option does not apply to
         *                                  this object type
         */
        public Builder covIncrement(float increment) {
            requireType(isAnalog(identifier.type()), "covIncrement");
            if (!Float.isFinite(increment) || increment < 0) {
                throw new IllegalArgumentException("COV increment must be finite and >= 0");
            }
            this.covIncrement = increment;
            return this;
        }

        /**
         * Min_Pres_Value and Max_Pres_Value (analog objects): writes outside are refused.
         *
         * @param min the Min_Pres_Value
         * @param max the Max_Pres_Value, not less than {@code min}
         * @return this builder
         * @throws IllegalArgumentException if a limit is not finite, {@code min} is more than {@code max}, or the
         *                                  option
         *                                  does not apply to this object type
         */
        public Builder range(float min, float max) {
            requireType(isAnalog(identifier.type()), "range");
            if (!Float.isFinite(min) || !Float.isFinite(max) || min > max) {
                throw new IllegalArgumentException("range must be finite with min <= max");
            }
            this.minPresValue = min;
            this.maxPresValue = max;
            return this;
        }

        /**
         * Polarity REVERSE (binary input and output).
         *
         * @return this builder
         * @throws IllegalArgumentException if the option does not apply to this object type
         */
        public Builder reversePolarity() {
            requireType(identifier.type().equals(ObjectType.BINARY_INPUT)
                    || identifier.type().equals(ObjectType.BINARY_OUTPUT), "polarity");
            this.reversePolarity = true;
            return this;
        }

        /**
         * Active_Text and Inactive_Text (binary objects).
         *
         * @param active   the Active_Text
         * @param inactive the Inactive_Text
         * @return this builder
         * @throws IllegalArgumentException if a text is too long, or the option does not apply to this object type
         */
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

        /**
         * State_Text (multi-state objects): one text per state.
         *
         * @param texts one text for each state, each at most {@value #MAX_TEXT} characters
         * @return this builder
         * @throws IllegalArgumentException if the number of texts is not the number of states, a text is too long, or
         *                                  the
         *                                  option does not apply to this object type
         */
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
         *
         * @param property the property identifier
         * @param value    the value
         * @return this builder
         * @throws IllegalArgumentException if the identifier is not allowed here, or the property is already added
         * @throws IllegalStateException    if the object already has {@value #MAX_ADDED_PROPERTIES} added properties
         */
        public Builder property(PropertyIdentifier property, BACnetValue value) {
            return add(new Property(property, value, false, false));
        }

        /**
         * As {@link #property}, and a network write that the {@link WritePolicy} permits changes it. The new value has
         * the datatype of {@code value}.
         *
         * @param property the property identifier
         * @param value    the first value
         * @return this builder
         * @throws IllegalArgumentException if the identifier is not allowed here, or the property is already added
         * @throws IllegalStateException    if the object already has {@value #MAX_ADDED_PROPERTIES} added properties
         */
        public Builder writableProperty(PropertyIdentifier property, BACnetValue value) {
            return add(new Property(property, value, true, false));
        }

        /**
         * As {@link #property}, for a BACnetARRAY with these elements.
         *
         * @param property the property identifier
         * @param elements the elements
         * @return this builder
         * @throws IllegalArgumentException if the identifier is not allowed here, or the property is already added
         * @throws IllegalStateException    if the object already has {@value #MAX_ADDED_PROPERTIES} added properties
         */
        public Builder arrayProperty(PropertyIdentifier property, List<BACnetValue> elements) {
            return add(new Property(property, new BACnetValue.ValueList(elements), false, true));
        }

        /**
         * As {@link #writableProperty}, for a BACnetARRAY: a network client writes it whole or one element at a time.
         * Its size does not change.
         *
         * @param property the property identifier
         * @param elements the first elements
         * @return this builder
         * @throws IllegalArgumentException if the identifier is not allowed here, or the property is already added
         * @throws IllegalStateException    if the object already has {@value #MAX_ADDED_PROPERTIES} added properties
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

        private void checkStateAlgorithms() {
            if ((changeOfState != null || commandFailureTimeDelay != null) && eventReporting == null) {
                throw new IllegalArgumentException("an event algorithm needs eventReporting(..)");
            }
            if (identifier.type().equals(ObjectType.EVENT_ENROLLMENT)) {
                if (eventReporting == null || monitored == null || eventParameters == null) {
                    throw new IllegalArgumentException(
                            "an Event Enrollment needs eventReporting(..), monitors(..) and eventParameters(..)");
                }
                return;
            }
            if (timeDelayNormal != null && outOfRange == null && changeOfState == null
                    && commandFailureTimeDelay == null) {
                throw new IllegalArgumentException("timeDelayNormal(..) needs an event algorithm");
            }
            if (changeOfState == null) {
                return;
            }
            boolean binary = isBinary(identifier.type());
            if (binary && (changeOfState.alarmValues().size() != 1 || !changeOfState.faultValues().isEmpty())) {
                throw new IllegalArgumentException("a binary object has one alarm value and no fault value");
            }
            int first = binary ? 0 : 1;
            int last = binary ? 1 : numberOfStates;
            for (List<Integer> states : List.of(changeOfState.alarmValues(), changeOfState.faultValues())) {
                for (int s : states) {
                    if (s < first || s > last) {
                        throw new IllegalArgumentException("state out of range " + first + ".." + last + ": " + s);
                    }
                }
            }
        }

        private void checkTrend(boolean fed) {
            if ((logInterval != null || alignIntervals) && fed) {
                throw new IllegalArgumentException("a log interval needs logDeviceObjectProperty(..)");
            }
            if (alignIntervals && (logInterval == null || intervalOffset.compareTo(logInterval) >= 0)) {
                throw new IllegalArgumentException("interval offset must be shorter than the log interval");
            }
            if ((startTime != null || stopTime != null) && fed) {
                throw new IllegalArgumentException("a log window needs logDeviceObjectProperty(..)");
            }
            if (logsChanges && (fed || logInterval != null)) {
                throw new IllegalArgumentException("logChanges() needs logDeviceObjectProperty(..) and no log interval");
            }
        }

        /**
         * Builds the object.
         *
         * @return the object
         * @throws IllegalArgumentException if the initial value or relinquish default has the wrong datatype or range
         */
        public LocalObject build() {
            ObjectType t = identifier.type();
            if (outOfRange != null && eventReporting == null) {
                throw new IllegalArgumentException("the out-of-range algorithm needs eventReporting(..)");
            }
            checkStateAlgorithms();
            if (t.equals(ObjectType.ALERT_ENROLLMENT)
                    && (eventReporting == null || !eventReporting.eventType().equals(EventType.EXTENDED))) {
                throw new IllegalArgumentException(
                        "an Alert Enrollment needs eventReporting(..) with the event type extended");
            }
            if (t.equals(ObjectType.EVENT_LOG) && bufferSize < MIN_EVENT_LOG_BUFFER_SIZE) {
                throw new IllegalArgumentException("the buffer size of an Event Log is at least "
                        + MIN_EVENT_LOG_BUFFER_SIZE);
            }
            if (isTrend()) {
                checkTrend(t.equals(ObjectType.TREND_LOG) && logMembers.isEmpty());
            }
            if (highestPriorityForWriting != null
                    && highestPriorityForWriting.level() > priorityForWriting.level()) {
                throw new IllegalArgumentException("the priority for writing is above the highest one allowed");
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

    private static final BACnetValue.Date ANY_DATE = new BACnetValue.Date(BACnetValue.Date.UNSPECIFIED,
            BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED);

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
