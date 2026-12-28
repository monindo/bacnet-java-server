package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.DateRange;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import com.monindo.protocol.bacnet.type.TimeValue;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The rules of the Schedule and Calendar objects: which configurations are valid, which dates match a calendar entry,
 * and what the value of a schedule is at a moment. Without state.
 */
public final class ScheduleRules {

    /** The days in a Weekly_Schedule, Monday first. */
    public static final int DAYS = 7;
    private static final int ANY = BACnetValue.Date.UNSPECIFIED;
    /** An octet of a week-and-day that matches everything. */
    private static final int ANY_OCTET = 0xFF;
    private static final int ODD_MONTHS = 13;
    private static final int EVEN_MONTHS = 14;
    private static final int LAST_DAY = 32;
    private static final int ODD_DAYS = 33;
    private static final int EVEN_DAYS = 34;
    /** Week 6 is the last seven days of the month; weeks 7 to 9 are the blocks of seven days before it. */
    private static final int LAST_WEEK = 6;
    private static final int MAX_WEEK = 9;

    /** Why a part of a configuration is not valid. */
    public enum Problem {
        /** A time, a date, a period or a priority that no schedule can have. */
        OUT_OF_RANGE("a time, a date, a period or a priority is out of range", ErrorCode.VALUE_OUT_OF_RANGE),
        /** The same time twice in one day or one special event. */
        DUPLICATE_TIME("the same time is twice in one list of time values", ErrorCode.DUPLICATE_ENTRY),
        /** A value that is not primitive, or an unknown form of calendar entry. */
        DATATYPE("a value has a datatype that a schedule cannot have", ErrorCode.INVALID_DATA_TYPE);

        private final String text;
        private final ErrorCode code;

        Problem(String text, ErrorCode code) {
            this.text = text;
            this.code = code;
        }

        /**
         * What is wrong, for an exception message.
         *
         * @return the text
         */
        public String text() {
            return text;
        }

        ErrorCode code() {
            return code;
        }
    }

    /**
     * The time value that gives the value of a schedule. Two moments with the same source are the same action.
     *
     * @param day    the date
     * @param event  the index in Exception_Schedule, or -1 for the weekly schedule
     * @param time   the time of the time value, in hundredths of a second since midnight
     */
    record Source(LocalDate day, int event, int time) {
    }

    /** The value of a schedule at a moment; {@code source} is {@code null} for Schedule_Default. */
    record Current(BACnetValue value, Source source) {
    }

    private ScheduleRules() {
    }

    // ---- validity -----------------------------------------------------------------------------------------------

    /**
     * Whether a value can be in a schedule: a primitive value, NULL included.
     *
     * @param value the value
     * @return {@code true} for a primitive value
     */
    public static boolean isPrimitive(BACnetValue value) {
        return !(value instanceof BACnetValue.Context || value instanceof BACnetValue.Constructed
                || value instanceof BACnetValue.ValueList);
    }

    /**
     * Checks the time values of one day or one special event.
     *
     * @param values the time values, in any order
     * @return the problem, or {@code null} when they are valid
     */
    public static Problem problem(List<TimeValue> values) {
        Set<Integer> times = new HashSet<>();
        Problem found = null;
        for (TimeValue v : values) {
            if (!isPrimitive(v.value())) {
                return Problem.DATATYPE;
            }
            int time = hundredths(v.time());
            if (time < 0) {
                found = Problem.OUT_OF_RANGE;
            } else if (!times.add(time) && found == null) {
                found = Problem.DUPLICATE_TIME;
            }
        }
        return found;
    }

