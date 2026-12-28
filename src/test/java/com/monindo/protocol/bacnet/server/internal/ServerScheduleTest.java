package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.ANY;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.at;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.date;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.everyDay;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.real;
import static com.monindo.protocol.bacnet.server.internal.ScheduleRulesTest.today;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ScheduledWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.DateRange;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import java.net.InetAddress;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The Schedule and Calendar objects of the server at work, with a clock that the tests move. */
@Timeout(60)
class ServerScheduleTest {

    private static final DeviceIdentifier DEVICE = ServerLoopbackTest.DEVICE;
    private static final ObjectIdentifier SCHEDULE = ObjectIdentifier.of(ObjectType.SCHEDULE, 1);
    private static final ObjectIdentifier CALENDAR = ObjectIdentifier.of(ObjectType.CALENDAR, 1);
    private static final ObjectIdentifier VALVE = ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1);
    private static final ObjectIdentifier SETPOINT = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
    /** A Friday. */
    private static final LocalDateTime MORNING = LocalDateTime.of(2027, 1, 15, 7, 59, 59);
    private static final BACnetValue NULL = BACnetValue.Null.INSTANCE;

    private final TestClock clock = new TestClock("Europe/Paris", MORNING);
    private final List<ScheduledWrite> writes = new CopyOnWriteArrayList<>();

    private static DeviceObjectPropertyReference member(ObjectIdentifier object) {
        return new DeviceObjectPropertyReference(object, PropertyIdentifier.PRESENT_VALUE, Optional.empty(),
                Optional.empty());
    }

    private static DeviceObjectPropertyReference member(ObjectIdentifier object, int device) {
        return new DeviceObjectPropertyReference(object, PropertyIdentifier.PRESENT_VALUE, Optional.empty(),
                Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, device)));
    }

    /** From 8:00 to 17:00 each day 50 %, else the priority is released. */
    private static LocalObject.Builder officeHours() {
        return LocalObject.schedule(1, "Office hours").weeklySchedule(everyDay(at(8, 0, real(50)), at(17, 0, NULL)))
                .scheduleTarget(VALVE);
    }

    private LoopbackPair start(Consumer<BACnetServer.Builder> custom, LocalObject... objects) throws Exception {
        return LoopbackPair.start(b -> {
            b.clock(clock).scheduledWriteListener(writes::add).writePolicy(w -> true).listElementPolicy(c -> true);
            custom.accept(b);
        }, s -> List.of(objects).forEach(s::addObject));
    }

    private LoopbackPair start(LocalObject... objects) throws Exception {
        return start(b -> { }, objects);
    }

    private static ObjectDatabase database(LoopbackPair p) {
        return ((DefaultBACnetServer) p.server).database();
    }

    private void to(LoopbackPair p, LocalDateTime now) {
        clock.set(now);
        database(p).tick();
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(DEVICE, o, id));
    }

    private static void write(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id, BACnetValue value)
            throws Exception {
        await(p.client.writeProperty(DEVICE, o, PropertyReference.of(id), value));
    }

    private static BACnetError refused(LoopbackPair p, PropertyReference ref, BACnetValue value) {
        return errorOf(p.client.writeProperty(DEVICE, SCHEDULE, ref, value));
    }

    private static BACnetError refused(LoopbackPair p, PropertyIdentifier id, BACnetValue value) {
        return refused(p, PropertyReference.of(id), value);
    }

    private static BACnetError property(ErrorCode code) {
        return new BACnetError(ErrorClass.PROPERTY, code);
    }

    private static BACnetValue week(List<DailySchedule> days) {
        return Datatypes.listOf(DailySchedule.TYPE).encode(days);
    }

    private static BACnetValue events(SpecialEvent... events) {
        return Datatypes.listOf(SpecialEvent.TYPE).encode(List.of(events));
    }

    private static BACnetValue members(DeviceObjectPropertyReference... members) {
        return Datatypes.listOf(DeviceObjectPropertyReference.TYPE).encode(List.of(members));
    }

    private static BACnetValue dates(CalendarEntry... entries) {
        return Datatypes.listOf(CalendarEntry.TYPE).encode(List.of(entries));
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("the condition did not become true");
    }

    private static BACnetValue slot(LoopbackPair p, int priority) throws Exception {
        return ((BACnetValue.ValueList) read(p, VALVE, PropertyIdentifier.PRIORITY_ARRAY)).values().get(priority - 1);
    }

    @Test
    @Requirement({"REQ-SCH-004", "REQ-SCH-009"})
    void aTransitionWritesTheMembersAndNullReleasesThePriority() throws Exception {
        try (LoopbackPair p = start(officeHours().priorityForWriting(Priority.of(10)).build())) {
            assertThat(read(p, SCHEDULE, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(NULL);
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(0));
            to(p, MORNING.withHour(8).withMinute(0).withSecond(0));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(real(50));
            assertThat(read(p, VALVE, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(real(50));
            assertThat(slot(p, 10)).isEqualTo(real(50));
            to(p, MORNING.withHour(12));
            to(p, MORNING.withHour(17).withMinute(0));
            assertThat(slot(p, 10)).isEqualTo(NULL);
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(0));
            until(() -> writes.size() == 3);
            assertThat(writes).extracting(ScheduledWrite::value).containsExactly(NULL, real(50), NULL);
            assertThat(writes).allSatisfy(w -> {
                assertThat(w.schedule()).isEqualTo(SCHEDULE);
                assertThat(w.target()).isEqualTo(member(VALVE));
                assertThat(w.priority()).isEqualTo(Priority.of(10));
                assertThat(w.failure()).isEmpty();
            });
            assertThat(p.server.statistics().scheduledWrites()).isEqualTo(3);
        }
    }

    @Test
    @Requirement("REQ-SCH-009")
    void everyActionIsWrittenOnlyWhenAsked() throws Exception {
        LocalObject.Builder b = LocalObject.schedule(1, "s").scheduleTarget(VALVE)
                .weeklySchedule(everyDay(at(8, 0, real(50)), at(9, 0, real(50)), at(10, 0, real(50))));
        try (LoopbackPair p = start(b.writeEveryScheduledAction(false).build())) {
            to(p, MORNING.withHour(8));
            to(p, MORNING.withHour(9));
            until(() -> writes.size() == 2);
            write(p, SCHEDULE, PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION, new BACnetValue.Bool(true));
            to(p, MORNING.withHour(9).withMinute(59));
            to(p, MORNING.withHour(10));
            to(p, MORNING.withHour(10).withSecond(1));
            until(() -> writes.size() == 3);
            Thread.sleep(100);
            assertThat(writes).hasSize(3);
        }
        assertThat(b.build().writeEveryScheduledAction()).contains(false);
        try (LoopbackPair p = start(officeHours().build())) {
            assertThat(errorOf(p.client.readProperty(DEVICE, SCHEDULE,
                    PropertyIdentifier.WRITE_EVERY_SCHEDULED_ACTION))).isEqualTo(property(ErrorCode.UNKNOWN_PROPERTY));
        }
    }

    @Test
    @Requirement({"REQ-SCH-009", "REQ-SCH-012", "REQ-SCH-013"})
    void aFailedMemberIsShownAndDoesNotStopTheOthers() throws Exception {
        ObjectIdentifier later = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 77);
        try (LoopbackPair p = start(LocalObject.schedule(1, "s").scheduleDefault(real(20)).scheduleTargets(
                List.of(member(later), member(ObjectIdentifier.of(ObjectType.DEVICE, ServerLoopbackTest.INSTANCE)),
                        member(SETPOINT))).build())) {
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(10));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.STATUS_FLAGS))
                    .isEqualTo(new BACnetValue.BitString(false, true, false, false));
            p.awaitEvent(DiagnosticEvent.Kind.SCHEDULED_WRITE_FAILED);
            to(p, MORNING.plusSeconds(1));
            to(p, MORNING.plusSeconds(2));
            until(() -> writes.size() == 3);
            assertThat(writes).filteredOn(w -> w.failure().isPresent()).hasSize(2);
            assertThat(p.server.statistics().scheduledWritesFailed()).as("tried again quietly").isEqualTo(2);

            p.server.addObject(LocalObject.analogValue(77, "Later").writable().build());
            to(p, MORNING.plusSeconds(3));
            assertThat(p.server.presentValue(later)).as("written once the object is there").isEqualTo(real(20));
            p.server.removeObject(later);
            to(p, MORNING.plusSeconds(4));
            p.server.addObject(LocalObject.analogValue(77, "Again").writable().build());
            to(p, MORNING.plusSeconds(5));
            assertThat(p.server.presentValue(later)).as("an object that comes back").isEqualTo(real(20));
            write(p, SCHEDULE, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(member(later)));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(0));
        }
    }

    @Test
    @Requirement("REQ-SCH-009")
    void aNewMemberAndANewPriorityAreWrittenAtOnce() throws Exception {
        try (LoopbackPair p = start(LocalObject.schedule(1, "s").scheduleDefault(real(20)).scheduleTarget(VALVE)
                .highestPriorityForWriting(Priority.of(8)).build())) {
            await(p.client.addListElement(DEVICE, SCHEDULE,
                    PropertyReference.of(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES),
                    members(member(SETPOINT))));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
            until(() -> writes.size() == 2);
            write(p, SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING, new BACnetValue.Unsigned(8));
            assertThat(slot(p, 8)).isEqualTo(real(20));
            assertThat(slot(p, 16)).as("the old priority keeps its value").isEqualTo(real(20));
            assertThat(refused(p, PropertyIdentifier.PRIORITY_FOR_WRITING, new BACnetValue.Unsigned(17)))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
        }
    }

    @Test
    @Requirement("REQ-SCH-010")
    void outOfServiceTheWrittenValueGoesToTheMembers() throws Exception {
        try (LoopbackPair p = start(officeHours().build())) {
            assertThat(refused(p, PropertyIdentifier.PRESENT_VALUE, real(7)))
                    .isEqualTo(property(ErrorCode.WRITE_ACCESS_DENIED));
            assertThatThrownBy(() -> p.server.updatePresentValue(SCHEDULE, real(7)))
                    .isInstanceOf(IllegalStateException.class);
            write(p, SCHEDULE, PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Bool(true));
            assertThat(p.server.outOfService(SCHEDULE)).isTrue();
            to(p, MORNING.withHour(9));
            assertThat(p.server.presentValue(SCHEDULE)).as("nothing is calculated").isEqualTo(NULL);
            write(p, SCHEDULE, PropertyIdentifier.PRESENT_VALUE, real(7));
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(7));
            assertThat(refused(p, PropertyIdentifier.PRESENT_VALUE, new BACnetValue.Bool(true)))
                    .isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            p.server.updatePresentValue(SCHEDULE, real(8));
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(8));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.STATUS_FLAGS))
                    .isEqualTo(new BACnetValue.BitString(false, false, false, true));
            p.server.setOutOfService(SCHEDULE, false);
            assertThat(p.server.presentValue(VALVE)).as("calculated again").isEqualTo(real(50));
        }
    }

    @Test
    @Requirement("REQ-SCH-011")
    void theTimeOfTheDeviceDecidesAlsoAfterAJump() throws Exception {
        LocalObject s = LocalObject.schedule(1, "s").scheduleTarget(SETPOINT).scheduleDefault(real(15))
                .weeklySchedule(everyDay(at(2, 30, real(22)), at(4, 0, real(24)))).build();
        clock.set(LocalDateTime.of(2027, 3, 28, 1, 59, 59));
        try (LoopbackPair p = start(s)) {
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(15));
            clock.set(Instant.parse("2027-03-28T01:00:00Z")); // 03:00: 02:30 did not exist
            database(p).tick();
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(22));
            assertThat(read(p, DEVICE.objectIdentifier(), PropertyIdentifier.LOCAL_TIME))
                    .isEqualTo(new BACnetValue.Time(3, 0, 0, 0));
            assertThat(read(p, DEVICE.objectIdentifier(), PropertyIdentifier.DAYLIGHT_SAVINGS_STATUS))
                    .isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, DEVICE.objectIdentifier(), PropertyIdentifier.UTC_OFFSET))
                    .isEqualTo(new BACnetValue.Signed(-60));
            clock.set(Instant.parse("2027-10-31T00:59:00Z")); // 02:59, the first time
            database(p).tick();
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(22));
            clock.set(Instant.parse("2027-10-31T01:00:00Z")); // 02:00 again
            database(p).tick();
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(15));
            to(p, LocalDateTime.of(2027, 11, 1, 23, 0));
            assertThat(p.server.presentValue(SETPOINT)).as("a jump forward").isEqualTo(real(24));
            to(p, LocalDateTime.of(2027, 11, 1, 3, 0));
            assertThat(p.server.presentValue(SETPOINT)).as("a jump back").isEqualTo(real(22));
            to(p, LocalDateTime.of(2027, 11, 2, 0, 0));
            assertThat(p.server.presentValue(SETPOINT)).as("midnight").isEqualTo(real(15));
        }
    }

    @Test
    @Requirement({"REQ-SCH-002", "REQ-SCH-008"})
    void aScheduleFollowsItsCalendar() throws Exception {
        LocalObject s = LocalObject.schedule(1, "s").scheduleTarget(SETPOINT).scheduleDefault(real(20))
                .exceptionSchedule(List.of(new SpecialEvent(new SpecialEventPeriod.OfCalendarReference(CALENDAR),
                        List.of(at(0, 0, real(12))), 1))).build();
        try (LoopbackPair p = start(s)) {
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).as("no such calendar")
                    .isEqualTo(new BACnetValue.Enumerated(10));
            p.server.addObject(LocalObject.calendar(1, "Holidays").description("d").build());
            to(p, MORNING);
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, CALENDAR, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Bool(false));
            write(p, CALENDAR, PropertyIdentifier.DATE_LIST, dates(date(2027, 1, 15, ANY)));
            assertThat(read(p, CALENDAR, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(p.server.presentValue(SETPOINT)).as("at once").isEqualTo(real(12));
            to(p, MORNING.plusDays(1));
            assertThat(p.server.presentValue(CALENDAR)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
            await(p.client.addListElement(DEVICE, CALENDAR, PropertyReference.of(PropertyIdentifier.DATE_LIST),
                    dates(date(2027, 1, 16, ANY))));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(12));
            p.server.setProperty(CALENDAR, PropertyIdentifier.DATE_LIST, dates());
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
            assertThat(errorOf(p.client.writeProperty(DEVICE, CALENDAR,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Bool(true))))
                    .isEqualTo(property(ErrorCode.WRITE_ACCESS_DENIED));
            p.server.setProperty(CALENDAR, PropertyIdentifier.DATE_LIST, dates(date(ANY, ANY, ANY, ANY)));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(12));
            p.server.removeObject(CALENDAR);
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
        }
    }

    @Test
    @Requirement({"REQ-SCH-001", "REQ-SCH-012"})
    void aConfigurationThatIsNotValidIsRefusedAndChangesNothing() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxScheduleEntries(20).maxScheduleTargets(2)
                .build()), officeHours().build())) {
            BACnetValue before = read(p, SCHEDULE, PropertyIdentifier.WEEKLY_SCHEDULE);
            assertThat(refused(p, PropertyIdentifier.WEEKLY_SCHEDULE, week(everyDay().subList(0, 6))))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(refused(p, PropertyIdentifier.WEEKLY_SCHEDULE,
                    week(everyDay(at(8, 0, real(1)), at(8, 0, real(2))))))
                    .isEqualTo(property(ErrorCode.DUPLICATE_ENTRY));
            assertThat(refused(p, PropertyIdentifier.WEEKLY_SCHEDULE, week(everyDay(at(ANY, 0, real(1))))))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(refused(p, PropertyIdentifier.WEEKLY_SCHEDULE, real(1)))
                    .isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            BACnetError full = new BACnetError(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
            assertThat(refused(p, PropertyIdentifier.WEEKLY_SCHEDULE,
                    week(everyDay(at(1, 0, real(1)), at(2, 0, real(1)), at(3, 0, real(1)))))).isEqualTo(full);
            assertThat(refused(p, PropertyIdentifier.EXCEPTION_SCHEDULE, events(today(17))))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.EXCEPTION_SCHEDULE, 0),
                    new BACnetValue.Unsigned(1_000_000))).isEqualTo(full);
            assertThat(refused(p, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES,
                    members(member(VALVE), member(SETPOINT), member(CALENDAR)))).isEqualTo(full);
            assertThat(refused(p, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(member(SCHEDULE))))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(refused(p, PropertyIdentifier.SCHEDULE_DEFAULT, new BACnetValue.ValueList(List.of())))
                    .isEqualTo(property(ErrorCode.INVALID_DATA_TYPE));
            assertThat(refused(p, PropertyIdentifier.EFFECTIVE_PERIOD, DateRange.TYPE.encode(new DateRange(
                    new BACnetValue.Date(2027, 2, 30, ANY), ScheduleRulesTest.OPEN))))
                    .isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.WEEKLY_SCHEDULE)).isEqualTo(before);

            write(p, SCHEDULE, PropertyIdentifier.SCHEDULE_DEFAULT, new BACnetValue.Bool(true));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).as("two datatypes")
                    .isEqualTo(new BACnetValue.Enumerated(10));
        }
    }

    @Test
    @Requirement({"REQ-SCH-001", "REQ-SCH-011"})
    void theArraysAreWrittenElementByElement() throws Exception {
        try (LoopbackPair p = start(LocalObject.schedule(1, "s").scheduleDefault(real(20)).scheduleTarget(SETPOINT)
                .build())) {
            PropertyReference friday = PropertyReference.of(PropertyIdentifier.WEEKLY_SCHEDULE, 5);
            BACnetValue day = DailySchedule.TYPE.encode(new DailySchedule(List.of(at(0, 0, real(18)))));
            await(p.client.writeProperty(DEVICE, SCHEDULE, friday, day));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(18));
            assertThat(await(p.client.readProperty(DEVICE, SCHEDULE, friday))).isEqualTo(day);
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.WEEKLY_SCHEDULE, 8), day))
                    .isEqualTo(property(ErrorCode.INVALID_ARRAY_INDEX));
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.WEEKLY_SCHEDULE, 0),
                    new BACnetValue.Unsigned(6))).isEqualTo(property(ErrorCode.WRITE_ACCESS_DENIED));

            await(p.client.writeProperty(DEVICE, SCHEDULE, PropertyReference.of(PropertyIdentifier.EXCEPTION_SCHEDULE,
                    0), new BACnetValue.Unsigned(2)));
            assertThat(p.server.presentValue(SETPOINT)).as("empty events do nothing").isEqualTo(real(18));
            await(p.client.writeProperty(DEVICE, SCHEDULE, PropertyReference.of(PropertyIdentifier.EXCEPTION_SCHEDULE,
                    2), SpecialEvent.TYPE.encode(today(3, at(0, 0, real(11))))));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(11));
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.EXCEPTION_SCHEDULE, 3),
                    SpecialEvent.TYPE.encode(today(3)))).isEqualTo(property(ErrorCode.INVALID_ARRAY_INDEX));
            write(p, SCHEDULE, PropertyIdentifier.EFFECTIVE_PERIOD, DateRange.TYPE.encode(new DateRange(
                    new BACnetValue.Date(2028, 1, 1, ANY), ScheduleRulesTest.OPEN)));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));
        }
    }

    @Test
    @Requirement("REQ-SEC-005")
    void aClientReachesNothingThroughAScheduleThatItMayNotWrite() throws Exception {
        try (LoopbackPair p = start(b -> b.writePolicy(w -> !w.object().equals(VALVE)),
                LocalObject.schedule(1, "s").scheduleDefault(real(20)).build(),
                LocalObject.schedule(2, "kept").scheduleTarget(VALVE).build())) {
            BACnetError denied = new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
            BACnetError direct = refused(p, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES,
                    members(member(SETPOINT), member(VALVE)));
            assertThat(direct.errorCode()).isEqualTo(denied.errorCode());
            assertThat(errorOf(p.client.addListElement(DEVICE, SCHEDULE,
                    PropertyReference.of(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES),
                    members(member(VALVE)))).errorCode()).isEqualTo(denied.errorCode());
            assertThat(refused(p, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES,
                    members(member(VALVE, ServerLoopbackTest.INSTANCE))).errorCode())
                    .as("the identifier of this device does not hide the member").isEqualTo(denied.errorCode());
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(0));
            write(p, SCHEDULE, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(member(SETPOINT)));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(20));

            assertThat(refused(p, PropertyIdentifier.PRIORITY_FOR_WRITING, new BACnetValue.Unsigned(8)))
                    .as("more urgent than the application allows").isEqualTo(property(ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(refused(p, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES,
                    members(member(SETPOINT, 99)))).isEqualTo(property(ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED));
            await(p.client.writeProperty(DEVICE, ObjectIdentifier.of(ObjectType.SCHEDULE, 2),
                    PropertyReference.of(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES),
                    members(member(VALVE)))); // the application gave this member
        }
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> {
            s.addObject(officeHours().build());
            s.addObject(LocalObject.calendar(1, "c").build());
        })) {
            for (PropertyIdentifier id : List.of(PropertyIdentifier.WEEKLY_SCHEDULE,
                    PropertyIdentifier.EXCEPTION_SCHEDULE, PropertyIdentifier.SCHEDULE_DEFAULT,
                    PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES)) {
                assertThat(refused(p, id, NULL).errorCode()).as(id.name()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            }
            assertThat(errorOf(p.client.writeProperty(DEVICE, CALENDAR,
                    PropertyReference.of(PropertyIdentifier.DATE_LIST), dates())).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }

    @Test
    @Requirement("REQ-SCH-014")
    void aRestartKeepsTheConfigurationAndCalculatesTheValue() throws Exception {
        FaultStore store = new FaultStore();
        LocalObject s = LocalObject.schedule(1, "s").highestPriorityForWriting(Priority.of(8)).build();
        LocalObject c = LocalObject.calendar(1, "c").build();
        BACnetValue week = week(everyDay(at(8, 0, real(18)), at(17, 0, real(16))));
        try (LoopbackPair p = start(b -> b.stateStore(store), s, c)) {
            write(p, SCHEDULE, PropertyIdentifier.WEEKLY_SCHEDULE, week);
            write(p, SCHEDULE, PropertyIdentifier.EXCEPTION_SCHEDULE, events(new SpecialEvent(
                    new SpecialEventPeriod.OfCalendarReference(CALENDAR), List.of(at(0, 0, real(11))), 1)));
            write(p, SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING, new BACnetValue.Unsigned(9));
            write(p, SCHEDULE, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(member(SETPOINT)));
            write(p, CALENDAR, PropertyIdentifier.DATE_LIST, dates(date(2027, 1, 16, ANY)));
        }
        clock.set(MORNING.withHour(18));
        try (LoopbackPair p = start(b -> b.stateStore(store), s, c)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(read(p, SCHEDULE, PropertyIdentifier.WEEKLY_SCHEDULE)).isEqualTo(week);
            assertThat(read(p, SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING))
                    .isEqualTo(new BACnetValue.Unsigned(9));
            assertThat(p.server.presentValue(SETPOINT)).as("the value of now").isEqualTo(real(16));
            to(p, MORNING.plusDays(1));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(11));
            write(p, SCHEDULE, PropertyIdentifier.OUT_OF_SERVICE, new BACnetValue.Bool(true));
            write(p, SCHEDULE, PropertyIdentifier.PRESENT_VALUE, real(29));
        }
        try (LoopbackPair p = start(b -> b.stateStore(store),
                LocalObject.schedule(1, "s").highestPriorityForWriting(Priority.of(12)).build(), c)) {
            assertThat(p.server.presentValue(SCHEDULE)).as("out of service, the value stays").isEqualTo(real(29));
            assertThat(p.server.presentValue(SETPOINT)).isEqualTo(real(29));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING))
                    .as("the application allows less now").isEqualTo(new BACnetValue.Unsigned(12));
        }
    }

    private static BACnetServer other(int port, int peer, List<BACnetValue> received, boolean permit)
            throws Exception {
        BACnetServer other = BACnetServer.builder().device(99, "Other").vendor(999, "tests")
                .bindAddress(InetAddress.getLoopbackAddress()).port(port)
                .broadcastAddress(InetAddress.getLoopbackAddress()).broadcastPort(peer).announceOnStart(false)
                .writePolicy(w -> permit).writeListener(w -> received.add(w.value())).build();
        other.addObject(LocalObject.analogOutput(1, "Remote valve").build());
        other.start();
        return other;
    }

    @Test
    @Requirement("REQ-SCH-013")
    void aMemberOnAnotherDeviceIsWrittenAndItsFailureShown() throws Exception {
        int port = TestPorts.udp();
        List<BACnetValue> received = new CopyOnWriteArrayList<>();
        LocalObject s = officeHours().scheduleTargets(List.of(member(VALVE, 99), member(VALVE)))
                .priorityForWriting(Priority.of(9)).build();
        try (LoopbackPair p = start(b -> b.allowRemoteScheduleTargets(true).broadcastPort(port), s)) {
            assertThat(p.server.presentValue(VALVE)).isEqualTo(real(0));
            until(() -> writes.stream().anyMatch(w -> w.failure().isPresent())); // no answer to Who-Is in 5 s
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(12));

            try (BACnetServer other = other(port, p.server.localAddress().getPort(), received, true)) {
                to(p, MORNING.withHour(9));
                assertThat(p.server.presentValue(VALVE)).as("the local member does not wait").isEqualTo(real(50));
                until(() -> received.contains(real(50)));
                assertThat(other.presentValue(VALVE)).isEqualTo(real(50));
                until(() -> database(p).schedules().remoteTargets(SCHEDULE).size() == 1
                        && writes.stream().anyMatch(w -> w.target().equals(member(VALVE, 99))
                        && w.failure().isEmpty()));
                assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY))
                        .isEqualTo(new BACnetValue.Enumerated(0));
            }
        }
    }

    @Test
    @Requirement("REQ-SCH-013")
    void anErrorOfAnotherDeviceIsAConfigurationError() throws Exception {
        int port = TestPorts.udp();
        try (LoopbackPair p = start(b -> b.allowRemoteScheduleTargets(true).broadcastPort(port),
                officeHours().scheduleTargets(List.of()).build());
             BACnetServer other = other(port, p.server.localAddress().getPort(), new CopyOnWriteArrayList<>(),
                     false)) {
            write(p, SCHEDULE, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(member(VALVE, 99)));
            until(() -> writes.stream().anyMatch(w -> w.failure().isPresent()));
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(10));
            assertThat(other.presentValue(VALVE)).isEqualTo(real(0));
            write(p, SCHEDULE, PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members());
            assertThat(read(p, SCHEDULE, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(0));
        }
    }

    @Test
    void theApplicationIsToldAboutWhatIsNotValid() throws Exception {
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").weeklySchedule(List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("seven days");
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").weeklySchedule(
                everyDay(at(8, 0, real(1)), at(8, 0, real(2))))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").exceptionSchedule(List.of(today(0))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").scheduleDefault(new BACnetValue.ValueList(List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").dateList(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.calendar(1, "c").scheduleTarget(VALVE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.schedule(1, "s").priorityForWriting(Priority.of(8))
                .highestPriorityForWriting(Priority.of(9)).build()).isInstanceOf(IllegalArgumentException.class);
        try (LoopbackPair p = start(officeHours().build(), LocalObject.calendar(1, "c").build())) {
            for (DeviceObjectPropertyReference r : List.of(member(SETPOINT, 99), member(SCHEDULE))) {
                assertThatThrownBy(() -> p.server.addObject(LocalObject.schedule(2, "t").scheduleTargets(List.of(r))
                        .build())).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> p.server.setProperty(SCHEDULE,
                        PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES, members(r)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> p.server.setProperty(SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING,
                    new BACnetValue.Unsigned(0))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.setProperty(SCHEDULE, PropertyIdentifier.RELIABILITY, real(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            p.server.setProperty(SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING, new BACnetValue.Unsigned(3));
            assertThat(p.server.property(SCHEDULE, PropertyIdentifier.PRIORITY_FOR_WRITING))
                    .as("the application has no highest priority").isEqualTo(new BACnetValue.Unsigned(3));
        }
    }

    @Test
    void theDeviceObjectShowsTheClock() throws Exception {
        try (LoopbackPair p = start()) {
            assertThat(read(p, DEVICE.objectIdentifier(), PropertyIdentifier.LOCAL_DATE))
                    .isEqualTo(new BACnetValue.Date(2027, 1, 15, 5));
            assertThat(errorOf(p.client.writeProperty(DEVICE, DEVICE.objectIdentifier(),
                    PropertyReference.of(PropertyIdentifier.LOCAL_DATE), NULL)).errorCode())
                    .isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        }
    }
}
