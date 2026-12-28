package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * A Calendar object: its Present_Value is TRUE on the dates that an entry of Date_List matches. Accessed under the
 * {@link ObjectDatabase} lock.
 */
final class CalendarObject implements ServedObject {

    private static final Datatype<List<CalendarEntry>> ENTRIES = Datatypes.listOf(CalendarEntry.TYPE);

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final int maxEntries;
    private List<CalendarEntry> dates;
    private boolean presentValue;

    /** @throws IllegalArgumentException when there are too many entries */
    CalendarObject(LocalObject spec, int maxEntries, LocalDateTime now) {
        this.spec = spec;
        this.added = new AddedProperties(spec.addedProperties());
        this.maxEntries = maxEntries;
        if (spec.dateList().size() > maxEntries) {
            throw new IllegalArgumentException("more than " + maxEntries + " calendar entries");
        }
        this.dates = spec.dateList();
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.DATE_LIST));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
        evaluate(now);
    }

    private CalendarObject(CalendarObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.maxEntries = o.maxEntries;
        this.dates = o.dates;
        this.presentValue = o.presentValue;
    }

    @Override
    public ServedObject copy() {
        return new CalendarObject(this);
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
    public boolean isOptional(PropertyIdentifier p) {
        return added.contains(p) || p.equals(PropertyIdentifier.DESCRIPTION);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || p.equals(PropertyIdentifier.PROPERTY_LIST);
    }

    /** Calculates Present_Value; {@code true} when it changed. */
    @Override
    public boolean evaluate(LocalDateTime now) {
        boolean before = presentValue;
        presentValue = dates.stream().anyMatch(e -> ScheduleRules.matches(e, now.toLocalDate()));
        return presentValue != before;
    }

    boolean presentValue() {
        return presentValue;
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
            return new BACnetValue.Bool(presentValue);
        } else if (p.equals(PropertyIdentifier.DATE_LIST)) {
            BACnetValue list = ENTRIES.encode(dates);
            // One entry stays a list: AddListElement and RemoveListElement need to see one.
            return list instanceof BACnetValue.ValueList ? list : new BACnetValue.ValueList(List.of(list));
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** The properties that a permitted write, or the application, changes. */
    static boolean isWritable(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.DATE_LIST);
    }

    /**
     * Writes Date_List, and calculates Present_Value.
     *
     * @throws PropertyException the property is not writable, or an entry is not valid
     */
    void write(PropertyReference ref, BACnetValue value, LocalDateTime now) throws PropertyException {
        if (!isWritable(ref.property())) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        List<CalendarEntry> list;
        try {
            list = ENTRIES.decode(ServerValues.flat(value));
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        if (list.size() > maxEntries) {
            throw new PropertyException(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
        }
        for (CalendarEntry e : list) {
            PropertyException.check(ScheduleRules.problem(e));
        }
        dates = list;
        evaluate(now);
    }
}
