package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.ListElementPolicy;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ObjectManagementCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.server.RemoteListChange;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.ListElementRequest;
import com.monindo.protocol.bacnet.type.PropertyDatatypes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * AddListElement and RemoveListElement over the writable list properties: policy first, then the list is read,
 * changed and written back through the property model, which keeps every check a write has. A request changes all
 * of its elements or none. Lists are bounded.
 */
final class ListElementHandler extends ServiceHandler {

    private static final long NO_PRIORITY = -1;

    /** Serialises changes, so two requests cannot lose each other's elements. */
    private final Object lock = new Object();

    ListElementHandler(ServerContext context) {
        super(context);
    }

    Answer change(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        ListElementRequest req = ServiceCodec.decode(ListElementRequest.TYPE, c.parameters(), decodeLimits);
        boolean removal = c.serviceChoice() == ServiceChoice.REMOVE_LIST_ELEMENT;
        ObjectIdentifier object = database.resolve(req.objectIdentifier());
        PropertyReference property = req.propertyArrayIndex().isPresent()
                ? PropertyReference.of(req.propertyIdentifier(), req.propertyArrayIndex().get())
                : PropertyReference.of(req.propertyIdentifier());
        RemoteListChange change = new RemoteListChange(Instant.now(), source, object, property, req.listOfElements(),
                removal);
        String what = object + " " + property.property().name() + (removal ? " remove" : " add");
        ListElementPolicy policy = config.handlers().listElements();
        String refused = refusal(policy::permits, change, "list-element policy", policy == ListElementPolicy.denyAll(),
                source, true);
        if (refused == null && !removal) {
            // The write policy decides about the members that a schedule gets, however the request adds them.
            refused = refusedTarget(new RemoteWrite(change.time(), source, object, property, req.listOfElements(), null,
                    requester(source)));
        }
        if (refused != null) {
            stats.writesDenied.increment();
            diagnostics.emit(Kind.WRITE_DENIED, source, what + ": " + refused);
            return failed(c, new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED), 0);
        }
        if (persistence != null && !database.isNetworkPort(object)) {
            return persistence.execute(source, c, () -> failed(c, DEVICE_BUSY, 0), tx -> {
                BACnetValue written;
                try {
                    ServedObject o = tx.view(object);
                    written = changed(c, req, object, ObjectDatabase.readLocked(o, property),
                            o.isArray(property.property()), property);
                    tx.write(object, property, written, NO_PRIORITY);
                } catch (Refused e) {
                    return (committed, late) -> failed(c, e.error, e.element);
                } catch (PropertyException e) {
                    return (committed, late) -> failed(c, e.error(), 0);
                }
                return (committed, late) -> {
                    if (!committed) {
                        return failed(c, STORE_FAILED, 0);
                    }
                    return done(c, change, written, what);
                };
            });
        }
        BACnetValue written;
        synchronized (lock) {
            try {
                BACnetValue current = database.read(object, property);
                written = changed(c, req, object, current, database.isArray(object, property.property()), property);
                database.write(object, property, written, NO_PRIORITY);
            } catch (Refused e) {
                return failed(c, e.error, e.element);
            } catch (PropertyException e) {
                return failed(c, e.error(), 0);
            }
        }
        return done(c, change, written, what);
    }

    /** A change of a list refused, with the first element that failed. */
    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient BACnetError error;
        private final long element;

        Refused(ErrorClass errorClass, ErrorCode errorCode, long element) {
            super(errorClass.name() + "/" + errorCode.name(), null, false, false);
            this.error = new BACnetError(errorClass, errorCode);
            this.element = element;
        }
    }

    /** The list after the request's elements were added or removed. */
    private BACnetValue changed(Apdu.ConfirmedRequest c, ListElementRequest req, ObjectIdentifier object,
                                BACnetValue current, boolean array, PropertyReference property) throws Refused {
        boolean removal = c.serviceChoice() == ServiceChoice.REMOVE_LIST_ELEMENT;
        try {
            if (isSubscriptions(object, property)) {
                return SubscribedRecipients.changed(current, req.listOfElements(), removal);
            }
            Datatype<?> datatype = PropertyDatatypes
                    .of(object.type(), property.property(), property.arrayIndex()).orElse(null);
            if (array && property.arrayIndex().isEmpty() || !(current instanceof BACnetValue.ValueList)) {
                throw new Refused(ErrorClass.SERVICES, ErrorCode.PROPERTY_IS_NOT_A_LIST, 0);
            }
            List<BACnetValue> list = elements(datatype, current);
            List<BACnetValue> given = elements(datatype, req.listOfElements());
            for (int i = 0; i < given.size(); i++) {
                BACnetValue element = given.get(i);
                if (removal) {
                    if (!list.remove(element)) {
                        throw new Refused(ErrorClass.SERVICES, ErrorCode.LIST_ELEMENT_NOT_FOUND, i + 1);
                    }
                } else if (!list.contains(element)) {
                    if (list.size() >= limits.maxListElements()) {
                        throw new Refused(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_ADD_LIST_ELEMENT, i + 1);
                    }
                    list.add(element);
                }
            }
            return flatten(list);
        } catch (SubscribedRecipients.NotFound e) {
            throw new Refused(ErrorClass.SERVICES, ErrorCode.LIST_ELEMENT_NOT_FOUND, e.element());
        } catch (BACnetProtocolException e) {
            throw new Refused(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE, 0);
        }
    }

    /** The subscriptions of a Notification Forwarder: a part of the entry identifies it. */
    private static boolean isSubscriptions(ObjectIdentifier object, PropertyReference property) {
        return object.type().equals(ObjectType.NOTIFICATION_FORWARDER) && property.arrayIndex().isEmpty()
                && property.property().equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS);
    }

    private Answer done(Apdu.ConfirmedRequest c, RemoteListChange change, BACnetValue written, String what) {
        stats.writesAccepted.increment();
        diagnostics.emit(Kind.WRITE_ACCEPTED, change.peer(), what);
        Consumer<RemoteWrite> listener = config.access().writeListener();
        if (listener != null) {
            RemoteWrite done = new RemoteWrite(change.time(), change.peer(), change.object(), change.property(),
                    isSubscriptions(change.object(), change.property()) ? asRead(change, written) : written, null,
                    requester(change.peer()));
            callback(() -> listener.accept(done));
        }
        return Answer.of(new Apdu.SimpleAck(c.invokeId(), c.serviceChoice()));
    }

    /** The list as a client reads it: what is written has marks for the entries that did not change. */
    private BACnetValue asRead(RemoteListChange change, BACnetValue written) {
        try {
            return database.read(change.object(), change.property());
        } catch (PropertyException e) {
            return written; // the object is gone
        }
    }

    /**
     * The elements of a list value, one generic value per element (an element of a constructed datatype spans several
     * tags: it is kept as one list). Without a datatype every value is an element.
     */
    private static List<BACnetValue> elements(Datatype<?> datatype, BACnetValue value)
            throws BACnetProtocolException {
        List<BACnetValue> values = value instanceof BACnetValue.ValueList l ? l.values() : List.of(value);
        if (datatype == null) {
            return new ArrayList<>(values);
        }
        return new ArrayList<>(reencode(datatype, value));
    }

    @SuppressWarnings("unchecked")
    private static <T> List<BACnetValue> reencode(Datatype<T> listType, BACnetValue value)
            throws BACnetProtocolException {
        Object decoded = listType.decode(value);
        if (!(decoded instanceof List<?> list)) {
            throw new BACnetProtocolException("not a list datatype");
        }
        List<BACnetValue> out = new ArrayList<>(list.size());
        for (Object element : list) {
            out.add(listType.encode((T) List.of(element)));
        }
        return out;
    }

    private static BACnetValue flatten(List<BACnetValue> elements) {
        List<BACnetValue> out = new ArrayList<>();
        for (BACnetValue element : elements) {
            if (element instanceof BACnetValue.ValueList l) {
                out.addAll(l.values());
            } else {
                out.add(element);
            }
        }
        return new BACnetValue.ValueList(out);
    }

    private static Answer failed(Apdu.ConfirmedRequest c, BACnetError error, long element) {
        return Answer.of(new Apdu.Error(c.invokeId(), c.serviceChoice(),
                ObjectManagementCodec.encodeCreateObjectError(error, element)));
    }
}
