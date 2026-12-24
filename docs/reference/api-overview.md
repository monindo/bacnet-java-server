# API

The server API is in `com.monindo.protocol.bacnet.server` (`BACnetServer`, `LocalObject`, `ServerLimits`,
`WritePolicy`, `WriteHandler`, `RemoteWrite`, `DeviceControlPolicy`, `RemoteDeviceControl`, `TimeSynchronization`,
`ObjectManagementPolicy`, `RemoteObjectManagement`, `FileWritePolicy`, `RemoteFileWrite`,
`AlarmAcknowledgementPolicy`, `RemoteAlarmAcknowledgement`, `ServerStatistics`, and `EdeImport` with its
options, result and report, to [load objects from an EDE file](../how-to/load-objects-from-an-ede-file.md)); the values, identifiers, exceptions and diagnostics types it uses
come from bacnet-java-common (`com.monindo.protocol.bacnet`, `com.monindo.protocol.bacnet.diagnostics`), which the
server module requires transitively. The example below is compiled by `DocExamplesTest`, so it stays in step with the
API.

## Starting a server

```java
BACnetServer server = BACnetServer.builder()
        .device(1234, "Gateway")
        .vendor(999, "Example")
        .bindAddress(InetAddress.getByName("192.0.2.5"))        // required: no default interface
        .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor))) // default: WritePolicy.denyAll()
        .writeListener(w -> plc.apply(w.object(), w.value()))      // runs on the callback executor
        .anomalyReports(true)
        .build();
server.addObject(LocalObject.analogInput(1, "Outside air").units(62).covIncrement(0.5f).build());
server.addObject(LocalObject.analogOutput(1, "Valve").range(0f, 100f).build());
server.start();
server.updatePresentValue(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1), new BACnetValue.Real(12.5f));
```

- `LocalObject`: analog, binary and multi-state input/output/value. Inputs are read-only (Present_Value writable
  from the network only while Out_Of_Service); outputs are commandable; values are read-only unless `writable()` or
  `commandable()`.
- Local API: `addObject`, `removeObject`, `objects`, `presentValue`, `updatePresentValue` (non-commandable),
  `command(oid, value, priority)` (commandable, NULL relinquishes), `setOutOfService`, `setReliability`,
  `setOverridden`. Arguments are checked like network writes; errors throw `IllegalArgumentException` or
  `IllegalStateException`.
- `WritePolicy`: `denyAll()`, `allowAll()`, `fromAddresses(…)`, `and(…)`, or a lambda over `RemoteWrite` (time, peer,
  object, property, value, priority, requester). It runs on a request worker and can be called from several workers at once; an exception is a refusal.
- `WriteHandler`: carries out a permitted write before the server applies and answers it. The write listener runs
  after the answer, so it cannot make a write fail; a handler can. The server asks it after the policy and after the
  property model accepted the value, and waits for its `CompletionStage` up to `ServerLimits.maxWriteHandlerTime`
  (2 s). An empty `Optional` applies the write. An error is the answer, and nothing changes. A failure, an exception
  or no outcome in time gives Error device/operational-problem, and nothing changes. Writes to the Device object and to
  a Network Port are applied as without a handler. Do the work on your own executor: the request worker waits.
- `fromAddresses(…)` of every policy decides on the requester: the IP address of a client on the local network. A
  request through a router has a requester only on a [virtual device](../how-to/publish-devices-behind-a-gateway.md), when the
  client is on the gateway's own BACnet/IPv4 network. Otherwise `requester()` is `null` and `fromAddresses(…)`
  refuses.
- `statistics()` returns a `ServerStatistics` record (datagrams, requests served, rejected, dropped, duplicates,
  writes accepted and denied (by the policy or the write handler), I-Am sent, COV notifications, segmented responses, active subscriptions, objects,
  device-control requests accepted and denied, time synchronisations received, object management, file writes and
  alarm acknowledgements accepted and denied).

## Device management

DeviceCommunicationControl and ReinitializeDevice are refused (services/service-request-denied) until the application
installs a `DeviceControlPolicy`. Only allow the peer that must be able to silence or restart the device:

