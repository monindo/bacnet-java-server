# bacnet-server

A BACnet **server** library for Java 21 or later: it publishes the points of your application as BACnet objects. Its
only runtime dependency is bacnet-common (same project, same licence). Licence: AGPL-3.0-only (see [LICENSE](LICENSE)
and [NOTICE](NOTICE)).

The library has three repositories:

| Repository | Maven artifact | Content |
|---|---|---|
| bacnet-java-common | `com.monindo.protocol:bacnet-common` | values, identifiers, exceptions, enumerations; codecs, transports, transaction state machine; the node that a client and a server share |
| bacnet-java-client | `com.monindo.protocol:bacnet-client` | the client (`BACnetClient`) |
| bacnet-java-server | `com.monindo.protocol:bacnet-server` | the server (`BACnetServer`) |

Status: in development, no stable version yet.

## What it does

- `BACnetServer`, on its own socket or on [a node that it shares with a client](docs/bacnet/run-on-a-node.md): a Device
  object and analog, binary and multi-state input, output and value objects with the standard properties of each type.
  You can [add proprietary properties and object types](docs/bacnet/add-proprietary-properties.md).
- BACnet/IP (IPv4), BACnet/IPv6 and BACnet/SC. On BACnet/SC, the server can also run the hub function and accept direct
  connections.
- ReadProperty, ReadPropertyMultiple (ALL, REQUIRED, OPTIONAL), WriteProperty, WritePropertyMultiple, with array
  indexes and a 16-slot priority array with relinquish.
- Who-Is → I-Am and Who-Has → I-Have, rate-limited; SubscribeCOV and SubscribeCOVProperty with confirmed or
  unconfirmed notifications.
- AddListElement, RemoveListElement, SubscribeCOVPropertyMultiple, PrivateTransfer, TextMessage,
  LifeSafetyOperation, WriteGroup, Who-Am-I, You-Are, audit services and AuthRequest; each one that changes or delivers
  something is **not executed** until the application installs a policy or handler.
- Segmented requests and responses; a retransmitted request is executed once (you can
  [allow long reads to run again](docs/bacnet/configuration.md#repeated-long-reads)); any service it does not execute
  gets a Reject.
- CreateObject and DeleteObject, AtomicWriteFile and AcknowledgeAlarm, each **denied** until the application installs
  its policy; File objects (AtomicReadFile, stream access, in memory), Trend Logs fed by the application or sampled by the
  server (ReadRange), event states set by the application or by the out-of-range algorithm (GetEventInformation,
  GetAlarmSummary, GetEnrollmentSummary); no event notification is sent.
- DeviceCommunicationControl and ReinitializeDevice, **denied** until the application installs a
  `DeviceControlPolicy` (then an optional password); the server never restarts anything itself, it hands
  ReinitializeDevice to an application handler. TimeSynchronization goes to an optional listener and is never answered.
- **Writes from the network are denied** until the application installs a `WritePolicy`; every accepted or refused
  write raises an audit event (`WRITE_ACCEPTED`, `WRITE_DENIED`).
- Changes from clients can survive a restart when the application gives the server
  [a store](docs/bacnet/persist-state.md).

Not implemented: event and acknowledgement notifications, Notification Class objects, record file access, backup and
restore.

## Example

[The API page](docs/bacnet/api.md#starting-a-server) shows how to build a server, publish objects and permit writes.
[The configuration page](docs/bacnet/configuration.md) lists every setting with its default.

## Building

You need JDK 21 or later and Maven 3.9 or later. Install bacnet-common and bacnet-client first (`mvn -B install` in
`../bacnet-java-common`, then in `../bacnet-java-client`). Only the tests use the client.

```
mvn -B verify
```

## Security

BACnet/IP has no authentication and no encryption. Run this server only on a segmented building-automation network,
and restrict the hosts that can reach the BACnet port with `peerFilter` and a host firewall. Writes, device control,
object management, file writes and alarm acknowledgements from the network stay denied until your application
installs a policy for them. The project does not claim IEC 62443 compliance or certification.

To report a vulnerability, read [SECURITY.md](SECURITY.md).

## Documentation

[docs/README.md](docs/README.md) lists every page. To build the project, report a bug or ask for a
feature, read [CONTRIBUTING.md](CONTRIBUTING.md).
