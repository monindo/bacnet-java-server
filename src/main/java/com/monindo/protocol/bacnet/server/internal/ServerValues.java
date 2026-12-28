package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.type.DateTime;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.Destination;
import java.time.LocalDateTime;
import java.util.List;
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

    /** The local date and time of a date-time stamp that {@link #stamp} made. */
    static LocalDateTime localDateTime(TimeStamp stamp) {
        if (stamp instanceof TimeStamp.OfDateTime t) {
            LocalDateTime time = localDateTime(t.date(), t.time());
            if (time != null) {
                return time;
            }
        }
        throw new IllegalArgumentException("not a complete date and time: " + stamp);
    }

    /** A BACnetTimeStamp as a property value element: {@code [0] time}, {@code [1] sequence}, {@code [2] date-time}. */
    static BACnetValue timeStampValue(TimeStamp ts) {
        return Datatypes.TIME_STAMP.encode(ts);
    }

    /** The datatype of Recipient_List. */
    static final Datatype<List<Destination>> DESTINATIONS = Datatypes.listOf(Destination.TYPE);

    /** A written BACnetEventTransitionBits: exactly three bits. */
    static EventTransitions transitions(BACnetValue value) throws PropertyException {
        if (!(value instanceof BACnetValue.BitString bits)) {
            throw PropertyException.invalidDatatype();
        }
        if (bits.length() != 3) {
            throw PropertyException.valueOutOfRange();
        }
        return EventTransitions.of(bits);
    }

    /** A written Unsigned of 0 to {@code max}. */
    static long unsigned(BACnetValue value, long max) throws PropertyException {
        if (!(value instanceof BACnetValue.Unsigned u)) {
            throw PropertyException.invalidDatatype();
        }
        if (u.value() < 0 || u.value() > max) {
            throw PropertyException.valueOutOfRange();
        }
        return u.value();
    }

    /** A written BOOLEAN. */
    static boolean bool(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.Bool b)) {
            throw PropertyException.invalidDatatype();
        }
        return b.value();
    }

    /** A written Unsigned of any size. */
    static long unsigned(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.Unsigned u)) {
            throw PropertyException.invalidDatatype();
        }
        return u.value();
    }

    /** A BACnetDateTime: Date and Time; every field unspecified means no bound ({@code null}). */
    static LocalDateTime window(BACnetValue v) throws PropertyException {
        if (!(v instanceof BACnetValue.ValueList l) || l.values().size() != 2
                || !(l.values().get(0) instanceof BACnetValue.Date d)
                || !(l.values().get(1) instanceof BACnetValue.Time t)) {
            throw PropertyException.invalidDatatype();
        }
        if (isUnspecified(d, t)) {
            return null;
        }
        LocalDateTime when = localDateTime(d, t);
        if (when == null) {
            throw PropertyException.valueOutOfRange();
        }
        return when;
    }

    /** The elements of a list or an array in one list: an application can give an element as a list of its own. */
    static BACnetValue flat(BACnetValue value) {
        if (!(value instanceof BACnetValue.ValueList l)
                || l.values().stream().noneMatch(v -> v instanceof BACnetValue.ValueList)) {
            return value;
        }
        List<BACnetValue> out = new java.util.ArrayList<>();
        for (BACnetValue v : l.values()) {
            if (v instanceof BACnetValue.ValueList inner) {
                out.addAll(inner.values());
            } else {
                out.add(v);
            }
        }
        return new BACnetValue.ValueList(out);
    }
}
