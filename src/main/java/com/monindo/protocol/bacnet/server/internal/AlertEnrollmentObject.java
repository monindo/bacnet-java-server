package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;

/**
 * An Alert Enrollment object: it sends the alerts of the application, which are information without a state.
 * Event_State is always normal, and nobody acknowledges an alert. Accessed under the {@link ObjectDatabase} lock.
 */
final class AlertEnrollmentObject implements ServedObject, EventStateMachine.Subject {

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final EventStateMachine events;
    /** Present_Value: the object that the latest alert is about. */
    private ObjectIdentifier source;

    /** @param device the server's own Device object */
    AlertEnrollmentObject(LocalObject spec, ObjectIdentifier device, LongFunction<NotificationClassObject> classes) {
        this.spec = spec;
        this.source = device;
        this.added = new AddedProperties(spec.addedProperties());
        this.events = new EventStateMachine(this, spec.eventReporting().orElseThrow(), classes);
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.EVENT_STATE,
                PropertyIdentifier.EVENT_DETECTION_ENABLE, PropertyIdentifier.NOTIFICATION_CLASS,
                PropertyIdentifier.EVENT_ENABLE, PropertyIdentifier.ACKED_TRANSITIONS,
                PropertyIdentifier.NOTIFY_TYPE, PropertyIdentifier.EVENT_TIME_STAMPS));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
    }

    private AlertEnrollmentObject(AlertEnrollmentObject o) {
        this.spec = o.spec;
        this.source = o.source;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.events = new EventStateMachine(o.events, this);
    }

    @Override
    public ServedObject copy() {
        return new AlertEnrollmentObject(this);
    }

    /** Issues an alert about {@code about}; {@code false} when Event_Detection_Enable is FALSE. */
    boolean issue(ObjectIdentifier about, NotificationParameters values, LocalDateTime now) {
        if (!events.inform(values, now)) {
            return false;
        }
        source = about;
        return true;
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
    public EventStateMachine events() {
        return events;
    }

    @Override
    public List<PropertyIdentifier> properties() {
        return properties;
    }

    @Override
    public boolean isOptional(PropertyIdentifier p) {
        return added.contains(p) || p.equals(PropertyIdentifier.DESCRIPTION);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || p.equals(PropertyIdentifier.PROPERTY_LIST)
                || p.equals(PropertyIdentifier.EVENT_TIME_STAMPS);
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
        } else if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
            return new BACnetValue.ObjectId(source);
        }
        BACnetValue value = events.read(p);
        if (value == null) {
            throw new IllegalStateException("property not in the model: " + p);
        }
        return value;
    }

    /** Writes Event_Detection_Enable, Event_Enable or Notification_Class. */
    void write(PropertyReference ref, BACnetValue value) throws PropertyException {
        if (!EventStateMachine.isWritable(ref.property())) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        events.write(ref.property(), value);
    }

    /** Puts back the stored Present_Value. */
    void restore(BACnetValue value) throws PropertyException {
        if (!(value instanceof BACnetValue.ObjectId id)) {
            throw PropertyException.invalidDatatype();
        }
        source = id.value();
    }

    // ---- what the event state needs: there is no fault and no algorithm -------------------------------------------

    @Override
    public long reliabilityValue() {
        return 0;
    }

    @Override
    public StatusFlags flags() {
        return new StatusFlags(false, false, false, false);
    }

    @Override
    public NotificationParameters faultValues() {
        return null;
    }

    @Override
    public NotificationParameters forcedValues() {
        return null;
    }

    @Override
    public EventAlgorithm algorithm() {
        return null;
    }
}
