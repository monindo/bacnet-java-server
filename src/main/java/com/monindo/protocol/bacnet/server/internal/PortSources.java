package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScPeerStatus;
import java.net.InetSocketAddress;
import java.util.List;

/**
 * The live state behind the Network Port: snapshots that never block, because they are read under the object
 * database lock and the connection threads never take that lock.
 */
interface PortSources {

    /** The node's VMAC: the live one, 6 octets (zeros before the node exists). */
    byte[] vmac();

    /** SC_Hub_Connector_State: 0 no hub connection, 1 connected to the primary, 2 to the failover. */
    int hubConnectorState();

    ScConnectionStatus primaryHub();

    /** {@code null} when no failover hub is configured. */
    ScConnectionStatus failoverHub();

    List<ScPeerStatus> hubFunctionConnections();

    List<ScPeerStatus> directConnections();

    /** The failed requests of the hub function and of the direct-connection acceptor, newest first, bounded. */
    List<ScFailedRequest> failedRequests();

    /** The bound address of the hub function, {@code null} when it does not run. */
    InetSocketAddress hubAddress();

    /** The bound address of the direct-connection listener, {@code null} when it does not run. */
    InetSocketAddress directAddress();

    /** Before the node exists: nothing connected, nothing listed. */
    PortSources NONE = new PortSources() {
        @Override
        public byte[] vmac() {
            return new byte[6];
        }

        @Override
        public int hubConnectorState() {
            return 0;
        }

        @Override
        public ScConnectionStatus primaryHub() {
            return ScConnectionStatus.initial();
        }

        @Override
        public ScConnectionStatus failoverHub() {
            return null;
        }

        @Override
        public List<ScPeerStatus> hubFunctionConnections() {
            return List.of();
        }

        @Override
        public List<ScPeerStatus> directConnections() {
            return List.of();
        }

        @Override
        public List<ScFailedRequest> failedRequests() {
            return List.of();
        }

        @Override
        public InetSocketAddress hubAddress() {
            return null;
        }

        @Override
        public InetSocketAddress directAddress() {
            return null;
        }
    };
}
