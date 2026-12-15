package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.type.DateTime;
import com.monindo.protocol.bacnet.type.Datatypes;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Conversions the File, Trend Log and event-reporting properties need: local date and time to BACnet Date, Time,
 * BACnetDateTime and BACnetTimeStamp, and back.
 */
final class ServerValues {

    private static final BACnetValue.Date UNSPECIFIED_DATE = new BACnetValue.Date(BACnetValue.Date.UNSPECIFIED,
            BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED, BACnetValue.Date.UNSPECIFIED);
    private static final BACnetValue.Time UNSPECIFIED_TIME = new BACnetValue.Time(BACnetValue.Time.UNSPECIFIED,
            BACnetValue.Time.UNSPECIFIED, BACnetValue.Time.UNSPECIFIED, BACnetValue.Time.UNSPECIFIED);

    /** A BACnetTimeStamp whose date and time are every field unspecified: a transition that never occurred. */
    static final TimeStamp UNSPECIFIED_STAMP = new TimeStamp.OfDateTime(UNSPECIFIED_DATE, UNSPECIFIED_TIME);

    private ServerValues() {
    }

    /** The BACnet Date of a local date and time (year 1900..2154, else IllegalArgumentException). */
    static BACnetValue.Date date(LocalDateTime t) {
        return new BACnetValue.Date(t.getYear(), t.getMonthValue(), t.getDayOfMonth(), t.getDayOfWeek().getValue());
    }

    /** The BACnet Time of a local date and time, to the hundredth of a second. */
    static BACnetValue.Time time(LocalDateTime t) {
        return new BACnetValue.Time(t.getHour(), t.getMinute(), t.getSecond(), t.getNano() / 10_000_000);
    }

    /** A date-time BACnetTimeStamp. */
    static TimeStamp stamp(LocalDateTime t) {
        return new TimeStamp.OfDateTime(date(t), time(t));
    }

    /** The BACnetDateTime of a local date and time; every field unspecified when {@code t} is {@code null}. */
    static DateTime dateTimeOf(LocalDateTime t) {
        return t != null ? new DateTime(date(t), time(t))
                : new DateTime(UNSPECIFIED_DATE, UNSPECIFIED_TIME);
    }

    /** A BACnetDateTime property value: Date then Time. */
    static BACnetValue dateTime(LocalDateTime t) {
        return DateTime.TYPE.encode(dateTimeOf(Objects.requireNonNull(t)));
    }

    /** A BACnetDateTime property value with every field unspecified when {@code t} is {@code null}. */
    static BACnetValue optionalDateTime(LocalDateTime t) {
        return DateTime.TYPE.encode(dateTimeOf(t));
    }

    /** Whether every field of a Date and a Time is unspecified. */
    static boolean isUnspecified(BACnetValue.Date d, BACnetValue.Time t) {
        return d.year() == BACnetValue.Date.UNSPECIFIED && d.month() == BACnetValue.Date.UNSPECIFIED
                && d.day() == BACnetValue.Date.UNSPECIFIED && d.dayOfWeek() == BACnetValue.Date.UNSPECIFIED
                && t.hour() == BACnetValue.Time.UNSPECIFIED && t.minute() == BACnetValue.Time.UNSPECIFIED
                && t.second() == BACnetValue.Time.UNSPECIFIED && t.hundredths() == BACnetValue.Time.UNSPECIFIED;
    }

    /**
     * The local date and time of a fully specified BACnet Date and Time (hundredths kept), or {@code null} if a field
     * is unspecified or a special value (odd/even months or days, last day of month).
     */
    static LocalDateTime localDateTime(BACnetValue.Date d, BACnetValue.Time t) {
        if (d.year() < 0 || d.month() < 1 || d.month() > 12 || d.day() < 1 || d.day() > 31 || t.hour() < 0
                || t.minute() < 0 || t.second() < 0 || t.hundredths() < 0) {
            return null;
        }
        try {
            return LocalDateTime.of(d.year(), d.month(), d.day(), t.hour(), t.minute(), t.second(),
                    t.hundredths() * 10_000_000);
        } catch (java.time.DateTimeException e) {
            return null; // 31 February and the like
        }
    }

    /** A BACnetTimeStamp as a property value element: {@code [0] time}, {@code [1] sequence}, {@code [2] date-time}. */
    static BACnetValue timeStampValue(TimeStamp ts) {
        return Datatypes.TIME_STAMP.encode(ts);
    }
}
