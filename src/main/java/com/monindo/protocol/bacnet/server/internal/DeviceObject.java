package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.DeviceIdentity;
import com.monindo.protocol.bacnet.node.internal.DeviceModel;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The Device object of the server: the properties of {@link DeviceModel} with the object list, services and object types
 * of the database. Only the properties of the time master are writable from the network. Accessed under the {@link ObjectDatabase} lock.
 */
final class DeviceObject implements ServedObject {

    static final int MAX_APDU = DeviceModel.MAX_APDU;

    /** What the server announces: it receives segments unless reception is turned off, and sends them likewise. */
    static int segmentation(ServerLimits limits) {
        boolean receives = limits.maxSegmentedRequests() > 0;
        boolean sends = limits.maxSegmentedResponses() > 0;
        if (receives) {
            return sends ? DeviceModel.SEGMENTED_BOTH : DeviceModel.SEGMENTED_RECEIVE;
        }
        return DeviceModel.SEGMENTED_TRANSMIT;
    }

    /**
     * BACnetServicesSupported bit positions of the services the server executes
     * (BACnetServicesSupported). Services it only initiates (I-Am, I-Have, COV
     * notifications) are not claimed.
     */
    static final int[] SERVICES_EXECUTED = {
        0,  // acknowledge-alarm (applied when the AlarmAcknowledgementPolicy permits it)
        3,  // get-alarm-summary
        4,  // get-enrollment-summary
        5,  // subscribe-cov
        6,  // atomic-read-file
        7,  // atomic-write-file (executed when the FileWritePolicy permits it)
        10, // create-object (executed when the ObjectManagementPolicy permits it)
        11, // delete-object (executed when the ObjectManagementPolicy permits it)
        12, // read-property
        14, // read-property-multiple
        15, // write-property
        16, // write-property-multiple
        17, // device-communication-control (answered: executed when the DeviceControlPolicy permits it)
        20, // reinitialize-device (answered: handed to the application when permitted)
        33, // who-has
        34, // who-is
        35, // read-range
        38, // subscribe-cov-property
        39, // get-event-information
        8, // add-list-element (answered: executed when the ListElementPolicy permits it)
        9, // remove-list-element
        41, // subscribe-cov-property-multiple
    };
    /** Bit positions of TimeSynchronization and UTCTimeSynchronization: claimed only with a listener installed. */
    static final int[] SERVICES_TIME_SYNC = {
        32, // time-synchronization
        36, // utc-time-synchronization
    };
    /** Claimed only with an Event Log or a Notification Forwarder that takes the notifications of other devices. */
    static final int[] SERVICES_EVENTS = {
        2,  // confirmed-event-notification
        29, // unconfirmed-event-notification
    };
    /** The local time of the device and its relation to UTC. */
    private static final List<PropertyIdentifier> TIME = List.of(PropertyIdentifier.LOCAL_DATE,
            PropertyIdentifier.LOCAL_TIME, PropertyIdentifier.UTC_OFFSET, PropertyIdentifier.DAYLIGHT_SAVINGS_STATUS);

    private final DeviceModel model;
    private final AddedProperties added;
    /** {@code null} when the server is not a time master. */
    private TimeMasterSettings timeMaster;
    private final ServerConfig config;
    private final Supplier<LocalDateTime> clock;
    private long databaseRevision;

    /**
     * @param takesEvents whether an object of the server takes the event notifications of other devices
     * @param rules       which recipients the time master takes; read when it is needed
     */
    DeviceObject(ServerConfig config, Supplier<List<ObjectIdentifier>> objectList, BooleanSupplier takesEvents,
                 Supplier<LocalDateTime> clock, Supplier<RecipientRules> rules) {
        this.config = config;
        this.clock = clock;
        DeviceIdentity identity = config.identity();
        this.added = new AddedProperties(config.deviceProperties());
        this.timeMaster = config.timeMaster().map(t -> new TimeMasterSettings(t, rules,
                config.limits().maxRecipientsPerClass())).orElse(null);
        DefaultBACnetNode node = (DefaultBACnetNode) config.node();
        this.model = new DeviceModel(new DeviceModel.Settings(identity, segmentation(config.limits()),
                config.limits().maxSegmentedRequests() > 0 ? config.limits().maxSegmentsPerRequest() : 0,
                config.timers().segmentTimeout(),
                config.timers().apduTimeout(), config.timers().retries(),
                config.sc().secureConnect() == null ? null : config.sc().secureConnect().deviceUuid()),
                objectList,
                () -> servicesSupported(config.access().timeSyncListener() != null, node != null && node.hasClient(),
                        takesEvents.getAsBoolean(), config.handlers().services()),
                () -> objectTypesSupported(config.sc().networkPort() != null),
                () -> databaseRevision);
    }

