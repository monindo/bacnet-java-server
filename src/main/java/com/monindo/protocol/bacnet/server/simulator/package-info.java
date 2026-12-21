/**
 * The device simulator: a program that publishes one device of an EDE set, or every device of the set behind a
 * gateway, on BACnet/IP. The module does not export this package; it is not part of the API. Run
 * {@link com.monindo.protocol.bacnet.server.simulator.Simulator} with the bacnet-common and bacnet-server jars on the
 * module path.
 *
 * <p>The simulator changes no default of the library: writes are refused unless the operator lists the requesters,
 * and every other change from the network is refused. BACnet/IP has no authentication: run it on a test network.
 */
package com.monindo.protocol.bacnet.server.simulator;
