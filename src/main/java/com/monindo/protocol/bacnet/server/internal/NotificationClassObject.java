package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.Destination;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * A Notification Class object: the priorities, the transitions that need an acknowledgement and the recipients of the
 * event objects that name its instance. Accessed under the {@link ObjectDatabase} lock.
 */
final class NotificationClassObject implements ServedObject {

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final int[] priorities;
    private EventTransitions ackRequired;
    private final RecipientList recipients;

    /** @throws IllegalArgumentException when a recipient of {@code spec} is refused, or there are too many */
    NotificationClassObject(LocalObject spec, RecipientRules rules, int maxRecipients) {
        this.spec = spec;
        this.added = new AddedProperties(spec.addedProperties());
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.NOTIFICATION_CLASS, PropertyIdentifier.PRIORITY, PropertyIdentifier.ACK_REQUIRED,
                PropertyIdentifier.RECIPIENT_LIST));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
        this.priorities = spec.notificationPriorities().stream().mapToInt(Integer::intValue).toArray();
        this.ackRequired = spec.notificationAckRequired();
        this.recipients = new RecipientList(spec.recipients(), rules, maxRecipients, false);
    }

    private NotificationClassObject(NotificationClassObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.priorities = o.priorities.clone();
        this.ackRequired = o.ackRequired;
        this.recipients = new RecipientList(o.recipients);
    }

    @Override
    public ServedObject copy() {
        return new NotificationClassObject(this);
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
    public boolean isOptional(PropertyIdentifier property) {
        return added.contains(property) || property.equals(PropertyIdentifier.DESCRIPTION);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return added.isArray(property) || property.equals(PropertyIdentifier.PROPERTY_LIST)
                || property.equals(PropertyIdentifier.PRIORITY);
    }

    int priority(int transition) {
        return priorities[transition];
    }

    EventTransitions ackRequired() {
        return ackRequired;
    }

    /** The destinations of a transition of the given kind at {@code time}. */
    List<Destination> destinations(int transition, LocalDateTime time) {
        return recipients.wanting(transition, time);
    }

    /** Every destination. */
    List<Destination> destinations() {
        return recipients.all();
    }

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
        } else if (p.equals(PropertyIdentifier.NOTIFICATION_CLASS)) {
            return new BACnetValue.Unsigned(spec.identifier().instance());
        } else if (p.equals(PropertyIdentifier.PRIORITY)) {
            List<BACnetValue> out = new ArrayList<>(3);
            for (int priority : priorities) {
                out.add(new BACnetValue.Unsigned(priority));
            }
            return new BACnetValue.ValueList(out);
        } else if (p.equals(PropertyIdentifier.ACK_REQUIRED)) {
            return ackRequired.toBitString();
        } else if (p.equals(PropertyIdentifier.RECIPIENT_LIST)) {
            return recipients.read();
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** The properties that a permitted write changes. */
    static boolean isWritable(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.PRIORITY) || p.equals(PropertyIdentifier.ACK_REQUIRED)
                || p.equals(PropertyIdentifier.RECIPIENT_LIST);
    }

    /**
     * Writes Priority, Ack_Required or Recipient_List.
     *
     * @throws PropertyException the datatype, the range or the index is wrong, or a recipient is refused
     */
    void write(PropertyReference ref, BACnetValue value) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent() && !p.equals(PropertyIdentifier.PRIORITY)) {
            throw PropertyException.notAnArray();
        }
        if (p.equals(PropertyIdentifier.PRIORITY)) {
            writePriority(ref, value);
        } else if (p.equals(PropertyIdentifier.ACK_REQUIRED)) {
            ackRequired = ServerValues.transitions(value);
        } else {
            recipients.write(value);
        }
    }

    private void writePriority(PropertyReference ref, BACnetValue value) throws PropertyException {
        if (ref.arrayIndex().isPresent()) {
            long index = ref.arrayIndex().getAsLong();
            if (index == 0) {
                throw PropertyException.writeAccessDenied(); // the size of the array is fixed
            }
            if (index < 1 || index > priorities.length) {
                throw PropertyException.invalidArrayIndex();
            }
            priorities[(int) index - 1] = priority(value);
            return;
        }
        if (!(value instanceof BACnetValue.ValueList l)) {
            throw PropertyException.invalidDatatype();
        }
        if (l.values().size() != priorities.length) {
            throw PropertyException.valueOutOfRange();
        }
        int[] all = new int[priorities.length];
        for (int i = 0; i < all.length; i++) {
            all[i] = priority(l.values().get(i));
        }
        System.arraycopy(all, 0, priorities, 0, all.length);
    }

    private static int priority(BACnetValue value) throws PropertyException {
        if (!(value instanceof BACnetValue.Unsigned u)) {
            throw PropertyException.invalidDatatype();
        }
        if (u.value() < 0 || u.value() > 255) {
            throw PropertyException.valueOutOfRange();
        }
        return (int) u.value();
    }
}
