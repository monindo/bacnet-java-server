package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetProtocolException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.PortPermission;
import com.monindo.protocol.bacnet.type.ProcessIdSelection;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * A Notification Forwarder object: it sends the event notifications that reach the server to recipients of its own,
 * the permanent ones of Recipient_List and those of Subscribed_Recipients. Accessed under the {@link ObjectDatabase}
 * lock.
 */
final class NotificationForwarderObject implements ServedObject {

    /** As the port of a notification: the server itself made it. */
    static final int NO_PORT = -1;
    private static final Datatype<List<PortPermission>> PORTS = Datatypes.listOf(PortPermission.TYPE);

    final LocalObject spec;
    private final AddedProperties added;
    private final List<PropertyIdentifier> properties;
    private final RecipientList recipients;
    private final SubscribedRecipients subscribers;
    private List<PortPermission> ports;
    private ProcessIdSelection processFilter;
    private boolean outOfService;

    /**
     * @param ports the identifiers of the ports of the server: 0 when it is not a router
     * @throws IllegalArgumentException when a recipient of {@code spec} is refused, or there are too many
     */
    NotificationForwarderObject(LocalObject spec, RecipientRules rules, int maxRecipients, List<Integer> ports,
                                LongSupplier nanos) {
        this.spec = spec;
        this.added = new AddedProperties(spec.addedProperties());
        this.recipients = new RecipientList(spec.recipients(), rules, maxRecipients, true);
        this.subscribers = new SubscribedRecipients(rules, maxRecipients, nanos);
        this.ports = ports.stream().map(p -> new PortPermission(p, true)).toList();
        this.processFilter = spec.processIdentifierFilter().isPresent()
                ? new ProcessIdSelection.OfProcessIdentifier(spec.processIdentifierFilter().getAsLong())
                : new ProcessIdSelection.OfNullValue();
        List<PropertyIdentifier> p = new ArrayList<>(List.of(PropertyIdentifier.OBJECT_IDENTIFIER,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.OBJECT_TYPE, PropertyIdentifier.PROPERTY_LIST,
                PropertyIdentifier.STATUS_FLAGS, PropertyIdentifier.RELIABILITY, PropertyIdentifier.OUT_OF_SERVICE,
                PropertyIdentifier.RECIPIENT_LIST, PropertyIdentifier.SUBSCRIBED_RECIPIENTS,
                PropertyIdentifier.PROCESS_IDENTIFIER_FILTER, PropertyIdentifier.PORT_FILTER,
                PropertyIdentifier.LOCAL_FORWARDING_ONLY));
        if (spec.description().isPresent()) {
            p.add(PropertyIdentifier.DESCRIPTION);
        }
        this.properties = added.after(p);
    }

    private NotificationForwarderObject(NotificationForwarderObject o) {
        this.spec = o.spec;
        this.added = o.added.copy();
        this.properties = o.properties;
        this.recipients = new RecipientList(o.recipients);
        this.subscribers = new SubscribedRecipients(o.subscribers);
        this.ports = o.ports;
        this.processFilter = o.processFilter;
        this.outOfService = o.outOfService;
    }

    @Override
    public ServedObject copy() {
        return new NotificationForwarderObject(this);
    }

    /** Whether the object also passes on what other devices send. */
    boolean takesRemote() {
        return !spec.localEventsOnly();
    }

    SubscribedRecipients subscribers() {
        return subscribers;
    }

    boolean outOfService() {
        return outOfService;
    }

    void setOutOfService(boolean value) {
        outOfService = value;
    }

    /**
     * Where {@code m} goes from here.
     *
     * @param process the process identifier that the notification has
     * @param port    the port that received it, or {@link #NO_PORT}
     * @param local   whether this server is the initiating device
     */
    List<Target> targets(EventMessage m, long process, int port, boolean local, LocalDateTime now) {
        if (outOfService || !local && spec.localEventsOnly() || !accepts(process)
                || port != NO_PORT && ports.stream().noneMatch(p -> p.portId() == port && p.enabled())) {
            return List.of();
        }
        List<Target> out = new ArrayList<>();
        for (Destination d : recipients.wanting(EventStateMachine.transition(m.toState()), now)) {
            out.add(Target.of(d));
        }
        out.addAll(subscribers.targets());
        return out;
    }

    private boolean accepts(long process) {
        return !(processFilter instanceof ProcessIdSelection.OfProcessIdentifier p) || p.value() == 0
                || p.value() == process;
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
        return added.contains(p) || p.equals(PropertyIdentifier.DESCRIPTION)
                || p.equals(PropertyIdentifier.PORT_FILTER);
    }

