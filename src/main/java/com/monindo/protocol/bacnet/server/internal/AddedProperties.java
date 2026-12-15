package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The properties an application added to one object, with their values. A new value must have the datatype of the
 * value the property was declared with. Accessed under the {@link ObjectDatabase} lock.
 */
final class AddedProperties {

    /** A property as declared and its current value. */
    private static final class Entry {
        final LocalObject.Property declared;
        BACnetValue value;

        Entry(LocalObject.Property declared) {
            this.declared = declared;
            this.value = declared.value();
        }
    }

    private final Map<PropertyIdentifier, Entry> entries = new LinkedHashMap<>();

    AddedProperties(List<LocalObject.Property> declared) {
        declared.forEach(p -> entries.put(p.identifier(), new Entry(p)));
    }

    AddedProperties copy() {
        AddedProperties copy = new AddedProperties(List.of());
        entries.forEach((p, e) -> {
            Entry c = new Entry(e.declared);
            c.value = e.value;
            copy.entries.put(p, c);
        });
        return copy;
    }

    boolean isWritable(PropertyIdentifier p) {
        Entry e = entries.get(p);
        return e != null && e.declared.writable();
    }

    boolean contains(PropertyIdentifier p) {
        return entries.containsKey(p);
    }

    boolean isArray(PropertyIdentifier p) {
        Entry e = entries.get(p);
        return e != null && e.declared.array();
    }

    BACnetValue value(PropertyIdentifier p) {
        return entries.get(p).value;
    }

    /** {@code own}, then the added properties. */
    List<PropertyIdentifier> after(List<PropertyIdentifier> own) {
        List<PropertyIdentifier> all = new ArrayList<>(own);
        all.addAll(entries.keySet());
        return List.copyOf(all);
    }

    /** A write from the network, after the write policy permitted it. */
    void write(PropertyReference ref, BACnetValue value) throws PropertyException {
        Entry e = entries.get(ref.property());
        if (!e.declared.writable()) {
            throw PropertyException.writeAccessDenied();
        }
        if (ref.arrayIndex().isEmpty()) {
            BACnetValue next = shaped(e.declared, value);
            if (next == null) {
                throw PropertyException.invalidDatatype();
            }
            e.value = next;
            return;
        }
        if (!e.declared.array()) {
            throw PropertyException.notAnArray();
        }
        List<BACnetValue> elements = new ArrayList<>(((BACnetValue.ValueList) e.value).values());
        long index = ref.arrayIndex().getAsLong();
        if (index == 0) {
            throw PropertyException.writeAccessDenied(); // an added array has a fixed size
        }
        if (index > elements.size()) {
            throw PropertyException.invalidArrayIndex();
        }
        int i = (int) index - 1;
        if (!sameDatatype(elements.get(i), value)) {
            throw PropertyException.invalidDatatype();
        }
        elements.set(i, value);
        e.value = new BACnetValue.ValueList(elements);
    }

    /** A local change. */
    void set(PropertyIdentifier p, BACnetValue value) {
        Entry e = entries.get(p);
        BACnetValue next = shaped(e.declared, value);
        if (next == null) {
            throw new IllegalArgumentException("value has the wrong datatype for property " + p.value());
        }
        e.value = next;
    }

    /**
     * {@code value} as the declared property holds it, or {@code null} when the datatype differs. A list of one element
     * arrives from the network as the element itself.
     */
    private static BACnetValue shaped(LocalObject.Property declared, BACnetValue value) {
        if (!(declared.value() instanceof BACnetValue.ValueList template)) {
            return sameDatatype(declared.value(), value) ? value : null;
        }
        List<BACnetValue> next = value instanceof BACnetValue.ValueList l ? l.values() : List.of(value);
        if (declared.array()) {
            if (next.size() != template.values().size()) {
                return null;
            }
            for (int i = 0; i < next.size(); i++) {
                if (!sameDatatype(template.values().get(i), next.get(i))) {
                    return null;
                }
            }
        } else {
            // a list: each element has a datatype that the declared list holds
            for (BACnetValue element : next) {
                if (template.values().stream().noneMatch(t -> sameDatatype(t, element))) {
                    return null;
                }
            }
        }
        return new BACnetValue.ValueList(next);
    }

    private static boolean sameDatatype(BACnetValue declared, BACnetValue value) {
        if (declared instanceof BACnetValue.Context c) {
            return value instanceof BACnetValue.Context v && v.tagNumber() == c.tagNumber();
        }
        if (declared instanceof BACnetValue.Constructed c) {
            return value instanceof BACnetValue.Constructed v && v.tagNumber() == c.tagNumber();
        }
        return declared.getClass() == value.getClass();
    }
}
