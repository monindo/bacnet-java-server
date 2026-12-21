/**
 * A BACnet server: it serves a Device object and the objects of the application, on BACnet/IP, BACnet/IPv6 and
 * BACnet/SC.
 *
 * {@snippet id=quick-start :
 * BACnetServer server = BACnetServer.builder()
 *         .bindAddress(InetAddress.getByName("192.0.2.30"))   // the interface on the BACnet network
 *         .device(260001, "Boiler room")
 *         .vendor(999, "Example vendor")                      // your Vendor_Identifier
 *         .build();
 * ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
 * server.addObject(LocalObject.analogInput(1, "Supply temperature").units(62).build());   // 62: degrees Celsius
 * server.start();
 *
 * server.updatePresentValue(supply, new BACnetValue.Real(21.5f));   // each time the process changes
 * }
 *
 * <p>Start with {@link com.monindo.protocol.bacnet.server.BACnetServer}. The module requires the module
 * {@code com.monindo.protocol.bacnet.common} transitively: it gives the identifiers, the values, the failures and the
 * node that a server shares with a client.
 *
 * <p>The module also holds a device simulator, a program that is not part of the API. It publishes the devices of an
 * EDE file set without code. Run it with the main class
 * {@code com.monindo.protocol.bacnet.server.simulator.Simulator}; {@code --help} lists its options.
 *
 * <h2>Rules for all types</h2>
 * <ul>
 *   <li>The server refuses each request from the network that changes something, until the application installs a
 *       policy or a handler for it.</li>
 *   <li>An argument that is {@code null} or out of range throws an exception at once.</li>
 *   <li>The server, the objects and the settings are thread-safe. A builder is not.</li>
 *   <li>The server never restarts anything, and never sets a clock: it tells the application, which decides.</li>
 * </ul>
 *
 * @spec https://bacnet.org/ ANSI/ASHRAE Standard 135-2020, BACnet: A Data Communication Protocol for Building
 *       Automation and Control Networks
 */
module com.monindo.protocol.bacnet.server {
    requires transitive com.monindo.protocol.bacnet.common;

    exports com.monindo.protocol.bacnet.server;
}
