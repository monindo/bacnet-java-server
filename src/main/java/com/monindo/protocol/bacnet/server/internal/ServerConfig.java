package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy;
import com.monindo.protocol.bacnet.server.ScDirectAccept;
import com.monindo.protocol.bacnet.server.ScHub;
import com.monindo.protocol.bacnet.server.ScNetworkPort;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.server.RemoteAlarmAcknowledgement;
import com.monindo.protocol.bacnet.server.RemoteFileWrite;
import com.monindo.protocol.bacnet.server.RemoteObjectManagement;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.TimeMaster;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ScheduledWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.WriteHandler;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.internal.DeviceIdentity;
import com.monindo.protocol.bacnet.node.internal.NodeSettings;
import com.monindo.protocol.bacnet.server.LocalObject;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Validated server configuration, built by {@code BACnetServer.Builder}. Related settings are grouped in records.
 * Nullable: {@code reinitializeHandler} and {@code timeSyncListener} (see {@link Access}), {@code peerFilter},
 * {@code node} (the server builds its own; when present, the socket, identity, timer and executor settings come from
 * it). The device-control password is not part of it: it is given to the server separately and held as characters.
 * Addresses are kept as IP literals ({@link InetAddress#getHostAddress()}) because {@code InetAddress} is not a final
 * class.
 */
public record ServerConfig(DeviceIdentity identity, NodeSettings.Network network, NodeSettings.Timers timers,
                           NodeSettings.Execution execution, Access access,
                           BacnetSc sc, Predicate<InetSocketAddress> peerFilter, BACnetServer.IAmReply iAmReply,
                           boolean announceOnStart, ServerLimits limits, BACnetNode node,
                           List<LocalObject.Property> deviceProperties, ServiceHandlers handlers,
                           Optional<StateStore> stateStore, boolean reexecuteSegmentedReads,
                           boolean allowBroadcastRecipients, boolean allowRemoteScheduleTargets,
                           boolean allowRemoteLogMembers, Clock clock, Optional<TimeMaster> timeMaster) {

    public ServerConfig {
        deviceProperties = List.copyOf(deviceProperties);
    }

    /** What a requester may change, and who is told. Nullable: the handlers and the listeners. */
    public record Access(WritePolicy writePolicy, WriteHandler writeHandler, Consumer<RemoteWrite> writeListener,
                         DeviceControlPolicy deviceControlPolicy,
                         Consumer<RemoteDeviceControl.Reinitialize> reinitializeHandler,
                         Consumer<TimeSynchronization> timeSyncListener,
                         ObjectManagementPolicy objectManagementPolicy,
                         Consumer<RemoteObjectManagement> objectManagementListener, FileWritePolicy fileWritePolicy,
                         Consumer<RemoteFileWrite> fileWriteListener,
                         AlarmAcknowledgementPolicy alarmAcknowledgementPolicy,
                         Consumer<RemoteAlarmAcknowledgement> alarmAcknowledgementListener,
                         Consumer<ScheduledWrite> scheduledWriteListener) {
    }

    /**
     * BACnet/SC. {@code secureConnect} absent: a BACnet/IP server. {@code hub} (hub function) and
     * {@code directAccept} need it, and are optional. {@code networkPort} is the Network Port of the node, required
     * with {@code secureConnect}.
     */
    public record BacnetSc(SecureConnect secureConnect, ScHub hub, ScDirectAccept directAccept,
                           ScNetworkPort networkPort) {
    }

    /** The address of an IP literal kept in this configuration, {@code null} for {@code null}. No name lookup. */
    public static InetAddress address(String literal) {
        if (literal == null) {
            return null;
        }
        // Only an IPv4 or IPv6 literal reaches getByName, so it parses the text and never looks up a name.
        if (!literal.contains(":") && !literal.matches("[0-9.]+")) {
            throw new IllegalArgumentException("not an IP literal: " + literal);
        }
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("not an IP literal: " + literal, e);
        }
    }
}
