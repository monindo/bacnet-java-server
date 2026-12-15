package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.internal.ObjectDatabase.CreateRefused;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.apdu.ObjectManagementCodec.InitialValue;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import java.util.List;
import java.util.Set;

/**
 * CreateObject on an {@link ObjectDatabase}: the object types that can be created and their initial values.
 */
final class DatabaseCreation {

    private final ObjectDatabase db;

    DatabaseCreation(ObjectDatabase db) {
        this.db = db;
    }

    /** The object types a CreateObject may create: value objects, built writable (not commandable). */
    static final Set<ObjectType> CREATABLE = Set.of(ObjectType.ANALOG_VALUE, ObjectType.BINARY_VALUE,
            ObjectType.MULTI_STATE_VALUE);

    /**
     * CreateObject, after the object-management policy permitted it: an analog, binary or multi-state
     * value, writable, by type (the lowest free instance) or by identifier. Initial values accepted: Object_Name
     * (unique, 1..{@value LocalObject#MAX_TEXT} characters; default {@code <type>-<instance>}), Present_Value,
     * Description, Out_Of_Service, Number_Of_States (multi-state), Units and COV_Increment (analog). Every check is
     * made before anything is added.
     *
     * @return the identifier of the object created
     * @throws CreateRefused with the error and the 1-based element of the first initial value refused (0 when the
     *                       refusal is not about an initial value)
     */
    ObjectIdentifier create(ObjectType type, ObjectIdentifier requested, List<InitialValue> values)
            throws CreateRefused {
        return db.locked(() -> {
            PointObject o = prepare(type, requested, values);
            insert(o);
            return o.identifier();
        });
    }

    /** Every check of a CreateObject and the object it would add; adds nothing. Database lock held. */
    PointObject prepare(ObjectType type, ObjectIdentifier requested, List<InitialValue> values)
            throws CreateRefused {
        if (!CREATABLE.contains(type)) {
            throw new CreateRefused(ErrorClass.OBJECT, ErrorCode.DYNAMIC_CREATION_NOT_SUPPORTED, 0);
        }
        if (requested != null) {
            if (requested.instance() == ObjectIdentifier.WILDCARD_INSTANCE) {
                throw new CreateRefused(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE, 0);
            }
            if (db.objects.containsKey(requested) || requested.equals(db.device.identifier())) {
                throw new CreateRefused(ErrorClass.OBJECT, ErrorCode.OBJECT_IDENTIFIER_ALREADY_EXISTS, 0);
            }
        }
        if (db.objects.size() >= db.maxObjects) {
            throw new CreateRefused(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_FOR_OBJECT, 0);
        }
        ObjectIdentifier free = requested != null ? requested : freeIdentifier(type);
        InitialObject initial = initialObject(free, values);
        PointObject o = new PointObject(initial.spec());
        if (initial.outOfService()) {
            o.setOutOfService(true);
        }
        return o;
    }

    /** Adds a prepared object. Database lock held. */
    void insert(PointObject o) {
        db.objects.put(o.identifier(), o);
        db.names.put(o.name(), o.identifier());
        db.device.incrementDatabaseRevision();
    }

    private ObjectIdentifier freeIdentifier(ObjectType type) throws CreateRefused {
        for (int i = 0; i < ObjectIdentifier.WILDCARD_INSTANCE; i++) {
            ObjectIdentifier id = ObjectIdentifier.of(type, i);
            if (!db.objects.containsKey(id)) {
                return id;
            }
        }
        throw new CreateRefused(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_FOR_OBJECT, 0);
    }

    private record InitialObject(LocalObject spec, boolean outOfService) {
    }

