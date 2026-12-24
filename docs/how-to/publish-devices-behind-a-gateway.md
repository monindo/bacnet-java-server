# Publish several devices behind one gateway

Use this guide when one application shows several devices as BACnet devices, for example the devices of another
protocol. Each device gets its own Device object, objects and policies. BACnet clients reach the devices through a
gateway node, like devices behind a BACnet router.

You need two network numbers from the installer:

- the number of the network that the gateway is on;
- a free number for the virtual network of the devices.

The virtual network and the node settings are described in the virtual network reference of bacnet-java-common.

## Start the gateway

```java
VirtualNetwork virtual = VirtualNetwork.builder(2001).build();
BACnetNode gatewayNode = BACnetNode.builder()
        .bindAddress(InetAddress.getByName("192.168.10.5"))
        .networkNumber(100)
        .routeTo(virtual)
        .device(4100, "gateway")
        .vendor(999, "Example")
        .build();
BACnetServer gateway = BACnetServer.builder()
        .node(gatewayNode)
        .build();
gateway.start();
```

1. Create the virtual network with its number.
2. Give the gateway node the number of its own network and the virtual network.
3. Start a server on the gateway node. It publishes one Network Port object for each network, with the routing table.

## Add a device

```java
BACnetNode node = BACnetNode.builder()
        .virtualNetwork(virtual)
        .device(5001, "boiler 1")
        .vendor(999, "Example")
        .build();
BACnetServer device = BACnetServer.builder()
        .node(node)
        .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))
        .build();
device.addObject(LocalObject.analogValue(1, "supply temperature").build());
device.start();
```

1. Build one node for each device. Its MAC on the virtual network is the device instance, in 3 octets.
2. Build one server on that node. Set the objects, policies and limits of this device only.
3. Start the server after the gateway. The device then announces itself with an I-Am through the gateway.

The `peerFilter(..)` and the policies of the gateway server protect the gateway device only. They do not filter the
requests that the gateway routes to the devices. Set a peer filter and policies on each device server.

Writes, device control and the other changes from the network stay refused until you install a policy on the device.
`fromAddresses(..)` accepts a client of the gateway's own BACnet/IPv4 network by its IP address. It refuses a client
behind another router: the gateway does not know that client's address. To accept such a client, write the policy as
a lambda over the request.

## Remove a device

```java
device.close();
node.close();
```

The MAC of the device is free again. Other devices continue to run.

## Stop the gateway

1. Close each device: its server, then its node.
2. Close the gateway server, then the gateway node.
3. Close the virtual network.

## Check the result

1. From a BACnet client on the gateway's network, send a Who-Is.
2. Make sure that the gateway answers as a device of the local network, and that each device answers with
   network 2001 and its MAC.
3. Read Object_Name of a device through the gateway: network 2001 and the MAC of the device.

## Find why a client gets no answer or an error

1. Give each server a `diagnosticListener`, or read the `System.Logger` "com.monindo.protocol.bacnet".
2. Make the client send the request again.
3. Find the event of the refusal:
   - `WRITE_DENIED` or another `*_DENIED` event: the client got an error. The end of the detail names the cause.
   - `PEER_REFUSED`: the peer filter of the device dropped the request. The client got no answer.
   - `ROUTING_DISCARD`, on the gateway: the router discarded the message. The client got no answer.
4. Read the detail of the event. The causes are listed in [the API page](../reference/api-overview.md#why-a-request-is-refused).
5. If you find no event and the client gets no answer, check the counters. `statistics().datagramsDropped()` counts
   also the broadcasts that a peer filter drops, and the messages after the first event of a minute.

A frequent cause: the client is behind another router. Then the gateway does not know its IP address, and
`fromAddresses(..)` and the peer filter refuse it. To accept such a client, write the policy as a lambda over the
request.

## Limits

- The gateway has one real network. BACnet/IPv6 cannot be the real network of a gateway.
- A virtual network holds at most `maxDevices` devices (1000 by default).
- The threads of the virtual network serve all the devices. Their number does not grow with the devices.
- A device on a virtual network takes no `stateStore(..)`.
- The Network Port objects of the gateway and of the devices are read-only.
