/**
 * BACnet/IP server. Only the server API package is exported; the common module's API comes
 * with it.
 */
module com.monindo.protocol.bacnet.server {
    requires transitive com.monindo.protocol.bacnet.common;

    exports com.monindo.protocol.bacnet.server;
}