```java
char[] password = loadPassword();                          // optional; 1..20 characters, clear text on the wire
BACnetServer server = BACnetServer.builder()
        // ... device, vendor, bind address as above
        .deviceControlPolicy(DeviceControlPolicy.fromAddresses(Set.of(supervisor))) // default: denyAll()
        .deviceControlPassword(password)                     // copied: clear your array afterwards
        .reinitializeHandler(r -> restarter.request(r.state())) // after the SimpleACK; the server restarts nothing
        .timeSyncListener(t -> clock.offer(t.date(), t.time(), t.utc())) // never answered, no clock set
        .anomalyReports(true)
        .build();
java.util.Arrays.fill(password, '\0');
```

- Order of checks: decode (Reject when malformed), then the policy (an exception is a refusal), then the password
  when one is configured (security/password-failure). A refused peer does not learn whether its password was right.
- `RemoteDeviceControl` is sealed: `CommunicationControl` (time, peer, `CommunicationState`, duration or null) and
  `Reinitialize` (time, peer, `ReinitializedState`). The password is never part of it.
- `CommunicationState` and `ReinitializedState` come from bacnet-java-common (`com.monindo.protocol.bacnet`), shared
  with the client, which sends the same values.
- `CommunicationState`: `ENABLED`; `INITIATION_DISABLED` (requests answered, Who-Is included; no COV notification,
  no I-Have); `DISABLED` (everything but DCC and ReinitializeDevice dropped). A time duration (minutes) returns to
  `ENABLED` when it expires. `communicationState()` reads it; `enableCommunication()` re-enables locally.
- ReinitializeDevice: coldstart, warmstart and activate-changes reach the handler; backup and restore states get
  services/optional-functionality-not-supported; without a handler every request is refused.

## Object management, files, trend logs and alarms

CreateObject and DeleteObject, AtomicWriteFile and AcknowledgeAlarm are refused until the application installs the
matching policy; reads (AtomicReadFile, ReadRange, GetEventInformation, GetAlarmSummary, GetEnrollmentSummary) are
answered like ReadProperty, to any peer:

```java
BACnetServer server = BACnetServer.builder()
        .device(1234, "Gateway").vendor(999, "Example").bindAddress(InetAddress.getByName("192.0.2.5"))
        .objectManagementPolicy(ObjectManagementPolicy.fromAddresses(Set.of(supervisor))) // default: denyAll()
        .fileWritePolicy(FileWritePolicy.fromAddresses(Set.of(supervisor)))               // default: denyAll()
        .alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll())               // default: denyAll()
        .anomalyReports(true)
        .build();
ObjectIdentifier log = ObjectIdentifier.of(ObjectType.TREND_LOG, 1);
ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 2);
server.addObject(LocalObject.trendLog(1, "Outside air log").bufferSize(1440).build());
server.addObject(LocalObject.file(1, "Config").fileType("text/plain").maxFileSize(4096).build());
server.addObject(LocalObject.analogInput(2, "Supply temperature")
        .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100)).build());
server.start();
server.logRecord(log, Instant.now(), new BACnetValue.Real(12.5f));
server.setEventState(supply, EventState.HIGH_LIMIT, Instant.now());
```

- Each policy has `denyAll()`, `allowAll()`, `fromAddresses(…)`, `and(…)`, or a lambda over the request record
  (`RemoteObjectManagement.Create` or `.Delete`, `RemoteFileWrite`, `RemoteAlarmAcknowledgement`). It runs before any
  object-model check, on a request worker; an exception is a refusal. The Device object is never deleted. Listeners
  (`objectManagementListener`, `fileWriteListener`, `alarmAcknowledgementListener`) run on the callback executor.
- CreateObject creates analog, binary and multi-state values, writable through the `WritePolicy`; initial values may
  set Object_Name, Present_Value, Description, Out_Of_Service, Units and COV_Increment (analog), Number_Of_States
  (multi-state). An object without a name gets `<type>-<instance>`.
- `LocalObject.file(…)`: stream access, held in memory; `fileType`, `readOnly`, `maxFileSize` (at most
  `ServerLimits.maxFileSize`), `content`. `fileContent(oid)` and `setFileContent(oid, bytes)` read and replace it.
