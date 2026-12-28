# API

The server API is in `com.monindo.protocol.bacnet.server` (`BACnetServer`, `LocalObject`, `ServerLimits`,
`WritePolicy`, `WriteHandler`, `RemoteWrite`, `DeviceControlPolicy`, `RemoteDeviceControl`, `TimeSynchronization`,
`ObjectManagementPolicy`, `RemoteObjectManagement`, `FileWritePolicy`, `RemoteFileWrite`,
`AlarmAcknowledgementPolicy`, `RemoteAlarmAcknowledgement`, `ScheduledWrite`, `ServerStatistics`, and `EdeImport` with its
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
  alarm acknowledgements accepted and denied, writes of the schedules made and failed, time synchronizations sent and
  not sent).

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
  `ServerLimits.maxFileSize`), `content`. `fileContent(oid)` and `setFileContent(oid, bytes)` read and replace it. A client
  makes a file shorter with a write of File_Size (0 empties it): the `WritePolicy` and the `FileWritePolicy` must both
  permit it.
- `LocalObject.trendLog(…)`: `bufferSize` (at most `ServerLimits.maxLogBufferSize`), `stopWhenFull`. The application
  adds records with `logRecord(oid, time, value)` (boolean, real, enumerated, unsigned, signed, bit string or null; a
  variant takes the status flags of the logged object); Log_Buffer is read with ReadRange only.
  `logDeviceObjectProperty(oid, property)` makes the server sample a property:
  - with `logInterval(Duration)` (1 s to 1 day, at least `ServerLimits.minLogIntervalSeconds`), on its one-second tick,
    aligned with `alignIntervals(offset)`;
  - with `logChanges()` or `logChanges(increment)`, at each change of the value or of the status flags. The property must
    be on this server;
  - with neither, when the network writes Trigger.
- `LocalObject.trendLogMultiple(…)`: one record holds a value of each member. `logMember(oid, property)` adds a member of
  this server, and `logMembers(list)` sets all of them. With `logInterval` the log is polled, else it is triggered. The
  application adds a record with `logRecord(oid, time, values)`, one value for each member.
- Both log types sample inside `logWindow(start, stop)`. The network can write Enable, Stop_When_Full, Buffer_Size,
  Record_Count (0 purges), Log_Interval, Start_Time, Stop_Time, Trigger and Client_COV_Increment when the `WritePolicy` permits
  it, and for a Trend Log Multiple also Logging_Type and the members. New members purge the records. Disabling and purging
  add a log-status record. A property that cannot be read adds one failure record per run to a Trend Log, and an error at
  its position to each record of a Trend Log Multiple.
- A logged property of another device needs `allowRemoteLogMembers(true)`. See
  [how to record trends](../how-to/record-trends.md).
- `eventReporting(LocalObject.EventReporting)` on a point object adds the event properties. The application sets the
  state with `setEventState(oid, state, time)`, or an event algorithm computes it. Times are converted to the server's
  local time zone. While Event_Detection_Enable of an object is FALSE, its event state is normal. Its event time
  stamps and Acked_Transitions have their initial values, the summary services do not list it and `setEventState`
  changes nothing.
- `outOfRange(new LocalObject.OutOfRange(high, low, deadband, highEnabled, lowEnabled, timeDelaySeconds))` on an analog
  point with event reporting makes the server set Event_State from Present_Value: above High_Limit is
  high-limit, below Low_Limit low-limit, back to normal once Present_Value crosses the limit by Deadband, every change
  held for Time_Delay seconds (checked once a second). The five limit properties and Event_Detection_Enable are
  writable when the `WritePolicy` permits it. A state the application forces (fault, offnormal) is left alone.
- `changeOfState(new LocalObject.ChangeOfState(alarmValues, faultValues, timeDelaySeconds))` on a binary or multi-state
  input or value, and `commandFailure(timeDelaySeconds)` on a binary or multi-state output, are the algorithms of these
  objects. `updateFeedbackValue(oid, value)` gives the feedback of an output. `timeDelayNormal(seconds)` applies to the
  return to normal. The parameters are writable when the `WritePolicy` permits it, except Feedback_Value.
- `setReliability(oid, reliability)` with a fault moves an object with event reporting to `fault`, and back through
  `normal` with 0. The algorithm does not run during the fault, and `setEventState` changes nothing.
- `LocalObject.notificationClass(instance, name)`: `priorities`, `ackRequired`, `recipients`. The server sends a
  notification for each transition of an object that names this class, and an acknowledgement notification after an
  accepted AcknowledgeAlarm. The priorities and Ack_Required of the class replace those of `EventReporting`.
  Priority, Ack_Required and Recipient_List are writable when the `WritePolicy` permits it; AddListElement and
  RemoveListElement change Recipient_List when the `ListElementPolicy` permits it.
- `LocalObject.eventEnrollment(instance, name)`: `monitors(oid, property)`, `eventParameters`, `faultParameters`. It
  applies an algorithm to a property of another object of the same server. The Event_Type that it publishes comes from
  the parameters.
- `LocalObject.alertEnrollment(instance, name)` with `EventReporting.alerts(notificationClass, priority)`:
  `issueAlert(oid, source, type, parameters)` tells the recipients. It returns `false` when Event_Detection_Enable is
  FALSE.
- `LocalObject.eventLog(instance, name)`: `bufferSize` (4 or more), `stopWhenFull`, `logWindow`, `localEventsOnly`. The
  network can write Enable, Stop_When_Full, Buffer_Size (while Enable is FALSE), Record_Count (0 purges), Start_Time
  and Stop_Time when the `WritePolicy` permits it.
