package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.DateRange;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * A Schedule object: it calculates its Present_Value from the time, and knows which of its members do not have this
 * value yet. {@link DatabaseSchedules} and {@link ScheduledWriter} write the members. Accessed under the
 * {@link ObjectDatabase} lock.
 */
final class ScheduleObject implements ServedObject {

    /** BACnetReliability no-fault-detected. */
    static final int NO_FAULT = 0;
    /** BACnetReliability configuration-error. */
    static final int CONFIGURATION_ERROR = 10;
    /** BACnetReliability communication-failure. */
    static final int COMMUNICATION_FAILURE = 12;

    private static final Datatype<List<DailySchedule>> WEEK = Datatypes.listOf(DailySchedule.TYPE);
    private static final Datatype<List<SpecialEvent>> EVENTS = Datatypes.listOf(SpecialEvent.TYPE);
    private static final Datatype<List<DeviceObjectPropertyReference>> REFERENCES =
            Datatypes.listOf(DeviceObjectPropertyReference.TYPE);
    /** What a bigger Exception_Schedule gets: an event that has no effect. */
    private static final SpecialEvent NO_EVENT = new SpecialEvent(
            new SpecialEventPeriod.OfCalendarEntry(new CalendarEntry.OfDate(new BACnetValue.Date(
                    BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED,
                    BACnetValue.Date.UNSPECIFIED))), List.of(), 16);

    private static final Set<PropertyIdentifier> WRITABLE = Set.of(PropertyIdentifier.PRESENT_VALUE,
            PropertyIdentifier.OUT_OF_SERVICE, PropertyIdentifier.EFFECTIVE_PERIOD, PropertyIdentifier.WEEKLY_SCHEDULE,
            PropertyIdentifier.EXCEPTION_SCHEDULE, PropertyIdentifier.SCHEDULE_DEFAULT,
            PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, PropertyIdentifier.PRIORITY_FOR_WRITING,
            PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION);
    private static final Set<PropertyIdentifier> OPTIONAL = Set.of(PropertyIdentifier.DESCRIPTION,
            PropertyIdentifier.WEEKLY_SCHEDULE, PropertyIdentifier.EXCEPTION_SCHEDULE,
            PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION);
    private static final Set<PropertyIdentifier> ARRAYS = Set.of(PropertyIdentifier.PROPERTY_LIST,
            PropertyIdentifier.WEEKLY_SCHEDULE, PropertyIdentifier.EXCEPTION_SCHEDULE);

    /**
     * What the server allows.
     *
     * @param device     the Device object of the server
     * @param maxEntries the largest number of time values and special events of one schedule
     * @param maxTargets the largest number of members
     * @param remote     whether a member can be on another device
     */
    record Rules(ObjectIdentifier device, int maxEntries, int maxTargets, boolean remote) {
    }

    /** Why a member does not have the value: {@code answered} when the member, or the server, refused the write. */
    record Failure(boolean answered, String text) {
    }

    /** A member of the list, and the last action that was carried out on it. */
    private static final class Member {
        final DeviceObjectPropertyReference reference;
        long written;
        Failure failure;

        Member(DeviceObjectPropertyReference reference) {
            this.reference = reference;
        }

        Member copy() {
            Member m = new Member(reference);
            m.written = written;
            m.failure = failure;
            return m;
        }
    }

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final Rules rules;
    /** The Calendar object of an identifier, or {@code null}. */
    private final Function<ObjectIdentifier, CalendarObject> calendars;
    private DateRange effective;
    private List<DailySchedule> weekly;
    private List<SpecialEvent> exceptions;
    private BACnetValue scheduleDefault;
    private List<Member> members;
    private int priority;
    private boolean writeEvery;
    private boolean outOfService;
    private BACnetValue presentValue;
    private ScheduleRules.Source source;
    private int reliability;
    /** The number of the last action: a member with a lower number waits for its write. */
    private long action = 1;
    /** The stored present value, while the stored state is applied. */
    private BACnetValue held;