- `LocalObject.trendLog(…)`: `bufferSize` (at most `ServerLimits.maxLogBufferSize`), `stopWhenFull`. The application
  adds records with `logRecord(oid, time, value)` (boolean, real, enumerated, unsigned, signed, bit string or null; a
  variant takes the status flags of the logged object); Log_Buffer is read with ReadRange only.
  `logDeviceObjectProperty(oid, property)` makes the server sample a property of one of its own objects: with
  `logInterval(Duration)` (1 s to 1 day, at least `ServerLimits.minLogIntervalSeconds`) on its one-second tick,
  aligned with `alignIntervals(offset)`, inside `logWindow(start, stop)`; without an interval when the network writes
  Trigger. The network can write Enable, Stop_When_Full, Buffer_Size, Record_Count (0 purges), Log_Interval,
  Start_Time, Stop_Time and Trigger when the `WritePolicy` permits it. Disabling and purging add a log-status record;
  a source that cannot be read adds one failure record per run.
- `eventReporting(LocalObject.EventReporting)` on a point object adds the event properties. The application sets the
  state with `setEventState(oid, state, time)`; the server sends no notification. Times are converted to the server's
  local time zone. While Event_Detection_Enable of an object is FALSE, its event state is normal. Its event time
  stamps and Acked_Transitions have their initial values, the summary services do not list it and `setEventState`
  changes nothing.
- `outOfRange(new LocalObject.OutOfRange(high, low, deadband, highEnabled, lowEnabled, timeDelaySeconds))` on an analog
  point with event reporting makes the server set Event_State from Present_Value: above High_Limit is
  high-limit, below Low_Limit low-limit, back to normal once Present_Value crosses the limit by Deadband, every change
  held for Time_Delay seconds (checked once a second). The five limit properties and Event_Detection_Enable are
  writable when the `WritePolicy` permits it. A state the application forces (fault, offnormal) is left alone.

## Changes across restarts

By default, nothing that a client changes survives a restart. To keep it, give the builder a `StateStore`.
See [how to keep changes across restarts](../how-to/persist-state.md).

## Diagnostics

`diagnosticListener(event -> …)` receives `DiagnosticEvent`s (time, kind, severity, peer, detail), including the
`WRITE_ACCEPTED`, `WRITE_DENIED`, `DEVICE_CONTROL_ACCEPTED`, `DEVICE_CONTROL_DENIED`, `OBJECT_MANAGEMENT_*`,
`FILE_WRITE_*`, `ALARM_ACK_*`, `SERVICE_ACCEPTED`, `SERVICE_DENIED` and `NON_STANDARD_ENCODING` audit events (never
with a password). Without a listener, events go to `System.Logger`
"com.monindo.protocol.bacnet". Event details are bounded and escaped; each kind is rate-limited
(`ServerLimits.maxDiagnosticEventsPerSecond`). With `anomalyReports(true)`, the detail of a protocol anomaly can end
with `(report <id>)`: see [how to report a protocol anomaly](../how-to/report-a-protocol-anomaly.md).

### Why a request is refused

The client gets the standard error, for example `SECURITY` / `WRITE_ACCESS_DENIED`, and no more. The refusal event
tells you why. Its detail names the request, then the cause. The examples are for the write policy; the other
policies use their own name.

| The detail ends with | Cause |
|---|---|
| `refused by denyAll(), the default write policy` | no policy is installed, or the policy is `denyAll()` |
| `refused by the write policy` | the policy returned `false` |
| `refused by the write policy; the requester is unknown (routed from network 300), and fromAddresses(..) refuses an unknown requester` | the request came through a router, and the server does not know the original IP address |
| `the write policy threw IllegalStateException` | the policy threw an exception; this counts as a refusal |

`PEER_REFUSED` (severity INFO) tells you that the peer filter dropped a request without an answer. The client
then gets a timeout. The event comes once per peer and minute, and only for a request sent to the server alone: a
dropped broadcast, such as a Who-Is, is only counted in `datagramsDropped`.

| Detail | Cause |
|---|---|
| `address not allowed by the peer filter` | the filter returned `false` for the source address |
| `requester 192.0.2.9:47808 not allowed by the peer filter` | on a virtual device: the filter returned `false` for the original requester |
| `routed from network 300: no requester address, so the peer filter refuses it` | the request came through a router, and the server does not know the original IP address |

On a gateway node, `ROUTING_DISCARD` tells you that the router discarded a message. Its details are listed in the
virtual network reference of bacnet-java-common.
