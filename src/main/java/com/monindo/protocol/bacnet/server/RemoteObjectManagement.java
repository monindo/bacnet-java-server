package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyValue;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * An object-management request received by a {@link BACnetServer} from the network: CreateObject or DeleteObject.
 * Given to the {@link ObjectManagementPolicy} before it is executed, and to the object-management listener once it
 * was.
 */
public sealed interface RemoteObjectManagement permits RemoteObjectManagement.Create,
        RemoteObjectManagement.Delete {

    /** When the request was received. */
    Instant time();

    /** The source address of the request (not authenticated on BACnet/IP: it can be forged). */
    BACnetAddress peer();

    /**
     * CreateObject.
     *
     * @param time          when the request was received
     * @param peer          the source address
     * @param type          the type of the object to create
     * @param object        the identifier the request names, or {@code null} when it lets the server pick the
     *                      instance; in what the listener receives, always the object created
     * @param initialValues the initial values, in request order; a priority outside 1..16 is given as none (the
     *                      request is then refused by the object model)
     */
    record Create(Instant time, BACnetAddress peer, ObjectType type, ObjectIdentifier object,
                  List<PropertyValue> initialValues) implements RemoteObjectManagement {

        public Create {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(type, "type");
            if (object != null && !object.type().equals(type)) {
                throw new IllegalArgumentException("object identifier of another type");
            }
            initialValues = List.copyOf(initialValues);
        }

        public Optional<ObjectIdentifier> optionalObject() {
            return Optional.ofNullable(object);
        }
    }

    /**
     * DeleteObject.
     *
     * @param time   when the request was received
     * @param peer   the source address
     * @param object the object to delete
     */
    record Delete(Instant time, BACnetAddress peer, ObjectIdentifier object) implements RemoteObjectManagement {

        public Delete {
            Objects.requireNonNull(time, "time");
            Objects.requireNonNull(peer, "peer");
            Objects.requireNonNull(object, "object");
        }
    }
}
