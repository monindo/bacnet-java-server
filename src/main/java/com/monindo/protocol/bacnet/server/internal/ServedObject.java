package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** An object of the {@link ObjectDatabase}. Accessed under its lock. */
sealed interface ServedObject permits PointObject, DeviceObject, FileObject, TrendLogObject, NetworkPortObject,
        RoutingPortObject, ProprietaryObject, NotificationClassObject,
        EventEnrollmentObject, EventLogObject, AlertEnrollmentObject, NotificationForwarderObject,
        ScheduleObject, CalendarObject {

    ObjectIdentifier identifier();

    /**
     * A private copy to validate a change on before it is committed. The Network Port objects return themselves: they are
     * not stored.
     */
    default ServedObject copy() {
        return this;
    }

    String name();

    /** The properties the application added; none on an object that takes none. */
    default AddedProperties added() {
        return new AddedProperties(List.of());
    }

    /** The event reporting of the object, or {@code null}. */
    default EventStateMachine events() {
        return null;
    }

    /** Runs the fault and event algorithms at {@code now}, see {@link EventStateMachine#evaluate}. */
    default boolean evaluate(LocalDateTime now) {
        return events() != null && events().evaluate(now);
    }

    /** Every property the object has, in a fixed order (Property_List plus the four it excludes). */
    List<PropertyIdentifier> properties();

    /** Classified optional ("O") in the property model: selected by OPTIONAL, not by REQUIRED. */
    boolean isOptional(PropertyIdentifier property);

    /** A BACnetARRAY property: array indexes apply. */
    boolean isArray(PropertyIdentifier property);

    /**
     * {@code false} for a property listed by {@link #properties()} that ReadProperty and ReadPropertyMultiple do not
     * return (property / read-access-denied): the Log_Buffer of a log, read with ReadRange only.
     */
    default boolean readable(PropertyIdentifier property) {
        return true;
    }

    /** The whole value of a property listed by {@link #properties()} (an array as a {@link BACnetValue.ValueList}). */
    BACnetValue read(PropertyIdentifier property);

    /** Property_List: every property except Object_Identifier, Object_Name, Object_Type and Property_List itself. */
    static BACnetValue propertyList(List<PropertyIdentifier> properties) {
        List<BACnetValue> out = new ArrayList<>();
        for (PropertyIdentifier p : properties) {
            if (!excludedFromPropertyList(p)) {
                out.add(new BACnetValue.Enumerated(p.value()));
            }
        }
        return new BACnetValue.ValueList(out);
    }

    static boolean excludedFromPropertyList(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.OBJECT_IDENTIFIER) || p.equals(PropertyIdentifier.OBJECT_NAME)
                || p.equals(PropertyIdentifier.OBJECT_TYPE) || p.equals(PropertyIdentifier.PROPERTY_LIST);
    }
}
