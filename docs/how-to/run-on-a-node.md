# Run the server and a client on one port

A server and a client cannot both bind UDP port 47808. Use this guide to give them one node.

```java
BACnetNode node = BACnetNode.builder()
        .bindAddress(InetAddress.getByName("192.168.10.5"))
        .device(1234, "gateway")
        .vendor(999, "Example")
        .anomalyReports(true)
        .build();
BACnetServer server = BACnetServer.builder()
        .node(node)
        .build();
server.start();
```

1. Set the binding, identity, timers and threads on the node, not on the server.
2. Keep the policies, limits, listeners and `peerFilter` on the server.
3. Give the same node to the client builder.
4. Call `close()` on the client and the server, then on the node.

On a shared node:

- `peerFilter` restricts what reaches the server. It does not drop the answers to the requests of the client.
- DeviceCommunicationControl also stops the requests of the client.
- Event notifications go to the client. When the server has an Event Log or a Notification Forwarder that
  [takes the events of other devices](collect-events-from-other-devices.md), the client and the server both get them, and
  the server answers the confirmed ones.

## On BACnet/SC

```java
BACnetNode node = BACnetNode.builder()
        .secureConnect(secureConnect)
        .device(1234, "gateway")
        .vendor(999, "Example")
        .anomalyReports(true)
        .build();
BACnetServer server = BACnetServer.builder()
        .node(node)
        .networkPort(networkPort)
        .build();
```

1. Set `secureConnect` on the node.
2. Set `networkPort` on the server. A BACnet/SC server needs it.
3. Set `hub` and `directConnect` on the server if the device needs them.
4. Build the server before you start the server or connect the client.

The hub function and the direct-connection listener open when the node starts. They close with the server.
The node stays connected to its hub. If that hub is the hub function of the server, the client loses its connection
when the server closes.

## Related

- [Configuration reference](../reference/configuration.md)
- [API](../reference/api-overview.md)
