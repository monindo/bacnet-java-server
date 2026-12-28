package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.node.internal.Reach;

/**
 * How a notification came in. A forwarder needs it to make no loop.
 *
 * @param reach   to whom the sender sent it
 * @param network the network of the port that received it: 0 for the server's own network, else the number of the
 *                virtual network of a gateway
 */
record Reception(Reach reach, int network) {
}
