# bacnet-java-server

[![Maven Central](https://img.shields.io/maven-central/v/com.monindo.protocol/bacnet-server?label=Maven%20Central)](https://central.sonatype.com/artifact/com.monindo.protocol/bacnet-server)
[![Licence](https://img.shields.io/github/license/monindo/bacnet-java-server)](LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21%2B-orange)](https://openjdk.org/projects/jdk/21/)

A BACnet server library for Java. It publishes the points of your application as BACnet objects over BACnet/IP,
BACnet/IPv6 and BACnet/SC. It is part of the [Monindo protocol libraries](#monindo-protocol-libraries).

`com.monindo.protocol:bacnet-server` · Java 21 or later · AGPL-3.0-only · no runtime dependency outside the JDK and
bacnet-java-common

**Tested with four independent BACnet clients, and with 148 standard test cases:** 145 pass, and the other 3 show a
behaviour that the standard permits. See the [compatibility matrix](docs/bacnet/compatibility.md).

## Good at

- A Device object and analog, binary and multi-state input, output and value objects, with the standard properties
  of each type, a 16-slot priority array and relinquish. You can
  [add proprietary properties and object types](docs/bacnet/add-proprietary-properties.md).
- ReadProperty, ReadPropertyMultiple, WriteProperty and WritePropertyMultiple, Who-Is and Who-Has, SubscribeCOV and
  SubscribeCOVProperty, segmented requests and answers.
- File objects, Trend Logs, event states and alarm summaries, CreateObject and DeleteObject.
- BACnet/IP, BACnet/IPv6 and BACnet/SC. On BACnet/SC, the server can also be the hub and accept direct connections.
- Safe defaults: writes, device control, object management, file writes and alarm acknowledgements from the network
  are refused until your application installs a policy. Each accepted or refused write raises an audit event.
- The server can [share one port with a client](docs/bacnet/run-on-a-node.md), and can
  [keep the changes of clients across restarts](docs/bacnet/persist-state.md).
- One application can [publish many devices behind one gateway](docs/bacnet/publish-devices-behind-a-gateway.md):
  each device has its own Device object and policies. 1000 devices share a fixed set of threads.

## Good to know

- Version 0.x: the API can change before 1.0.
- The tests use software implementations only. Test the server with your clients before you rely on it.
- Not implemented: event and acknowledgement notifications, Notification Class objects, record file access, backup
  and restore. There is no MS/TP data link and no routing.
- Some services do nothing until your application installs a handler: list changes, PrivateTransfer, TextMessage,
  LifeSafetyOperation, WriteGroup and others. See [Handle services](docs/bacnet/handle-services.md).
- The server never restarts anything itself: it hands ReinitializeDevice to your handler.
- A retransmitted request is executed once. A service that the server does not execute gets a Reject.

## Add the dependency

Maven Central has the library. Add it to the `pom.xml` of your project:

```xml
<dependency>
    <groupId>com.monindo.protocol</groupId>
    <artifactId>bacnet-server</artifactId>
    <version>0.1.3</version>
</dependency>
```

With Gradle:

```kotlin
implementation("com.monindo.protocol:bacnet-server:0.1.3")
```

The server brings bacnet-common with it.

## Quick start

```java
BACnetServer server = BACnetServer.builder()
        .device(1234, "Gateway")
        .vendor(999, "Example")
        .bindAddress(InetAddress.getByName("192.0.2.5"))            // required: no default interface
        .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))  // default: WritePolicy.denyAll()
        .writeListener(w -> plc.apply(w.object(), w.value()))       // runs on the callback executor
        .anomalyReports(true)
        .build();
server.addObject(LocalObject.analogInput(1, "Outside air").units(62).covIncrement(0.5f).build());
server.addObject(LocalObject.analogOutput(1, "Valve").range(0f, 100f).build());
server.start();
server.updatePresentValue(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1), new BACnetValue.Real(12.5f));
```

Clients can read both objects. Only the host `supervisor` can write. [The API page](docs/bacnet/api.md#starting-a-server)
explains each part.

## Documentation

| You want to | Read |
|---|---|
| Start from zero | [API](docs/bacnet/api.md) |
| Set an option | [Configuration](docs/bacnet/configuration.md) |
| Accept list changes, messages and commands | [Handle services](docs/bacnet/handle-services.md) |
| Keep the changes of clients across restarts | [Persist state](docs/bacnet/persist-state.md) |
| Run a server and a client on one port | [Run on a node](docs/bacnet/run-on-a-node.md) |
| Check a client or library | [Compatibility](docs/bacnet/compatibility.md) |
| See every page | [Documentation](docs/README.md) |
| See what changed in each version | [Changelog](CHANGELOG.md) |

## Tested with

The server was tested from 2026-12-05 to 2026-12-17, in containers on an isolated network, against unmodified
third-party projects. No physical controller or workstation was tested.

- Clients: the bacnet-stack 1.8.0-rc4 command-line tools, BACnet4J 7.0.0-SNAPSHOT, BACpypes3 0.1.1 and PLC4X
  (PLC4Go).
- Standard test cases: 145 of 148 pass. The other 3 show a behaviour that the standard permits.
- BACnet/SC hub function: 38 of 38 test cases pass.
- Devices behind a gateway: 22 of 22 test cases pass. The bacnet-stack tools, BACpypes3 and BACnet4J discover,
  read, write and subscribe on each device, also through a bacnet-stack router.

The [compatibility matrix](docs/bacnet/compatibility.md) gives the result for each client and service.

## Build

To build the library from the sources, you need JDK 21 or later and Maven 3.9 or later. Clone `bacnet-java-common`,
`bacnet-java-client` and `bacnet-java-server` into the same parent directory. Build them in that order: only the
tests of the server use the client. Run `mvn -B install` in the first two repositories, then this command in
bacnet-java-server:

```bash
mvn -B verify
```

## Security

BACnet/IP and BACnet/IPv6 have no authentication and no encryption. Use BACnet/SC when the network cannot be trusted.
Otherwise, run this server only on a segmented building-automation network, and restrict the hosts that can reach the
BACnet port with `peerFilter` and a host firewall. Writes, device control, object management, file writes and alarm
acknowledgements from the network stay refused until your application installs a policy for them. The project does
not claim IEC 62443 compliance or certification.

To report a vulnerability, read [SECURITY.md](SECURITY.md). To report a bug or ask for a feature, read
[CONTRIBUTING.md](CONTRIBUTING.md).

## Monindo protocol libraries

Monindo publishes open-source Java libraries for building and industrial automation protocols. They share one
design: Java 21 or later, no third-party runtime dependency in the core libraries, network writes refused by a server
until the application allows them, and tests against independent third-party implementations.

| Protocol | Shared layer | Client | Server | Other |
|---|---|---|---|---|
| BACnet | [bacnet-java-common](https://github.com/monindo/bacnet-java-common) | [bacnet-java-client](https://github.com/monindo/bacnet-java-client) | [bacnet-java-server](https://github.com/monindo/bacnet-java-server) | |
| EtherNet/IP and CIP | [ethip-java-common](https://github.com/monindo/ethip-java-common) | [ethip-java-client](https://github.com/monindo/ethip-java-client) | [ethip-java-server](https://github.com/monindo/ethip-java-server) | |
| Modbus | [modbus-java-common](https://github.com/monindo/modbus-java-common) | [modbus-java-client](https://github.com/monindo/modbus-java-client) | [modbus-java-server](https://github.com/monindo/modbus-java-server) | [modbus-java-serial](https://github.com/monindo/modbus-java-serial) (serial ports) |

## Licence

AGPL-3.0-only. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

BACnet is a registered trademark of ASHRAE. This project is not affiliated with or endorsed by ASHRAE.
