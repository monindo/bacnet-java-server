package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.type.DaysOfWeek;
import com.monindo.protocol.bacnet.type.Destination;
import java.time.LocalDateTime;
import java.util.List;

/** The Recipient_List of a Notification Class or a Notification Forwarder. Accessed under the database lock. */
final class RecipientList {

    private final RecipientRules rules;
    private final int max;
    private final boolean forwarder;
    private List<Destination> recipients;

    /** @throws IllegalArgumentException when a recipient is refused, or there are too many */
    RecipientList(List<Destination> recipients, RecipientRules rules, int max, boolean forwarder) {
        this.rules = rules;
        this.max = max;
        this.forwarder = forwarder;
        if (recipients.size() > max) {
            throw new IllegalArgumentException("more than " + max + " recipients");
        }
        for (Destination d : recipients) {
            String refused = refusal(d);
            if (refused != null) {
                throw new IllegalArgumentException("recipient refused: " + refused);
            }
        }
        this.recipients = List.copyOf(recipients);
    }

    RecipientList(RecipientList o) {
        this.rules = o.rules;
        this.max = o.max;
        this.forwarder = o.forwarder;
        this.recipients = o.recipients;
    }

    private String refusal(Destination d) {
        return rules.refusal(d.recipient(), d.issueConfirmedNotifications(), forwarder);
    }

    List<Destination> all() {
        return recipients;
    }

    /** The destinations of a transition of the given kind at {@code time}: the day, the time window and the bit. */
    List<Destination> wanting(int transition, LocalDateTime time) {
        return recipients.stream().filter(d -> EventStateMachine.bit(d.transitions(), transition)
                && day(d.validDays(), time) && inWindow(d, time)).toList();
    }

    private static boolean day(DaysOfWeek days, LocalDateTime time) {
        return switch (time.getDayOfWeek()) {
            case MONDAY -> days.monday();
            case TUESDAY -> days.tuesday();
            case WEDNESDAY -> days.wednesday();
            case THURSDAY -> days.thursday();
            case FRIDAY -> days.friday();
            case SATURDAY -> days.saturday();
            case SUNDAY -> days.sunday();
        };
    }

    private static boolean inWindow(Destination d, LocalDateTime time) {
        long now = hundredths(ServerValues.time(time), false);
        return hundredths(d.fromTime(), false) <= now && now <= hundredths(d.toTime(), true);
    }

    /** The hundredths of a second since midnight; a field that is not specified is its lowest or highest value. */
    private static long hundredths(BACnetValue.Time t, boolean end) {
        long hour = t.hour() < 0 ? end ? 23 : 0 : t.hour();
        long minute = t.minute() < 0 ? end ? 59 : 0 : t.minute();
        long second = t.second() < 0 ? end ? 59 : 0 : t.second();
        long hundredth = t.hundredths() < 0 ? end ? 99 : 0 : t.hundredths();
        return ((hour * 60 + minute) * 60 + second) * 100 + hundredth;
    }

    BACnetValue read() {
        return ServerValues.DESTINATIONS.encode(recipients);
    }

    /** Replaces the list. */
    void write(BACnetValue value) throws PropertyException {
        List<Destination> list;
        try {
            list = List.copyOf(ServerValues.DESTINATIONS.decode(value));
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        if (list.size() > max) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        for (Destination d : list) {
            if (refusal(d) != null) {
                throw PropertyException.valueOutOfRange();
            }
        }
        recipients = list;
    }
}
