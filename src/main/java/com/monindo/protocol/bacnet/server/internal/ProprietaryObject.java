package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.util.ArrayList;
import java.util.List;

/** An object of a proprietary type: the properties every object has, and those the application added. */
final class ProprietaryObject implements ServedObject {

    private final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;

    ProprietaryObject(LocalObject spec) {
        this.spec = spec;
        this.added = new AddedProperties(spec.addedProperties());
        List<PropertyIdentifier> own = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST));
        spec.description().ifPresent(d -> own.add(PropertyIdentifier.DESCRIPTION));
        this.properties = added.after(own);
    }

    private ProprietaryObject(ProprietaryObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
    }

    @Override
    public ServedObject copy() {
        return new ProprietaryObject(this);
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
        return property.equals(PropertyIdentifier.DESCRIPTION) || added.contains(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return property.equals(PropertyIdentifier.PROPERTY_LIST) || added.isArray(property);
    }

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        if (added.contains(p)) {
            return added.value(p);
        }
        if (p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)) {
            return new BACnetValue.ObjectId(spec.identifier());
        }
        if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
            return BACnetValue.CharacterString.of(spec.name());
        }
        if (p.equals(PropertyIdentifier.OBJECT_TYPE)) {
            return new BACnetValue.Enumerated(spec.type().value());
        }
        if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties);
        }
        return BACnetValue.CharacterString.of(spec.description().orElseThrow());
    }
}