    private DeviceObject(DeviceObject o) {
        this.model = o.model;
        this.added = o.added.copy();
        this.timeMaster = o.timeMaster == null ? null : o.timeMaster.copy();
        this.config = o.config;
        this.clock = o.clock;
        this.databaseRevision = o.databaseRevision;
    }

    @Override
    public ServedObject copy() {
        return new DeviceObject(this);
    }

    /** The settings of the time master, or {@code null}. */
    TimeMasterSettings timeMaster() {
        return timeMaster;
    }

    /** Whether the server has {@code p} as a property of the time master: the only ones that a write changes. */
    boolean isWritable(PropertyIdentifier p) {
        return timeMaster != null && TimeMasterSettings.PROPERTIES.contains(p);
    }

    /** Takes the settings that were loaded into a copy. */
    void restore(DeviceObject loaded) {
        timeMaster = loaded.timeMaster;
    }

    @Override
    public ObjectIdentifier identifier() {
        return model.identifier();
    }

    @Override
    public String name() {
        return model.name();
    }

    @Override
    public List<PropertyIdentifier> properties() {
        List<PropertyIdentifier> own = new ArrayList<>(model.properties());
        own.addAll(TIME);
        if (timeMaster != null) {
            own.addAll(TimeMasterSettings.PROPERTIES);
        }
        return added.after(own);
    }

    @Override
    public AddedProperties added() {
        return added;
    }

    @Override
    public boolean isOptional(PropertyIdentifier property) {
        return added.contains(property) || TIME.contains(property) || isWritable(property)
                || DeviceModel.isOptional(property);
    }

    @Override
    public boolean isArray(PropertyIdentifier property) {
        return added.isArray(property) || DeviceModel.isArray(property);
    }

    long databaseRevision() {
        return databaseRevision;
    }

    /** The stored revision, at start. */
    void restoreDatabaseRevision(long revision) {
        databaseRevision = revision & 0xFFFF_FFFFL;
    }

    void incrementDatabaseRevision() {
        databaseRevision = (databaseRevision + 1) & 0xFFFF_FFFFL;
    }

    /** {@code client}: a client shares the node, so the device also processes what a client processes. */
    static BACnetValue.BitString servicesSupported(boolean timeSync, boolean client, boolean events, int... handled) {
        return DeviceModel.services(client, SERVICES_EXECUTED, handled, timeSync ? SERVICES_TIME_SYNC : new int[0],
                events ? SERVICES_EVENTS : new int[0]);
    }

    static BACnetValue.BitString objectTypesSupported() {
        return objectTypesSupported(false);
    }

    /** {@code networkPort}: the device serves a Network Port object (a BACnet/SC node). */
    static BACnetValue.BitString objectTypesSupported(boolean networkPort) {
        long max = 0;
        for (ObjectType t : ObjectType.known()) {
            max = Math.max(max, t.value());
        }
        boolean[] bits = new boolean[(int) max + 1];
        bits[(int) ObjectType.DEVICE.value()] = true;
        if (networkPort) {
            bits[(int) ObjectType.NETWORK_PORT.value()] = true;
        }
        for (ObjectType t : LocalObject.SUPPORTED_TYPES) {
            bits[(int) t.value()] = true;
        }
        return new BACnetValue.BitString(bits);
    }

    @Override
    public BACnetValue read(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.PROPERTY_LIST)) {
            return ServedObject.propertyList(properties()); // the model knows its own properties only
        }
        if (isWritable(p)) {
            return timeMaster.read(p);
        }
        return added.contains(p) ? added.value(p) : TIME.contains(p) ? time(p) : model.read(p);
    }

    /** The clock that the schedules and the logs follow, as a client sees it. */
    private BACnetValue time(PropertyIdentifier p) {
        if (p.equals(PropertyIdentifier.LOCAL_DATE)) {
            return ServerValues.date(clock.get());
        } else if (p.equals(PropertyIdentifier.LOCAL_TIME)) {
            return ServerValues.time(clock.get());
        }
        Instant now = config.clock().instant();
        ZoneRules rules = config.clock().getZone().getRules();
        return p.equals(PropertyIdentifier.UTC_OFFSET)
                // in minutes, positive to the west of UTC, without the daylight saving time
                ? new BACnetValue.Signed(-rules.getStandardOffset(now).getTotalSeconds() / 60)
                : new BACnetValue.Bool(rules.isDaylightSavings(now));
    }
}
