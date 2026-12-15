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
import java.util.List;
import java.util.function.Supplier;

/**
 * The Device object of the server: the properties of {@link DeviceModel} with the object list, services and object types
 * of the database. Nothing in it is writable from the network. Accessed under the {@link ObjectDatabase} lock.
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
    private final DeviceModel model;
    private final AddedProperties added;
    private long databaseRevision;

    DeviceObject(ServerConfig config, Supplier<List<ObjectIdentifier>> objectList) {
        DeviceIdentity identity = new DeviceIdentity(config.deviceInstance(), config.deviceName(), config.vendorId(),
                config.vendorName(), config.modelName(), config.firmwareRevision(),
                config.applicationSoftwareVersion(), config.description(), config.location());
        this.added = new AddedProperties(config.deviceProperties());
        DefaultBACnetNode node = (DefaultBACnetNode) config.node();
        this.model = new DeviceModel(new DeviceModel.Settings(identity, segmentation(config.limits()),
                config.limits().maxSegmentedRequests() > 0 ? config.limits().maxSegmentsPerRequest() : 0,
                config.segmentTimeout(),
                config.apduTimeout(), config.retries(),
                config.secureConnect() == null ? null : config.secureConnect().deviceUuid()),
                objectList,
                () -> servicesSupported(config.timeSyncListener() != null, node != null && node.hasClient(),
                        config.handlers().services()),
                () -> objectTypesSupported(config.networkPort() != null),
                () -> databaseRevision);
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
        return added.after(model.properties());
    }

    @Override
    public AddedProperties added() {
        return added;
    }

    @Override
    public boolean isOptional(PropertyIdentifier property) {
        return added.contains(property) || DeviceModel.isOptional(property);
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
    static BACnetValue.BitString servicesSupported(boolean timeSync, boolean client, int... handled) {
        return timeSync ? DeviceModel.services(client, SERVICES_EXECUTED, handled, SERVICES_TIME_SYNC)
                : DeviceModel.services(client, SERVICES_EXECUTED, handled);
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
        return added.contains(p) ? added.value(p) : model.read(p);
    }
}
