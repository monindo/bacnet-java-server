package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.apdu.ObjectManagementCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.server.RemoteObjectManagement;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * CreateObject and DeleteObject (request workers).
 */
final class ObjectManagementHandler extends ServiceHandler {

    ObjectManagementHandler(ServerContext context) {
        super(context);
    }


    /** CreateObject. */
    Answer create(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        return createObject(source, c, ObjectManagementCodec.decodeCreateObject(c.parameters(), decodeLimits));
    }

    /** DeleteObject. */
    Answer delete(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        return deleteObject(source, c, ObjectManagementCodec.decodeDeleteObject(c.parameters(), decodeLimits));
    }

    /** CreateObject: policy, then the object model; every error is a CreateObject-Error. */
    private Answer createObject(BACnetAddress source, Apdu.ConfirmedRequest c,
                                ObjectManagementCodec.CreateObjectRequest req) {
        int invokeId = c.invokeId();
        int service = ServiceChoice.CREATE_OBJECT;
        ObjectType type = req.type() != null ? req.type() : req.object().type();
        List<PropertyValue> values = new ArrayList<>(req.initialValues().size());
        for (ObjectManagementCodec.InitialValue v : req.initialValues()) {
            Priority priority = v.priority() >= 1 && v.priority() <= 16 ? Priority.of((int) v.priority()) : null;
            values.add(new PropertyValue(v.reference(), v.value(), priority));
        }
        RemoteObjectManagement.Create request = new RemoteObjectManagement.Create(Instant.now(), source, type,
                req.object(), values, requester(source));
        String what = "create-object " + (req.object() != null ? req.object() : type.name());
        String refused = refusal(request);
        if (refused != null) {
            stats.objectManagementDenied.increment();
            diagnostics.emit(Kind.OBJECT_MANAGEMENT_DENIED, source, what + ": " + refused);
            return Answer.of(new Apdu.Error(invokeId, service,
                    ObjectManagementCodec.encodeCreateObjectError(SERVICE_REQUEST_DENIED, 0)));
        }
        if (persistence != null) {
            return persistence.execute(source, c, () -> createError(invokeId, DEVICE_BUSY, 0), tx -> {
                ObjectIdentifier created;
                try {
                    created = tx.create(type, req.object(), req.initialValues());
                } catch (ObjectDatabase.CreateRefused e) {
                    return (committed, late) -> createError(invokeId, e.error(), e.element());
                }
                return (committed, late) -> committed ? created(invokeId, request, values, what, created)
                        : createError(invokeId, STORE_FAILED, 0);
            });
        }
        ObjectIdentifier created;
        try {
            created = database.creation().create(type, req.object(), req.initialValues());
        } catch (ObjectDatabase.CreateRefused e) {
            return createError(invokeId, e.error(), e.element());
        }
        return created(invokeId, request, values, what, created);
    }

    /** Why the object-management policy refuses {@code request}, or {@code null}. */
    private String refusal(RemoteObjectManagement request) {
        ObjectManagementPolicy policy = config.access().objectManagementPolicy();
        return refusal(policy::permits, request, "object-management policy",
                policy == ObjectManagementPolicy.denyAll(), request.peer(), request.requester() != null);
    }

    private static Answer createError(int invokeId, BACnetError error, long element) {
        return Answer.of(new Apdu.Error(invokeId, ServiceChoice.CREATE_OBJECT,
                ObjectManagementCodec.encodeCreateObjectError(error, element)));
    }

    private Answer created(int invokeId, RemoteObjectManagement.Create request, List<PropertyValue> values,
                           String what, ObjectIdentifier created) {
        BACnetAddress source = request.peer();
        stats.objectManagementAccepted.increment();
        diagnostics.emit(Kind.OBJECT_MANAGEMENT_ACCEPTED, source, what + " -> " + created);
        Consumer<RemoteObjectManagement> listener = config.access().objectManagementListener();
        if (listener != null) {
            RemoteObjectManagement.Create done = new RemoteObjectManagement.Create(request.time(), source,
                    request.type(), created, values, request.requester());
            callback(() -> listener.accept(done));
        }
        return new Answer(null, ObjectManagementCodec.encodeCreateObjectAck(created), null);
    }

    /**
     * DeleteObject: the Device object is refused first, whatever the policy says; then the
     * policy, then the object model. The deleted object's COV subscriptions end with it.
     */
    private Answer deleteObject(BACnetAddress source, Apdu.ConfirmedRequest c, ObjectIdentifier object) {
        int invokeId = c.invokeId();
        int service = ServiceChoice.DELETE_OBJECT;
        if (database.isProtected(object)) { // the Device object, the Network Port and its files
            return error(invokeId, service, new BACnetError(ErrorClass.OBJECT,
                    ErrorCode.OBJECT_DELETION_NOT_PERMITTED));
        }
        RemoteObjectManagement.Delete request = new RemoteObjectManagement.Delete(Instant.now(), source, object,
                requester(source));
        String what = "delete-object " + object;
        String refused = refusal(request);
        if (refused != null) {
            stats.objectManagementDenied.increment();
            diagnostics.emit(Kind.OBJECT_MANAGEMENT_DENIED, source, what + ": " + refused);
            return error(invokeId, service, SERVICE_REQUEST_DENIED);
        }
        BACnetError unknown = new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT);
        if (persistence != null) {
            return persistence.execute(source, c, () -> error(invokeId, service, DEVICE_BUSY), tx -> {
                if (!tx.delete(object)) {
                    return (committed, late) -> error(invokeId, service, unknown);
                }
                return (committed, late) -> committed ? deleted(invokeId, request, what)
                        : error(invokeId, service, STORE_FAILED);
            });
        }
        if (!database.remove(object)) {
            return error(invokeId, service, unknown);
        }
        return deleted(invokeId, request, what);
    }

    private Answer deleted(int invokeId, RemoteObjectManagement.Delete request, String what) {
        BACnetAddress source = request.peer();
        stats.objectManagementAccepted.increment();
        diagnostics.emit(Kind.OBJECT_MANAGEMENT_ACCEPTED, source, what);
        Consumer<RemoteObjectManagement> listener = config.access().objectManagementListener();
        if (listener != null) {
            callback(() -> listener.accept(request));
        }
        return Answer.of(new Apdu.SimpleAck(invokeId, ServiceChoice.DELETE_OBJECT));
    }
}
