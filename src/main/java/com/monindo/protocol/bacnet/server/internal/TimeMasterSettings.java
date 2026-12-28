package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.TimeMaster;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.Recipient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** The five properties of the time master in the Device object. Accessed under the {@link ObjectDatabase} lock. */
final class TimeMasterSettings {

    /** The properties, which a Device object has all together or not at all. */
    static final List<PropertyIdentifier> PROPERTIES = List.of(PropertyIdentifier.TIME_SYNCHRONIZATION_RECIPIENTS,
            PropertyIdentifier.UTC_TIME_SYNCHRONIZATION_RECIPIENTS, PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL,
            PropertyIdentifier.ALIGN_INTERVALS, PropertyIdentifier.INTERVAL_OFFSET);

    private static final Datatype<List<Recipient>> RECIPIENTS = Datatypes.listOf(Recipient.TYPE);
    private static final long MAX_MINUTES = 0xFFFF_FFFFL;

    /**
     * The values at one moment.
     *
     * @param interval minutes; 0: nothing is sent periodically
     * @param offset   minutes
     */
    record Values(List<Recipient> recipients, List<Recipient> utcRecipients, long interval, boolean align, long offset) {

        List<Recipient> recipients(boolean utc) {
            return utc ? utcRecipients : recipients;
        }
    }

    private final Supplier<RecipientRules> rules;
    private final int max;
    private Values values;

    TimeMasterSettings(TimeMaster configured, Supplier<RecipientRules> rules, int max) {
        this.rules = rules;
        this.max = max;
        this.values = new Values(configured.recipients(), configured.utcRecipients(), configured.interval().toMinutes(),
                configured.alignedOffset().isPresent(), configured.alignedOffset().map(Duration::toMinutes).orElse(0L));
    }

    private TimeMasterSettings(TimeMasterSettings o) {
        this.rules = o.rules;
        this.max = o.max;
        this.values = o.values;
    }

    TimeMasterSettings copy() {
        return new TimeMasterSettings(this);
    }

    Values values() {
        return values;
    }

    /** @throws IllegalArgumentException when the application configured a recipient that is refused, or too many */
    void check() {
        for (boolean utc : new boolean[] {false, true}) {
            List<Recipient> list = values.recipients(utc);
            if (list.size() > max) {
                throw new IllegalArgumentException("timeMaster(..): more than " + max + " recipients in a list");
            }
            for (Recipient r : list) {
                String refused = refusal(r, true);
                if (refused != null) {
                    throw new IllegalArgumentException("timeMaster(..): recipient refused: " + refused);
                }
            }
        }
    }

    /** Why a recipient is refused, or {@code null}. The application can always give a broadcast address. */
    private String refusal(Recipient r, boolean local) {
        RecipientRules rule = rules.get();
        if (rule.isBroadcast(r)) {
            return local ? null : rule.refusal(r, false, false);
        }
        return rule.refusal(r, false, true); // as in a forwarder, the server itself is no recipient
    }

    BACnetValue read(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.TIME_SYNCHRONIZATION_RECIPIENTS)) {
            return encode(values.recipients());
        } else if (p.equals(PropertyIdentifier.UTC_TIME_SYNCHRONIZATION_RECIPIENTS)) {
            return encode(values.utcRecipients());
        } else if (p.equals(PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL)) {
            return new BACnetValue.Unsigned(values.interval());
        } else if (p.equals(PropertyIdentifier.ALIGN_INTERVALS)) {
            return new BACnetValue.Bool(values.align());
        }
        return new BACnetValue.Unsigned(values.offset());
    }

    /** A list, also with one element. */
    private static BACnetValue encode(List<Recipient> recipients) {
        BACnetValue list = RECIPIENTS.encode(recipients);
        return list instanceof BACnetValue.ValueList ? list : new BACnetValue.ValueList(List.of(list));
    }

    /**
     * Changes one property.
     *
     * @param local whether the application changes it, or the network permitted it before: a broadcast address then needs
     *              no other permission
     * @throws PropertyException the datatype, the range or an index is wrong, or a recipient is refused
     */
    void write(PropertyReference ref, BACnetValue value, boolean local) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        Values v = values;
        if (p.equals(PropertyIdentifier.TIME_SYNCHRONIZATION_RECIPIENTS)) {
            values = new Values(list(value, v.recipients(), local), v.utcRecipients(), v.interval(), v.align(), v.offset());
        } else if (p.equals(PropertyIdentifier.UTC_TIME_SYNCHRONIZATION_RECIPIENTS)) {
            values = new Values(v.recipients(), list(value, v.utcRecipients(), local), v.interval(), v.align(), v.offset());
        } else if (p.equals(PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL)) {
            values = new Values(v.recipients(), v.utcRecipients(), ServerValues.unsigned(value, MAX_MINUTES), v.align(),
                    v.offset());
        } else if (p.equals(PropertyIdentifier.ALIGN_INTERVALS)) {
            values = new Values(v.recipients(), v.utcRecipients(), v.interval(), ServerValues.bool(value), v.offset());
        } else {
            values = new Values(v.recipients(), v.utcRecipients(), v.interval(), v.align(),
                    ServerValues.unsigned(value, MAX_MINUTES));
        }
    }

    /** A recipient that the list has already stays allowed: a client can add one next to those of the application. */
    private List<Recipient> list(BACnetValue value, List<Recipient> current, boolean local) throws PropertyException {
        List<Recipient> list;
        try {
            list = List.copyOf(RECIPIENTS.decode(ServerValues.flat(value)));
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        if (list.size() > max) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        Set<Recipient> known = new HashSet<>(current);
        for (Recipient r : list) {
            if (r instanceof Recipient.Unknown) {
                throw PropertyException.invalidDatatype();
            }
            if (!known.contains(r) && refusal(r, local) != null) {
                throw PropertyException.valueOutOfRange();
            }
        }
        return list;
    }
}
