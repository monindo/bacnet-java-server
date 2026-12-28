package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.EventNotificationSubscription;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * The Subscribed_Recipients of a Notification Forwarder: recipients that leave when their time ends. The recipient and
 * the process identifier together identify an entry. Accessed under the {@link ObjectDatabase} lock.
 */
final class SubscribedRecipients {

    /** The longest time that a subscriber can ask for, in minutes: one week. */
    static final long MAX_MINUTES = 10_080;
    /**
     * As the time remaining of a written entry: the entry keeps the time that it has. The list services write the
     * entries that they do not change like this, because the minutes that are read are rounded. Another value in each
     * process, which a client cannot know: from the network, such a time is out of range.
     */
    static final long KEEP = UUID.randomUUID().getMostSignificantBits() >>> 2 | 1L << 40;
    static final Datatype<List<EventNotificationSubscription>> LIST =
            Datatypes.listOf(EventNotificationSubscription.TYPE);
    private static final long MINUTE_NANOS = 60_000_000_000L;

    private record Key(Recipient recipient, long process) {
        static Key of(EventNotificationSubscription s) {
            return new Key(s.recipient(), s.processIdentifier());
        }
    }

    /** @param end when the entry leaves, on the clock {@link #nanos} */
    private record Entry(boolean confirmed, long end) {
    }

    private final RecipientRules rules;
    private final int max;
    private final LongSupplier nanos;
    private Map<Key, Entry> entries = new LinkedHashMap<>();

    /** @param nanos the monotonic clock, in nanoseconds */
    SubscribedRecipients(RecipientRules rules, int max, LongSupplier nanos) {
        this.rules = rules;
        this.max = max;
        this.nanos = nanos;
    }

    SubscribedRecipients(SubscribedRecipients o) {
        this(o.rules, o.max, o.nanos);
        this.entries = new LinkedHashMap<>(o.entries);
    }

    /** Removes the entries whose time ended; {@code true} when there was one. */
    boolean expire() {
        long now = nanos.getAsLong();
        return entries.values().removeIf(e -> e.end() - now <= 0);
    }

    List<Target> targets() {
        long now = nanos.getAsLong();
        List<Target> out = new ArrayList<>();
        entries.forEach((k, e) -> {
            if (e.end() - now > 0) {
                out.add(new Target(k.recipient(), k.process(), e.confirmed()));
            }
        });
        return out;
    }

    /** The entries that did not end; a time that is not a whole number of minutes is rounded up. */
    BACnetValue read() {
        long now = nanos.getAsLong();
        List<EventNotificationSubscription> out = new ArrayList<>();
        entries.forEach((k, e) -> {
            long left = e.end() - now;
            if (left > 0) {
                out.add(new EventNotificationSubscription(k.recipient(), k.process(), e.confirmed(),
                        (left + MINUTE_NANOS - 1) / MINUTE_NANOS));
            }
        });
        return LIST.encode(out);
    }

    /** Replaces the list. The time of each entry starts now, unless the entry says {@link #KEEP}. */
    void write(BACnetValue value) throws PropertyException {
        List<EventNotificationSubscription> list = decode(value);
        long now = nanos.getAsLong();
        Map<Key, Entry> next = new LinkedHashMap<>();
        for (EventNotificationSubscription s : list) {
            Key key = Key.of(s);
            if (s.timeRemaining() == KEEP) {
                Entry kept = entries.get(key);
                if (kept != null) { // else it ended meanwhile
                    next.put(key, kept);
                }
                continue;
            }
            if (s.timeRemaining() < 1 || s.timeRemaining() > MAX_MINUTES || s.processIdentifier() < 0
                    || s.processIdentifier() > 0xFFFF_FFFFL
                    || rules.refusal(s.recipient(), s.issueConfirmedNotifications(), true) != null) {
                throw PropertyException.valueOutOfRange();
            }
            next.put(key, new Entry(s.issueConfirmedNotifications(), now + s.timeRemaining() * MINUTE_NANOS));
        }
        if (next.size() > max) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        entries = next;
    }

    private static List<EventNotificationSubscription> decode(BACnetValue value) throws PropertyException {
        try {
            return LIST.decode(value);
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
    }

    /** Takes some seconds off the time of each entry: they passed while the server did not run. */
    void elapsed(long seconds) {
        long nanoseconds = Math.min(seconds, MAX_MINUTES * 60) * 1_000_000_000L;
        entries.replaceAll((k, e) -> new Entry(e.confirmed(), e.end() - nanoseconds));
        expire();
    }

    // ---- AddListElement and RemoveListElement --------------------------------------------------------------------

    /** A list service names an entry that is not in the list. */
    static final class NotFound extends Exception {
        private static final long serialVersionUID = 1L;
        private final int element;

        NotFound(int element) {
            super("element " + element, null, false, false);
            this.element = element;
        }

        /** The first element of the request that failed, from 1. */
        int element() {
            return element;
        }
    }

    /**
     * What to write after a list service: the entries that stay with {@link #KEEP}, and the given ones. An added entry
     * replaces the one with the same recipient and process identifier. To remove an entry, these two fields are enough.
     *
     * @param current the list as it is read
     */
    static BACnetValue changed(BACnetValue current, BACnetValue given, boolean removal)
            throws BACnetProtocolException, NotFound {
        Map<Key, EventNotificationSubscription> list = new LinkedHashMap<>();
        for (EventNotificationSubscription s : LIST.decode(current)) {
            list.put(Key.of(s), new EventNotificationSubscription(s.recipient(), s.processIdentifier(),
                    s.issueConfirmedNotifications(), KEEP));
        }
        int element = 0;
        for (EventNotificationSubscription s : LIST.decode(removal ? completed(given) : given)) {
            element++;
            if (!removal) {
                list.put(Key.of(s), s);
            } else if (list.remove(Key.of(s)) == null) {
                throw new NotFound(element);
            }
        }
        return LIST.encode(List.copyOf(list.values()));
    }

    /** The given elements with the fields that a removal can leave out. */
    private static BACnetValue completed(BACnetValue given) {
        List<BACnetValue> filler = ((BACnetValue.ValueList) EventNotificationSubscription.TYPE.encode(
                new EventNotificationSubscription(new Recipient.OfDevice(com.monindo.protocol.bacnet.ObjectIdentifier
                        .of(com.monindo.protocol.bacnet.ObjectType.DEVICE, 0)), 0, false, 1))).values();
        List<BACnetValue> out = new ArrayList<>();
        List<BACnetValue> values = given instanceof BACnetValue.ValueList l ? l.values() : List.of(given);
        int fields = 0;
        for (BACnetValue v : values) {
            if (tag(v) == 0 && fields > 0) {
                out.addAll(filler.subList(Math.min(fields, filler.size()), filler.size()));
                fields = 0;
            }
            out.add(v);
            fields++;
        }
        if (fields >= 2 && fields < filler.size()) {
            out.addAll(filler.subList(fields, filler.size()));
        }
        return new BACnetValue.ValueList(out);
    }

    private static int tag(BACnetValue v) {
        return v instanceof BACnetValue.Constructed c ? c.tagNumber()
                : v instanceof BACnetValue.Context c ? c.tagNumber() : -1;
    }
}
