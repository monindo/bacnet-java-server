package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.DateRange;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import com.monindo.protocol.bacnet.type.TimeValue;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The dates that match, and the value of a schedule at a moment. */
class ScheduleRulesTest {

    static final int ANY = BACnetValue.Date.UNSPECIFIED;
    static final BACnetValue.Date OPEN = new BACnetValue.Date(ANY, ANY, ANY, ANY);
    static final DateRange ALWAYS = new DateRange(OPEN, OPEN);
    private static final ObjectIdentifier CALENDAR = ObjectIdentifier.of(ObjectType.CALENDAR, 1);
    /** A Friday. */
    private static final LocalDateTime FRIDAY = LocalDateTime.of(2027, 1, 15, 9, 0);
    private static final BACnetValue DEFAULT = new BACnetValue.Real(0f);

    static BACnetValue real(double v) {
        return new BACnetValue.Real((float) v);
    }

    static TimeValue at(int hour, int minute, BACnetValue value) {
        return new TimeValue(new BACnetValue.Time(hour, minute, 0, 0), value);
    }

    static List<DailySchedule> everyDay(TimeValue... values) {
        return Collections.nCopies(7, new DailySchedule(List.of(values)));
    }

    static CalendarEntry date(int year, int month, int day, int dayOfWeek) {
        return new CalendarEntry.OfDate(new BACnetValue.Date(year, month, day, dayOfWeek));
    }

    static CalendarEntry weekAndDay(int month, int week, int day) {
        return new CalendarEntry.OfWeekNDay(new BACnetValue.OctetString(
                new byte[] {(byte) month, (byte) week, (byte) day}));
    }

    static SpecialEvent today(int priority, TimeValue... values) {
        return new SpecialEvent(new SpecialEventPeriod.OfCalendarEntry(date(ANY, ANY, ANY, ANY)), List.of(values),
                priority);
    }

    /** The days of a month that match. */
    private static List<Integer> days(CalendarEntry entry, int year, int month) {
        return IntStream.rangeClosed(1, LocalDate.of(year, month, 1).lengthOfMonth())
                .filter(d -> ScheduleRules.matches(entry, LocalDate.of(year, month, d))).boxed().toList();
    }

    private static List<Integer> months(CalendarEntry entry, int day) {
        return IntStream.rangeClosed(1, 12)
                .filter(m -> ScheduleRules.matches(entry, LocalDate.of(2027, m, day))).boxed().toList();
    }

    @Test
    @Requirement("REQ-SCH-002")
    void datesMatchWithUnspecifiedAndSpecialFields() {
        assertThat(days(date(2027, 1, 15, 5), 2027, 1)).containsExactly(15);
        assertThat(days(date(2027, 1, 15, 4), 2027, 1)).as("a day of week that is not the one of the date").isEmpty();
        assertThat(days(date(2028, 1, 15, ANY), 2027, 1)).isEmpty();
        assertThat(days(date(ANY, ANY, ANY, ANY), 2027, 2)).hasSize(28);
        assertThat(days(date(ANY, ANY, ANY, 1), 2027, 2)).containsExactly(1, 8, 15, 22);
        assertThat(days(date(ANY, ANY, 32, ANY), 2028, 2)).containsExactly(29);
        assertThat(days(date(ANY, ANY, 32, ANY), 2027, 4)).containsExactly(30);
        assertThat(days(date(ANY, ANY, 33, ANY), 2027, 2)).hasSize(14).contains(1, 27).doesNotContain(2);
        assertThat(days(date(ANY, ANY, 34, ANY), 2027, 2)).hasSize(14).contains(2, 28).doesNotContain(1);
        assertThat(months(date(ANY, 13, 5, ANY), 5)).containsExactly(1, 3, 5, 7, 9, 11);
        assertThat(months(date(ANY, 14, 5, ANY), 5)).containsExactly(2, 4, 6, 8, 10, 12);
    }

