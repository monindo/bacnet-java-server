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
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.WriteHandler;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticListener;
import com.monindo.protocol.bacnet.node.BACnetNode;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Validated server configuration, built by {@code BACnetServer.Builder}. Nullable fields: {@code description},
 * {@code location}, {@code bindAddress} (every interface), {@code broadcastAddress} (derived), {@code writeHandler}, {@code writeListener},
 * {@code peerFilter}, executors, thread factory and listener (library defaults), {@code reinitializeHandler},
 * {@code timeSyncListener}, {@code stateStore} (no persistence), {@code secureConnect} (BACnet/SC node, BACnet/IP when absent) and {@code hub} (hub function,
 * needs {@code secureConnect}), {@code node} (the server builds its own; when present, the socket, identity, timer and
 * executor fields come from it), {@code networkPort} (the Network Port of the node, required with {@code secureConnect}), and the object-management, file-write and alarm-acknowledgement listeners. The device-control password is not part of it: it is given to the server separately and
 * held as characters. Addresses are kept as IP literals
 * ({@link InetAddress#getHostAddress()}) because {@code InetAddress} is not a final class.
 */
public record ServerConfig(int deviceInstance, String deviceName, int vendorId, String vendorName, String modelName,
                           String firmwareRevision, String applicationSoftwareVersion, String description,
                           String location, String bindAddress, int port, String broadcastAddress,
                           int broadcastPort, Duration apduTimeout, int retries, Duration segmentTimeout,
                           WritePolicy writePolicy, WriteHandler writeHandler,
                           Consumer<RemoteWrite> writeListener,
                           Predicate<InetSocketAddress> peerFilter, BACnetServer.IAmReply iAmReply,
                           boolean announceOnStart, ServerLimits limits, Executor callbackExecutor,
                           ScheduledExecutorService scheduler, ThreadFactory threadFactory,
                           DiagnosticListener diagnosticListener, DeviceControlPolicy deviceControlPolicy,
                           Consumer<RemoteDeviceControl.Reinitialize> reinitializeHandler,
                           Consumer<TimeSynchronization> timeSyncListener,
                           ObjectManagementPolicy objectManagementPolicy,
                           Consumer<RemoteObjectManagement> objectManagementListener,
                           FileWritePolicy fileWritePolicy, Consumer<RemoteFileWrite> fileWriteListener,
                           AlarmAcknowledgementPolicy alarmAcknowledgementPolicy,
                           Consumer<RemoteAlarmAcknowledgement> alarmAcknowledgementListener,
                           SecureConnect secureConnect, ScHub hub, ScDirectAccept directAccept,
                           ScNetworkPort networkPort, BACnetNode node,
                           java.util.List<com.monindo.protocol.bacnet.server.LocalObject.Property> deviceProperties,
                           ServiceHandlers handlers, java.util.Optional<StateStore> stateStore,
                           boolean reexecuteSegmentedReads, boolean anomalyReports) {

    public ServerConfig {
        deviceProperties = java.util.List.copyOf(deviceProperties);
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