- `LocalObject.notificationForwarder(instance, name)`: `recipients`, `processIdentifierFilter`, `localEventsOnly`. The
  network can write Recipient_List, Subscribed_Recipients, Process_Identifier_Filter, Port_Filter and Out_Of_Service when
  the `WritePolicy` permits it; AddListElement and RemoveListElement need the `ListElementPolicy`.
- The server answers ConfirmedEventNotification and UnconfirmedEventNotification only when it has an Event Log or a
  Notification Forwarder without `localEventsOnly`. See
  [how to collect events from other devices](../how-to/collect-events-from-other-devices.md).
- Event_Enable and Notification_Class of each object with event reporting are writable when the `WritePolicy` permits it.
- See [how to send alarm notifications](../how-to/send-alarm-notifications.md).

## Schedules and calendars

- `LocalObject.schedule(instance, name)`: `weeklySchedule`, `exceptionSchedule`, `effectivePeriod`, `scheduleDefault`,
  `scheduleTargets` or `scheduleTarget(oid)`, `priorityForWriting` (16), `highestPriorityForWriting`,
  `writeEveryScheduledAction`. The server calculates Present_Value once a second, and writes it to the members when it
  changes, at `start()`, and when a member is new. With `writeEveryScheduledAction(true)`, it also writes at each scheduled
  time that keeps the value.
- `LocalObject.calendar(instance, name)`: `dateList`. Present_Value is TRUE on a date of the list.
- A client writes the configuration when the `WritePolicy` permits it. For each member that it adds, the server also asks the
  policy about a write of this client to the member. AddListElement and RemoveListElement on Date_List and
  List_Of_Object_Property_References need the `ListElementPolicy`. Present_Value is writable while Out_Of_Service is TRUE.
- `setProperty(oid, property, value)` changes the configuration from the application, and `property(oid, property)` reads it.
- `scheduledWriteListener` receives a `ScheduledWrite` (time, schedule, target, value, priority, failure) for each write and
  for each new failure.
- A member on another device needs `allowRemoteScheduleTargets(true)`.
- A Schedule object has no event reporting, a client cannot subscribe to its changes with SubscribeCOV, and CreateObject does
  not make one.
- Local_Date, Local_Time, UTC_Offset and Daylight_Savings_Status of the Device object give the time of `clock`.
- See [how to run schedules](../how-to/run-schedules.md).

## Time master

- `timeMaster(TimeMaster)` makes the server send its time. `TimeMaster.builder()` has `recipients` (TimeSynchronization, local
  time), `utcRecipients` (UTCTimeSynchronization), `interval` (whole minutes, 0 by default: nothing periodic) and
  `alignIntervals(offset)`. `TimeMaster.LOCAL_BROADCAST` is every device of the local network.
- Without `alignIntervals`, the server sends at `start()`, then once in each interval. With it, it sends at the offset after the
  start of the hour or of the day, in the local time of `clock`.
- `sendTimeSynchronization()` sends to each recipient now. The periodic messages do not change.
- The Device object has Time_Synchronization_Recipients, UTC_Time_Synchronization_Recipients, Time_Synchronization_Interval,
  Align_Intervals and Interval_Offset. A client changes them when the `WritePolicy` permits it, and the lists also with
  AddListElement and RemoveListElement when the `ListElementPolicy` does. `setProperty(device, property, value)` changes them
  from the application. Without `timeMaster`, the server does not have these properties.
- A recipient that is a multicast address or the server itself is refused. A client can add a broadcast address only with
  `allowBroadcastRecipients(true)`.
- See [how to send the time](../how-to/send-the-time.md).

## Changes across restarts

By default, nothing that a client changes survives a restart. To keep it, give the builder a `StateStore`.
See [how to keep changes across restarts](../how-to/persist-state.md).

## Diagnostics

`diagnosticListener(event -> …)` receives `DiagnosticEvent`s (time, kind, severity, peer, detail), including the
`WRITE_ACCEPTED`, `WRITE_DENIED`, `DEVICE_CONTROL_ACCEPTED`, `DEVICE_CONTROL_DENIED`, `OBJECT_MANAGEMENT_*`,
`FILE_WRITE_*`, `ALARM_ACK_*`, `SERVICE_ACCEPTED`, `SERVICE_DENIED` and `NON_STANDARD_ENCODING` audit events (never
with a password). `NOTIFICATION_UNDELIVERED` tells about an event notification that did not reach a recipient, and
`SCHEDULED_WRITE_FAILED` about a member that did not get the value of a schedule, and `TIME_SYNCHRONIZATION_UNDELIVERED` about a
recipient that did not get the time. Without a listener, events go to `System.Logger`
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

A confirmed request is for one device. The server gives no answer to one that it receives in a broadcast, local or
global: it counts it in `datagramsDropped`, and there is no event.

| Detail | Cause |
|---|---|
| `address not allowed by the peer filter` | the filter returned `false` for the source address |
| `requester 192.0.2.9:47808 not allowed by the peer filter` | on a virtual device: the filter returned `false` for the original requester |
| `routed from network 300: no requester address, so the peer filter refuses it` | the request came through a router, and the server does not know the original IP address |

On a gateway node, `ROUTING_DISCARD` tells you that the router discarded a message. Its details are listed in the
virtual network reference of bacnet-java-common.