    @Test
    @Requirement("REQ-SCH-002")
    void weekAndDayPatternsMatch() {
        int any = 0xFF;
        assertThat(days(weekAndDay(any, 1, any), 2027, 1)).containsExactly(1, 2, 3, 4, 5, 6, 7);
        assertThat(days(weekAndDay(any, 5, any), 2027, 1)).containsExactly(29, 30, 31);
        assertThat(days(weekAndDay(any, 5, any), 2027, 2)).isEmpty();
        assertThat(days(weekAndDay(any, 6, any), 2027, 1)).containsExactly(25, 26, 27, 28, 29, 30, 31);
        assertThat(days(weekAndDay(any, 7, any), 2027, 1)).containsExactly(18, 19, 20, 21, 22, 23, 24);
        assertThat(days(weekAndDay(any, 8, any), 2027, 1)).containsExactly(11, 12, 13, 14, 15, 16, 17);
        assertThat(days(weekAndDay(any, 9, any), 2027, 1)).containsExactly(4, 5, 6, 7, 8, 9, 10);
        assertThat(days(weekAndDay(1, 2, 5), 2027, 1)).containsExactly(8);
        assertThat(days(weekAndDay(2, 2, 5), 2027, 1)).isEmpty();
        assertThat(months(weekAndDay(13, any, any), 1)).containsExactly(1, 3, 5, 7, 9, 11);
        assertThat(months(weekAndDay(14, any, any), 1)).containsExactly(2, 4, 6, 8, 10, 12);
    }

    @Test
    @Requirement("REQ-SCH-003")
    void theEndsOfARangeAreInIt() {
        BACnetValue.Date from = new BACnetValue.Date(2027, 1, 10, ANY);
        BACnetValue.Date to = new BACnetValue.Date(2027, 1, 12, ANY);
        assertThat(days(new CalendarEntry.OfDateRange(new DateRange(from, to)), 2027, 1)).containsExactly(10, 11, 12);
        assertThat(days(new CalendarEntry.OfDateRange(new DateRange(OPEN, to)), 2027, 1)).hasSize(12);
        assertThat(days(new CalendarEntry.OfDateRange(new DateRange(from, OPEN)), 2027, 1)).hasSize(22);
        assertThat(days(new CalendarEntry.OfDateRange(ALWAYS), 2027, 1)).hasSize(31);
        assertThat(days(new CalendarEntry.OfDateRange(new DateRange(to, from)), 2027, 1)).isEmpty();
    }

    private static BACnetValue value(LocalDateTime now, List<DailySchedule> weekly, SpecialEvent... exceptions) {
        return ScheduleRules.current(ALWAYS, weekly, List.of(exceptions), DEFAULT, now, c -> false).value();
    }

    @Test
    @Requirement("REQ-SCH-004")
    void theLatestTimeValueOfTheDayCounts() {
        // Not in the order of the times: this has no effect.
        List<DailySchedule> week = everyDay(at(17, 0, real(2)), at(8, 0, real(1)),
                at(20, 0, BACnetValue.Null.INSTANCE));
        assertThat(value(FRIDAY.withHour(7).withMinute(59), week)).isEqualTo(DEFAULT);
        assertThat(value(FRIDAY.withHour(8), week)).isEqualTo(real(1));
        assertThat(value(FRIDAY.withHour(16), week)).isEqualTo(real(1));
        assertThat(value(FRIDAY.withHour(17), week)).isEqualTo(real(2));
        assertThat(value(FRIDAY.withHour(20), week)).as("NULL: no value").isEqualTo(DEFAULT);
        assertThat(value(FRIDAY.plusDays(1).withHour(0), week)).as("nothing stays after midnight").isEqualTo(DEFAULT);

        List<DailySchedule> monday = new ArrayList<>(everyDay());
        monday.set(0, new DailySchedule(List.of(at(0, 0, real(3)))));
        assertThat(value(FRIDAY, monday)).isEqualTo(DEFAULT);
        assertThat(value(FRIDAY.plusDays(3), monday)).isEqualTo(real(3));
    }