    @Override
    public boolean isArray(PropertyIdentifier p) {
        return added.isArray(p) || p.equals(PropertyIdentifier.PROPERTY_LIST)
                || p.equals(PropertyIdentifier.PORT_FILTER);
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
        } else if (p.equals(PropertyIdentifier.STATUS_FLAGS)) {
            return new BACnetValue.BitString(false, false, false, outOfService);
        } else if (p.equals(PropertyIdentifier.RELIABILITY)) {
            return new BACnetValue.Enumerated(0);
        } else if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            return new BACnetValue.Bool(outOfService);
        } else if (p.equals(PropertyIdentifier.RECIPIENT_LIST)) {
            return recipients.read();
        } else if (p.equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS)) {
            return subscribers.read();
        } else if (p.equals(PropertyIdentifier.PROCESS_IDENTIFIER_FILTER)) {
            return ProcessIdSelection.TYPE.encode(processFilter);
        } else if (p.equals(PropertyIdentifier.PORT_FILTER)) {
            return new BACnetValue.ValueList(ports.stream().map(PortPermission.TYPE::encode).toList());
        } else if (p.equals(PropertyIdentifier.LOCAL_FORWARDING_ONLY)) {
            return new BACnetValue.Bool(spec.localEventsOnly());
        }
        throw new IllegalStateException("property not in the model: " + p);
    }

    /** The properties that a permitted write changes. */
    static boolean isWritable(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.OUT_OF_SERVICE) || p.equals(PropertyIdentifier.RECIPIENT_LIST)
                || p.equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS)
                || p.equals(PropertyIdentifier.PROCESS_IDENTIFIER_FILTER) || p.equals(PropertyIdentifier.PORT_FILTER);
    }

    /**
     * Writes one of the properties of {@link #isWritable}.
     *
     * @throws PropertyException the datatype, the range or the index is wrong, or a recipient is refused
     */
    void write(PropertyReference ref, BACnetValue value) throws PropertyException {
        PropertyIdentifier p = ref.property();
        if (!isWritable(p)) {
            throw PropertyException.writeAccessDenied();
        }
        if (p.equals(PropertyIdentifier.PORT_FILTER)) {
            writePorts(ref, value);
            return;
        }
        if (ref.arrayIndex().isPresent()) {
            throw PropertyException.notAnArray();
        }
        if (p.equals(PropertyIdentifier.OUT_OF_SERVICE)) {
            outOfService = ServerValues.bool(value);
        } else if (p.equals(PropertyIdentifier.RECIPIENT_LIST)) {
            recipients.write(value);
        } else if (p.equals(PropertyIdentifier.SUBSCRIBED_RECIPIENTS)) {
            subscribers.write(value);
        } else {
            processFilter = filter(value);
        }
    }

    private static ProcessIdSelection filter(BACnetValue value) throws PropertyException {
        ProcessIdSelection selection;
        try {
            selection = ProcessIdSelection.TYPE.decode(value);
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        return switch (selection) {
            case ProcessIdSelection.OfProcessIdentifier p when p.value() < 0 || p.value() > 0xFFFF_FFFFL ->
                    throw PropertyException.valueOutOfRange();
            case ProcessIdSelection.Unknown u -> throw PropertyException.invalidDatatype();
            default -> selection;
        };
    }

    /** The permissions change; the size of the array and the port identifiers do not. */
    private void writePorts(PropertyReference ref, BACnetValue value) throws PropertyException {
        List<PortPermission> next = new ArrayList<>(ports);
        List<PortPermission> given;
        try {
            given = PORTS.decode(value);
        } catch (BACnetProtocolException e) {
            throw PropertyException.invalidDatatype();
        }
        int first = 0;
        if (ref.arrayIndex().isPresent()) {
            long index = ref.arrayIndex().getAsLong();
            if (index == 0) {
                throw PropertyException.writeAccessDenied();
            }
            if (index < 1 || index > ports.size()) {
                throw PropertyException.invalidArrayIndex();
            }
            first = (int) index - 1;
        }
        if (given.size() != (ref.arrayIndex().isPresent() ? 1 : ports.size())) {
            throw PropertyException.valueOutOfRange();
        }
        for (int i = 0; i < given.size(); i++) {
            if (given.get(i).portId() != ports.get(first + i).portId()) {
                throw PropertyException.valueOutOfRange();
            }
            next.set(first + i, given.get(i));
        }
        ports = List.copyOf(next);
    }
}