    /**
     * Checks one special event.
     *
     * @param event the special event
     * @return the problem, or {@code null} when it is valid
     */
    public static Problem problem(SpecialEvent event) {
        Problem period = switch (event.period()) {
            case SpecialEventPeriod.OfCalendarEntry e -> problem(e.value());
            case SpecialEventPeriod.OfCalendarReference r -> r.value().type().equals(ObjectType.CALENDAR) ? null
                    : Problem.OUT_OF_RANGE;
            case SpecialEventPeriod.Unknown u -> Problem.DATATYPE;
        };
        if (period != null) {
            return period;
        }
        return event.eventPriority() < 1 || event.eventPriority() > 16 ? Problem.OUT_OF_RANGE
                : problem(event.listOfTimeValues());
    }

    /**
     * Checks one calendar entry.
     *
     * @param entry the entry
     * @return the problem, or {@code null} when it is valid
     */
    public static Problem problem(CalendarEntry entry) {
        return switch (entry) {
            case CalendarEntry.OfDate d -> null; // each field has its range already
            case CalendarEntry.OfDateRange r -> problem(r.value());
            case CalendarEntry.OfWeekNDay w -> isWeekAndDay(w.value().octets()) ? null : Problem.OUT_OF_RANGE;
            case CalendarEntry.Unknown u -> Problem.DATATYPE;
        };
    }

    private static boolean isWeekAndDay(byte[] octets) {
        return octets.length == 3 && inRange(octets[0], EVEN_MONTHS) && inRange(octets[1], MAX_WEEK)
                && inRange(octets[2], DAYS);
    }

    private static boolean inRange(byte octet, int max) {
        int value = octet & 0xFF;
        return value == ANY_OCTET || value >= 1 && value <= max;
    }

    /**
     * Checks a date range: each end is one date of the calendar, or has no specified field.
     *
     * @param range the range
     * @return the problem, or {@code null} when it is valid
     */
    public static Problem problem(DateRange range) {
        return isEnd(range.startDate()) && isEnd(range.endDate()) ? null : Problem.OUT_OF_RANGE;
    }

    private static boolean isEnd(BACnetValue.Date d) {
        return isOpen(d) || date(d) != null;
    }

    private static boolean isOpen(BACnetValue.Date d) {
        return d.year() == ANY && d.month() == ANY && d.day() == ANY && d.dayOfWeek() == ANY;
    }

    /** The date of the calendar, or {@code null} when a field is a pattern or the date does not exist. */
    private static LocalDate date(BACnetValue.Date d) {
        if (d.year() == ANY || d.month() == ANY || d.day() == ANY) {
            return null;
        }
        try {
            return LocalDate.of(d.year(), d.month(), d.day());
        } catch (DateTimeException e) {
            return null; // 31 February, or month 13 and the like
        }
    }

    // ---- dates --------------------------------------------------------------------------------------------------

    /** Whether the date is in the range, both ends included. */
    static boolean matches(DateRange range, LocalDate day) {
        LocalDate from = date(range.startDate());
        LocalDate to = date(range.endDate());
        return (from != null ? !day.isBefore(from) : isOpen(range.startDate()))
                && (to != null ? !day.isAfter(to) : isOpen(range.endDate()));
    }

    static boolean matches(CalendarEntry entry, LocalDate day) {
        return switch (entry) {
            case CalendarEntry.OfDate d -> matches(d.value(), day);
            case CalendarEntry.OfDateRange r -> matches(r.value(), day);
            case CalendarEntry.OfWeekNDay w -> matches(w.value().octets(), day);
            case CalendarEntry.Unknown u -> false;
        };
    }

    private static boolean matches(BACnetValue.Date d, LocalDate day) {
        return (d.year() == ANY || d.year() == day.getYear()) && matchesMonth(d.month(), day)
                && matchesDay(d.day(), day) && (d.dayOfWeek() == ANY || d.dayOfWeek() == day.getDayOfWeek().getValue());
    }

    private static boolean matchesMonth(int month, LocalDate day) {
        return switch (month) {
            case ANY -> true;
            case ODD_MONTHS -> day.getMonthValue() % 2 != 0;
            case EVEN_MONTHS -> day.getMonthValue() % 2 == 0;
            default -> month == day.getMonthValue();
        };
    }