    /** @throws IllegalArgumentException when a member is refused, or there are too many members or time values */
    ScheduleObject(LocalObject spec, Rules rules, Function<ObjectIdentifier, CalendarObject> calendars,
                   LocalDateTime now) {
        this.spec = spec;
        this.added = new AddedProperties(spec.addedProperties());
        this.rules = rules;
        this.calendars = calendars;
        this.effective = spec.effectivePeriod();
        this.weekly = spec.weeklySchedule();
        this.exceptions = spec.exceptionSchedule();
        this.scheduleDefault = spec.scheduleDefault();
        this.priority = spec.priorityForWriting().level();
        this.writeEvery = spec.writeEveryScheduledAction().orElse(false);
        if (entries(weekly, exceptions) > rules.maxEntries()) {
            throw new IllegalArgumentException("more than " + rules.maxEntries() + " time values and special events");
        }
        if (spec.scheduleTargets().size() > rules.maxTargets()) {
            throw new IllegalArgumentException("more than " + rules.maxTargets() + " schedule targets");
        }
        for (DeviceObjectPropertyReference r : spec.scheduleTargets()) {
            String refused = refusal(r);
            if (refused != null) {
                throw new IllegalArgumentException("schedule target refused: " + refused);
            }
        }
        this.members = new ArrayList<>(spec.scheduleTargets().stream().map(Member::new).toList());
        this.presentValue = scheduleDefault;
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.EFFECTIVE_PERIOD,
                PropertyIdentifier.WEEKLY_SCHEDULE, PropertyIdentifier.EXCEPTION_SCHEDULE,
                PropertyIdentifier.SCHEDULE_DEFAULT, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES,
                PropertyIdentifier.PRIORITY_FOR_WRITING, PropertyIdentifier.STATUS_FLAGS,
                PropertyIdentifier.RELIABILITY, PropertyIdentifier.OUT_OF_SERVICE));
        if (spec.writeEveryScheduledAction().isPresent()) {
            p.add(PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION);
        }
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
        evaluate(now);
    }

    private ScheduleObject(ScheduleObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.rules = o.rules;
        this.calendars = o.calendars;
        this.effective = o.effective;
        this.weekly = o.weekly;
        this.exceptions = o.exceptions;
        this.scheduleDefault = o.scheduleDefault;
        this.members = new ArrayList<>(o.members.stream().map(Member::copy).toList());
        this.priority = o.priority;
        this.writeEvery = o.writeEvery;
        this.outOfService = o.outOfService;
        this.presentValue = o.presentValue;
        this.source = o.source;
        this.reliability = o.reliability;
        this.action = o.action;
    }

    @Override
    public ServedObject copy() {
        return new ScheduleObject(this);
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
        return added.contains(p) || OPTIONAL.contains(p);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || ARRAYS.contains(p);
    }

    // ---- calculation --------------------------------------------------------------------------------------------

    /**
     * Calculates Present_Value, unless the object is out of service.
     *
     * @return {@code true} when the members have to be written, or the Reliability changed
     */
    @Override
    public boolean evaluate(LocalDateTime now) {
        long before = action;
        if (!outOfService) {
            ScheduleRules.Current current = ScheduleRules.current(effective, weekly, exceptions, scheduleDefault, now,
                    id -> {
                        CalendarObject c = calendars.apply(id);
                        return c != null && c.presentValue();
                    });
            if (!current.value().equals(presentValue)
                    || writeEvery && current.source() != null && !current.source().equals(source)) {
                action++;
            }
            presentValue = current.value();
            source = current.source();
        }
        return reliabilityChanged() || action != before;
    }

    BACnetValue presentValue() {
        return presentValue;
    }

    boolean outOfService() {
        return outOfService;
    }

    int priority() {
        return priority;
    }

    /** Whether a special event refers to this Calendar object. */
    boolean refersTo(ObjectIdentifier calendar) {
        return exceptions.stream().anyMatch(e -> e.period() instanceof SpecialEventPeriod.OfCalendarReference r
                && r.value().equals(calendar));
    }

    /** Calculates Reliability; {@code true} when it changed. */
    private boolean reliabilityChanged() {
        int before = reliability;
        reliability = isMisconfigured() || members.stream().anyMatch(m -> m.failure != null && m.failure.answered())
                ? CONFIGURATION_ERROR
                : members.stream().anyMatch(m -> m.failure != null) ? COMMUNICATION_FAILURE : NO_FAULT;
        return reliability != before;
    }

    /** A special event refers to a Calendar that does not exist, or the values have more than one datatype. */
    private boolean isMisconfigured() {
        Class<?> datatype = null;
        for (BACnetValue v : values()) {
            if (!(v instanceof BACnetValue.Null)) {
                if (datatype != null && datatype != v.getClass()) {
                    return true;
                }
                datatype = v.getClass();
            }
        }
        return exceptions.stream().anyMatch(e -> e.period() instanceof SpecialEventPeriod.OfCalendarReference r
                && calendars.apply(r.value()) == null);
    }

    /** Every value that the object can take while it is in service. */
    private List<BACnetValue> values() {
        List<BACnetValue> out = new ArrayList<>();
        out.add(scheduleDefault);
        weekly.forEach(d -> d.daySchedule().forEach(v -> out.add(v.value())));
        exceptions.forEach(e -> e.listOfTimeValues().forEach(v -> out.add(v.value())));
        return out;
    }

    // ---- members ------------------------------------------------------------------------------------------------

    List<DeviceObjectPropertyReference> references() {
        return members.stream().map(m -> m.reference).toList();
    }

    /** Whether the member is on another device. */
    boolean isRemote(DeviceObjectPropertyReference r) {
        return r.deviceIdentifier().isPresent() && !r.deviceIdentifier().get().equals(rules.device());
    }

    /** Whether the reference stands for no member: the instance says that it was never set. */
    static boolean isUnset(DeviceObjectPropertyReference r) {
        return r.objectIdentifier().instance() == ObjectIdentifier.WILDCARD_INSTANCE
                || r.deviceIdentifier().map(d -> d.instance() == ObjectIdentifier.WILDCARD_INSTANCE).orElse(false);
    }

    /** The members that wait for a write of the present value. */
    List<DeviceObjectPropertyReference> due(boolean remote) {
        return members.stream().filter(m -> m.written < action && isRemote(m.reference) == remote
                && !isUnset(m.reference)).map(m -> m.reference).distinct().toList();
    }

    /** The member has the present value, or a writer has taken the write over. */
    void done(DeviceObjectPropertyReference reference) {
        members.stream().filter(m -> m.reference.equals(reference)).forEach(m -> m.written = action);
    }

    /** The object is gone: one that comes back with its identifier needs the value again. */
    void gone(ObjectIdentifier object) {
        members.stream().filter(m -> !isRemote(m.reference) && m.reference.objectIdentifier().equals(object))
                .forEach(m -> m.written = 0);
    }

    /**
     * The outcome of a write.
     *
     * @param failure why the member does not have the value, or {@code null} after a success
     * @return {@code true} when the failure is another one than before; a success returns {@code false}
     */
    boolean outcome(DeviceObjectPropertyReference reference, Failure failure) {
        boolean news = false;
        for (Member m : members) {
            if (m.reference.equals(reference)) {
                news |= failure != null && !failure.equals(m.failure);
                m.failure = failure;
            }
        }
        reliabilityChanged();
        return news;
    }

    int reliability() {
        return reliability;
    }

    private static boolean isDevice(DeviceObjectPropertyReference r) {
        return r.deviceIdentifier().map(d -> d.type().equals(ObjectType.DEVICE)).orElse(true);
    }

    /** The members in a value for List_Of_Object_Property_References, as {@link #set} takes them. */
    static List<DeviceObjectPropertyReference> targets(BACnetValue value) throws PropertyException {
        return decode(REFERENCES, value);
    }

    /** Why a member is refused, or {@code null}. */
    private String refusal(DeviceObjectPropertyReference r) {
        if (!isDevice(r)) {
            return "the device identifier is not one of a device";
        }
        if (r.objectIdentifier().type().equals(ObjectType.SCHEDULE) && !isRemote(r)) {
            return "a Schedule object of this server";
        }
        return isRemote(r) && !rules.remote() && !isUnset(r) ? "a property of another device" : null;
    }

    // ---- properties ---------------------------------------------------------------------------------------------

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
        } else if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            return presentValue;
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(false, reliability != NO_FAULT, false, outOfService);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(reliability);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            return new BACnetValue.Bool(outOfService);
        } else if (p.equals(PropertyIdentifier.EFFECTIVE_PERIOD)) {
            return DateRange.TYPE.encode(effective);
        } else if (p.equals(PropertyIdentifier.WEEKLY_SCHEDULE)) {
            return new BACnetValue.ValueList(weekly.stream().map(DailySchedule.TYPE::encode).toList());
        } else if (p.equals(PropertyIdentifier.EXCEPTION_SCHEDULE)) {
            return new BACnetValue.ValueList(exceptions.stream().map(SpecialEvent.TYPE::encode).toList());
        } else if (p.equals(PropertyIdentifier.SCHEDULE_DEFAULT)) {
            return scheduleDefault;
        } else if (p.equals(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES)) {
            return REFERENCES.encode(references());
        } else if (p.equals(PropertyIdentifier.PRIORITY_FOR_WRITING)) {
            return new BACnetValue.Unsigned(priority);
        } else if (p.equals(PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION)) {
            return new BACnetValue.Bool(writeEvery);
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** The properties that a permitted write, or the application, changes. */
    static boolean isWritable(PropertyIdentifier p) {
        return WRITABLE.contains(p);
    }

    /**
     * A write from the network: as {@link #set}, and the priority stays in what the application allows.
     *
     * @throws PropertyException the property, the datatype, the range or the index is wrong, or a member is refused
     */
    void write(PropertyReference ref, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (ref.property().equals(PropertyIdentifier.PRIORITY_FOR_WRITING) && value instanceof BACnetValue.Unsigned u
                && u.value() >= 1 && u.value() < spec.highestPriorityForWriting().level()) {
            throw PropertyException.valueOutOfRange();
        }
        set(ref, value, now);
    }

    /** Writes a property, calculates Present_Value, and makes the members that need the value wait for it. */
    void set(PropertyReference ref, BACnetValue value, LocalDateTime now) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent() && !ARRAYS.contains(p)) {
            throw PropertyException.notAnArray();
        }
        if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            writePresentValue(value);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            outOfService = ServerValues.bool(value);
        } else if (p.equals(PropertyIdentifier.EFFECTIVE_PERIOD)) {
            DateRange range = decode(DateRange.TYPE, value);
            PropertyException.check(ScheduleRules.problem(range));
            effective = range;
        } else if (p.equals(PropertyIdentifier.WEEKLY_SCHEDULE)) {
            writeWeekly(ref, value);
        } else if (p.equals(PropertyIdentifier.EXCEPTION_SCHEDULE)) {
            writeExceptions(ref, value);
        } else if (p.equals(PropertyIdentifier.SCHEDULE_DEFAULT)) {
            scheduleDefault = primitive(value);
        } else if (p.equals(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES)) {
            writeMembers(targets(value));
        } else if (p.equals(PropertyIdentifier.PRIORITY_FOR_WRITING)) {
            writePriority(ServerValues.unsigned(value, Priority.LOWEST.level()));
        } else {
            writeEvery = ServerValues.bool(value);
        }
        evaluate(now);
    }

    /** The datatype of the present value stays the one of the schedule. */
    private void writePresentValue(BACnetValue value) throws PropertyException {
        if (!outOfService) {
            throw PropertyException.writeAccessDenied();
        }
        primitive(value);
        if (!(value instanceof BACnetValue.Null) && values().stream().anyMatch(
                v -> !(v instanceof BACnetValue.Null) && v.getClass() != value.getClass())) {
            throw PropertyException.invalidDatatype();
        }
        presentValue = value;
        action++; // a written value goes to the members, also when it is the same one
    }

    private void writePriority(long value) throws PropertyException {
        if (value < 1) {
            throw PropertyException.valueOutOfRange();
        }
        if (value != priority) {
            priority = (int) value;
            action++; // the members do not have the value at this priority
        }
    }

    private void writeWeekly(PropertyReference ref, BACnetValue value) throws PropertyException {
        List<DailySchedule> next;
        if (ref.arrayIndex().isPresent()) {
            long index = ref.arrayIndex().getAsLong();
            if (index == 0) {
                throw PropertyException.writeAccessDenied(); // the size of the array is fixed
            }
            if (index < 0 || index > ScheduleRules.DAYS) {
                throw PropertyException.invalidArrayIndex();
            }
            next = new ArrayList<>(weekly);
            next.set((int) index - 1, decode(DailySchedule.TYPE, value));
        } else {
            next = decode(WEEK, value);
            if (next.size() != ScheduleRules.DAYS) {
                throw PropertyException.valueOutOfRange();
            }
        }
        for (DailySchedule d : next) {
            PropertyException.check(ScheduleRules.problem(d.daySchedule()));
        }
        checkSize(next, exceptions);
        weekly = List.copyOf(next);
    }

    private void writeExceptions(PropertyReference ref, BACnetValue value) throws PropertyException {
        List<SpecialEvent> next;
        if (ref.arrayIndex().isPresent()) {
            long index = ref.arrayIndex().getAsLong();
            next = new ArrayList<>(exceptions);
            if (index == 0) {
                long size = ServerValues.unsigned(value);
                if (size > rules.maxEntries()) {
                    throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
                }
                while (next.size() > size) {
                    next.remove(next.size() - 1);
                }
                while (next.size() < size) {
                    next.add(NO_EVENT);
                }
            } else {
                if (index < 0 || index > next.size()) {
                    throw PropertyException.invalidArrayIndex();
                }
                next.set((int) index - 1, decode(SpecialEvent.TYPE, value));
            }
        } else {
            next = decode(EVENTS, value);
        }
        for (SpecialEvent e : next) {
            PropertyException.check(ScheduleRules.problem(e));
        }
        checkSize(weekly, next);
        exceptions = List.copyOf(next);
    }

    private void writeMembers(List<DeviceObjectPropertyReference> next) throws PropertyException {
        if (next.size() > rules.maxTargets()) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        for (DeviceObjectPropertyReference r : next) {
            if (refusal(r) != null) {
                throw isRemote(r) && isDevice(r) ? new PropertyException(ErrorClass.PROPERTY,
                        ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED) : PropertyException.valueOutOfRange();
            }
        }
        List<Member> list = new ArrayList<>();
        for (DeviceObjectPropertyReference r : next) {
            // A member that was there keeps what it has; a new one waits for its first write.
            list.add(members.stream().filter(m -> m.reference.equals(r)).findFirst().map(Member::copy)
                    .orElseGet(() -> new Member(r)));
        }
        members = list;
    }

    private static int entries(List<DailySchedule> weekly, List<SpecialEvent> exceptions) {
        return exceptions.size() + weekly.stream().mapToInt(d -> d.daySchedule().size()).sum()
                + exceptions.stream().mapToInt(e -> e.listOfTimeValues().size()).sum();
    }

    private void checkSize(List<DailySchedule> week, List<SpecialEvent> events) throws PropertyException {
        if (entries(week, events) > rules.maxEntries()) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
    }

    private static BACnetValue primitive(BACnetValue value) throws PropertyException {
        if (!ScheduleRules.isPrimitive(value)) {
            throw PropertyException.invalidDatatype();
        }
        return value;
    }

    private static <T> T decode(Datatype<T> datatype, BACnetValue value) throws PropertyException {
        try {
            return datatype.decode(ServerValues.flat(value));
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
    }

    // ---- stored state -------------------------------------------------------------------------------------------

    /**
     * Applies a stored value at start. What the options of the application do not allow any more does not make the
     * stored schedule useless: such members go, and the priority becomes the highest one allowed.
     */
    void restore(PropertyIdentifier p, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            held = primitive(value);
        } else if (p.equals(PropertyIdentifier.PRIORITY_FOR_WRITING)) {
            long stored = ServerValues.unsigned(value, Priority.LOWEST.level());
            writePriority(Math.max(stored, spec.highestPriorityForWriting().level()));
        } else if (p.equals(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES)) {
            writeMembers(targets(value).stream().filter(r -> refusal(r) == null).toList());
        } else {
            set(PropertyReference.of(p), value, now);
        }
        if (outOfService && held != null) { // in service, it is calculated from the current time
            presentValue = held;
        }
    }
}