    /** Checks the initial values against the property model and builds the object. Database lock held. */
    private InitialObject initialObject(ObjectIdentifier id, List<InitialValue> values) throws CreateRefused {
        ObjectType type = id.type();
        String name = null;
        long nameElement = 0;
        BACnetValue presentValue = null;
        long presentValueElement = 0;
        String description = null;
        boolean outOfService = false;
        int states = 1;
        Integer units = null;
        Float covIncrement = null;
        List<PropertyIdentifier> model = PointObject.buildPropertyList(builder(type, id.instance(), "-", 1).build());
        for (int i = 0; i < values.size(); i++) {
            long element = i + 1L;
            InitialValue v = values.get(i);
            PropertyIdentifier p = v.reference().property();
            BACnetValue value = v.value();
            if (v.priority() != -1 && (v.priority() < 1 || v.priority() > 16)) {
                throw new CreateRefused(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE, element);
            }
            boolean accepted = p.equals(PropertyIdentifier.OBJECT_NAME) || p.equals(PropertyIdentifier.PRESENT_VALUE)
                    || p.equals(PropertyIdentifier.DESCRIPTION) || p.equals(PropertyIdentifier.OUT_OF_SERVICE)
                    || (p.equals(PropertyIdentifier.NUMBER_OF_STATES) && type.equals(ObjectType.MULTI_STATE_VALUE))
                    || ((p.equals(PropertyIdentifier.UNITS) || p.equals(PropertyIdentifier.COV_INCREMENT))
                    && type.equals(ObjectType.ANALOG_VALUE));
            if (!accepted) {
                throw new CreateRefused(ErrorClass.PROPERTY, model.contains(p) ? ErrorCode.WRITE_ACCESS_DENIED
                        : ErrorCode.UNKNOWN_PROPERTY, element);
            }
            if (v.reference().arrayIndex().isPresent()) {
                throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.PROPERTY_IS_NOT_AN_ARRAY, element);
            }
            if (p.equals(PropertyIdentifier.OBJECT_NAME) || p.equals(PropertyIdentifier.DESCRIPTION)) {
                String text = text(value, element, p.equals(PropertyIdentifier.OBJECT_NAME));
                if (p.equals(PropertyIdentifier.OBJECT_NAME)) {
                    name = text;
                    nameElement = element;
                } else {
                    description = text;
                }
            } else if (p.equals(PropertyIdentifier.PRESENT_VALUE)) {
                presentValue = value;
                presentValueElement = element;
            } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
                if (!(value instanceof BACnetValue.Bool b)) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, element);
                }
                outOfService = b.value();
            } else if (p.equals(PropertyIdentifier.NUMBER_OF_STATES)) {
                if (!(value instanceof BACnetValue.Unsigned u)) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, element);
                }
                if (u.value() < 1 || u.value() > LocalObject.MAX_STATES) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, element);
                }
                states = (int) u.value();
            } else if (p.equals(PropertyIdentifier.UNITS)) {
                if (!(value instanceof BACnetValue.Enumerated e)) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, element);
                }
                if (e.value() < 0 || e.value() > 0xFFFF) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, element);
                }
                units = (int) e.value();
            } else {
                if (!(value instanceof BACnetValue.Real r)) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, element);
                }
                if (!Float.isFinite(r.value()) || r.value() < 0) {
                    throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, element);
                }
                covIncrement = r.value();
            }
        }
        if (name == null) {
            name = type.name() + "-" + id.instance();
        }
        if (db.names.containsKey(name)) {
            throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.DUPLICATE_NAME, nameElement);
        }
        LocalObject.Builder b = builder(type, id.instance(), name, states);
        if (description != null) {
            b.description(description);
        }
        if (units != null) {
            b.units(units);
        }
        if (covIncrement != null) {
            b.covIncrement(covIncrement);
        }
        if (presentValue != null) {
            String bad = builder(type, id.instance(), name, states).build().checkPresentValue(presentValue);
            if (bad != null) {
                throw new CreateRefused(ErrorClass.PROPERTY, "datatype".equals(bad) ? ErrorCode.INVALID_DATA_TYPE
                        : ErrorCode.VALUE_OUT_OF_RANGE, presentValueElement);
            }
            b.presentValue(presentValue);
        }
        return new InitialObject(b.build(), outOfService);
    }

    static LocalObject.Builder builder(ObjectType type, int instance, String name, int states) {
        LocalObject.Builder b;
        if (type.equals(ObjectType.ANALOG_VALUE)) {
            b = LocalObject.analogValue(instance, name);
        } else if (type.equals(ObjectType.BINARY_VALUE)) {
            b = LocalObject.binaryValue(instance, name);
        } else {
            b = LocalObject.multiStateValue(instance, name, states);
        }
        return b.writable();
    }

    private static String text(BACnetValue value, long element, boolean name) throws CreateRefused {
        if (!(value instanceof BACnetValue.CharacterString cs)) {
            throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, element);
        }
        String text = cs.text();
        if (text == null || text.length() > LocalObject.MAX_TEXT || (name && text.isEmpty())) {
            throw new CreateRefused(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE, element);
        }
        return text;
    }
}