    @Test
    @Requirement({"REQ-SCH-005", "REQ-SCH-006"})
    void theMostUrgentSpecialEventWithAValueCounts() {
        List<DailySchedule> week = everyDay(at(0, 0, real(1)));
        assertThat(value(FRIDAY, week, today(10, at(8, 0, real(10))), today(5, at(8, 0, real(5)))))
                .isEqualTo(real(5));
        assertThat(value(FRIDAY, week, today(5, at(8, 0, real(50))), today(5, at(8, 0, real(51)))))
                .as("equal priorities: the lowest index").isEqualTo(real(50));
        assertThat(value(FRIDAY, week, today(10, at(8, 0, real(10))), today(5, at(10, 0, real(5)))))
                .as("not begun yet").isEqualTo(real(10));
        assertThat(value(FRIDAY, week, today(10, at(8, 0, real(10))),
                today(5, at(7, 0, real(5)), at(8, 0, BACnetValue.Null.INSTANCE))))
                .as("NULL gives control to the next one").isEqualTo(real(10));
        assertThat(value(FRIDAY, week, today(5, at(8, 0, BACnetValue.Null.INSTANCE)))).isEqualTo(real(1));
        assertThat(value(FRIDAY, everyDay(), today(5, at(8, 0, BACnetValue.Null.INSTANCE)))).isEqualTo(DEFAULT);
    }

    @Test
    @Requirement("REQ-SCH-007")
    void outsideTheEffectivePeriodTheDefaultCounts() {
        DateRange january = new DateRange(new BACnetValue.Date(2027, 1, 1, ANY),
                new BACnetValue.Date(2027, 1, 31, ANY));
        List<SpecialEvent> events = List.of(today(1, at(0, 0, real(9))));
        assertThat(ScheduleRules.current(january, everyDay(at(0, 0, real(1))), events, DEFAULT, FRIDAY, c -> true)
                .value()).isEqualTo(real(9));
        assertThat(ScheduleRules.current(january, everyDay(at(0, 0, real(1))), events, DEFAULT,
                FRIDAY.plusMonths(1), c -> true).value()).isEqualTo(DEFAULT);
    }

    @Test
    @Requirement("REQ-SCH-008")
    void aCalendarReferenceCountsWhileTheCalendarIsTrue() {
        List<SpecialEvent> events = List.of(new SpecialEvent(new SpecialEventPeriod.OfCalendarReference(CALENDAR),
                List.of(at(0, 0, real(9))), 1));
        assertThat(ScheduleRules.current(ALWAYS, everyDay(), events, DEFAULT, FRIDAY, CALENDAR::equals).value())
                .isEqualTo(real(9));
        assertThat(ScheduleRules.current(ALWAYS, everyDay(), events, DEFAULT, FRIDAY, c -> false).value())
                .isEqualTo(DEFAULT);
    }

    @Test
    @Requirement("REQ-SCH-012")
    void whatIsNotValidIsFound() {
        TimeValue noHour = new TimeValue(new BACnetValue.Time(ANY, 0, 0, 0), real(1));
        assertThat(ScheduleRules.problem(List.of(noHour))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(List.of(at(8, 0, real(1)), at(8, 0, real(2)))))
                .isEqualTo(ScheduleRules.Problem.DUPLICATE_TIME);
        assertThat(ScheduleRules.problem(List.of(at(8, 0, new BACnetValue.ValueList(List.of())))))
                .isEqualTo(ScheduleRules.Problem.DATATYPE);
        assertThat(ScheduleRules.problem(List.of(at(9, 0, real(1)), at(8, 0, real(2))))).isNull();
        assertThat(ScheduleRules.problem(today(0))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(today(17))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(today(16))).isNull();
        assertThat(ScheduleRules.problem(new SpecialEvent(new SpecialEventPeriod.OfCalendarReference(
                ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1)), List.of(), 1)))
                .isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(weekAndDay(15, 1, 1))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(weekAndDay(1, 10, 1))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(weekAndDay(1, 1, 0))).isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(weekAndDay(14, 9, 7))).isNull();
        assertThat(ScheduleRules.problem(new DateRange(new BACnetValue.Date(2027, 2, 30, ANY), OPEN)))
                .isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
        assertThat(ScheduleRules.problem(new DateRange(new BACnetValue.Date(2027, ANY, ANY, ANY), OPEN)))
                .isEqualTo(ScheduleRules.Problem.OUT_OF_RANGE);
    }
}