    private static boolean matchesDay(int dayOfMonth, LocalDate day) {
        return switch (dayOfMonth) {
            case ANY -> true;
            case LAST_DAY -> day.getDayOfMonth() == day.lengthOfMonth();
            case ODD_DAYS -> day.getDayOfMonth() % 2 != 0;
            case EVEN_DAYS -> day.getDayOfMonth() % 2 == 0;
            default -> dayOfMonth == day.getDayOfMonth();
        };
    }

    private static boolean matches(byte[] weekAndDay, LocalDate day) {
        int month = weekAndDay[0] & 0xFF;
        int week = weekAndDay[1] & 0xFF;
        int dayOfWeek = weekAndDay[2] & 0xFF;
        return matchesMonth(month == ANY_OCTET ? ANY : month, day) && (week == ANY_OCTET || matchesWeek(week, day))
                && (dayOfWeek == ANY_OCTET || dayOfWeek == day.getDayOfWeek().getValue());
    }

    private static boolean matchesWeek(int week, LocalDate day) {
        return week < LAST_WEEK ? (day.getDayOfMonth() - 1) / DAYS + 1 == week
                : (day.lengthOfMonth() - day.getDayOfMonth()) / DAYS + LAST_WEEK == week;
    }

    // ---- values -------------------------------------------------------------------------------------------------

    /** The hundredths of a second since midnight, or -1 when a field is not specified. */
    static int hundredths(BACnetValue.Time t) {
        return t.hour() == ANY || t.minute() == ANY || t.second() == ANY || t.hundredths() == ANY ? -1
                : ((t.hour() * 60 + t.minute()) * 60 + t.second()) * 100 + t.hundredths();
    }

    /** The latest time value at or before {@code time}, or {@code null}: before the first one there is no value. */
    private static TimeValue latest(List<TimeValue> values, int time) {
        TimeValue latest = null;
        for (TimeValue v : values) {
            int t = hundredths(v.time());
            if (t <= time && (latest == null || t > hundredths(latest.time()))) {
                latest = v;
            }
        }
        return latest == null || latest.value() instanceof BACnetValue.Null ? null : latest;
    }

    /**
     * The value of a schedule that is in service.
     *
     * @param calendars whether a Calendar object exists and its Present_Value is TRUE
     */
    static Current current(DateRange effective, List<DailySchedule> weekly, List<SpecialEvent> exceptions,
                           BACnetValue scheduleDefault, LocalDateTime now, Predicate<ObjectIdentifier> calendars) {
        LocalDate day = now.toLocalDate();
        if (!matches(effective, day)) {
            return new Current(scheduleDefault, null);
        }
        int time = hundredths(ServerValues.time(now));
        TimeValue found = null;
        int event = -1;
        long priority = Long.MAX_VALUE;
        for (int i = 0; i < exceptions.size(); i++) {
            SpecialEvent e = exceptions.get(i);
            if (e.eventPriority() < priority && inEffect(e.period(), day, calendars)) {
                TimeValue v = latest(e.listOfTimeValues(), time);
                if (v != null) {
                    found = v;
                    event = i;
                    priority = e.eventPriority();
                }
            }
        }
        if (found == null) {
            found = latest(weekly.get(day.getDayOfWeek().getValue() - 1).daySchedule(), time);
        }
        return found == null ? new Current(scheduleDefault, null)
                : new Current(found.value(), new Source(day, event, hundredths(found.time())));
    }

    private static boolean inEffect(SpecialEventPeriod period, LocalDate day, Predicate<ObjectIdentifier> calendars) {
        return switch (Objects.requireNonNull(period)) {
            case SpecialEventPeriod.OfCalendarEntry e -> matches(e.value(), day);
            case SpecialEventPeriod.OfCalendarReference r -> calendars.test(r.value());
            case SpecialEventPeriod.Unknown u -> false;
        };
    }
}
