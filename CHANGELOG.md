# Changelog

The changes in each released version of this library, the most recent first. Each version also has a release page on
GitHub, with how to get the files and how to verify them.

## 0.2.1 - 2026-12-28

- Alarms: with a Notification Class object, the server sends event and acknowledgement notifications to its recipients.
  Without this object, it sends nothing, as before.
- Alarms: new Event Enrollment, Alert Enrollment, Event Log and Notification Forwarder objects. The guides are
  `send-alarm-notifications.md` and `collect-events-from-other-devices.md` in `docs/how-to/`.
- Alarms: new algorithms `changeOfState` and `commandFailure`, and a separate delay for the return to normal with
  `timeDelayNormal`.
- Alarms: `setReliability` with a fault now moves an object with event reporting to the state `fault`. `setEventState`
  now also notifies the recipients of the Notification Class.
- Schedules: new Schedule and Calendar objects. The server calculates the value and writes it to the members of the
  schedule. The guide is `docs/how-to/run-schedules.md`.
- The Device object now gives the local date, the local time, the UTC offset and the daylight saving status. The `clock`
  option gives another clock to the server.
- Trend logs: new Trend Log Multiple objects, and logs that record each change of a value. The guide is
  `docs/how-to/record-trends.md`.
- Time: with `timeMaster`, the server sends the time to other devices. This is off by default. The guide is
  `docs/how-to/send-the-time.md`.
- The state store now also keeps recipients, event states, schedules, calendars, time settings and the newest log
  records. Version 0.2.0 cannot read these new states.
- A client can now make a file shorter: it writes File_Size. Both the `WritePolicy` and the `FileWritePolicy` must permit
  it.
- The `WriteHandler` is now also asked for writes to the Device object. Before, it was not.
- Breaking: the record `ServerStatistics` has seven new components, for notifications, scheduled writes and time
  messages. Code that calls its constructor or uses a record pattern must change.
- Breaking: the interface `BACnetServer` has new methods. This matters only to code that implements it, for example a
  test double.
- Breaking, with bacnet-common 0.2.1: a record of a Trend Log Multiple has one entry for each member, in
  `LogData.OfLogData.values()`.
- Security: a client can change nothing of the new objects by default. A policy that you already installed can also cover
  their properties and the recipient lists: check it.
- Security: broadcast recipients, schedule members on other devices and log members on other devices are refused to
  clients by default. Three new `allow…` options permit them.
- Security: a client that adds a member to a schedule also needs the permission to write this member.
- Security: a confirmed request that arrives in a broadcast now gets no answer, and is not executed. The statistics count
  it.
- Security: a Segment-ACK that acknowledges nothing new no longer makes the server send its segments again. Before, a
  forged address could direct much traffic to another host.
- Security: new limits bound the recipients of a class, the waiting notifications, the notifications in a second, and the
  size of schedules and logs.
- The server now waits four segment timeouts for the next segment of a request, whatever the number of retries. With the
  default settings, this is 12 seconds, as before.
- The server discards a segment that it already has in the current window. Before, it answered each one with a negative
  Segment-ACK.
- The compatibility page now also covers alarms, schedules, trend logs and the time.
- The issue form now takes anomaly reports only. Send a report of `bacnet probe` by e-mail to dev@monindo.com.

## 0.2.0 - 2026-12-24

- Security: the BACnet/SC hub continues to accept nodes after a peer filter or a thread factory throws. A filter that
  throws refuses the node.
- Security: the BACnet/SC hub closes in a bounded time, also when a node does not read. A replaced connection always
  ends.
- After a failed accept, the BACnet/SC hub waits up to 1 second before the next one. Before, it kept a processor busy.
- A request that throws no longer costs a worker, and periodic work continues after a failure. A `CALLBACK_FAILURE`
  event reports each case.
- Queued requests continue after the executor of the application fails once. A thread that the application interrupts
  no longer ends a worker.
- A late timer no longer ends a segmented request that still receives segments.
- COV: a value that stays NaN or infinite no longer causes a notification each time.
- While Event_Detection_Enable is FALSE, the event state stays normal, and the time stamps and Acked_Transitions have
  their initial values. The summary services do not list the object.
- While Event_Detection_Enable is FALSE, `setEventState` changes nothing.
- AcknowledgeAlarm now accepts the generic state `offnormal` for each to-offnormal transition, for example for
  high-limit.
- Firmware_Revision and Application_Software_Version are now the library version by default. Before, they were always
  `0.1.0`.
- `build()` now refuses the IPv6 address `::` with a clear message. Before, `start()` failed later.
- New tutorial `docs/tutorials/first-server.md`: give a temperature, see a refused write, then permit writes to one
  valve.
- The compatibility page now gives the version of the code for each section. The tests ran again on 2026-12-24 with
  version 0.2.0, and the results did not change.
- The pages of `docs/bacnet/` are now in `docs/tutorials/`, `docs/how-to/`, `docs/reference/` and `docs/explanation/`.
  Links to the old paths no longer work.

## 0.1.4 - 2026-12-21

- New `EdeImport`: it makes the objects of one device, or of each device behind a gateway, from an EDE file set. New
  page `docs/bacnet/load-objects-from-an-ede-file.md`.
- The import skips each row or column that the server cannot keep, and reports it as an `EdeImportIssue`.
  `EdeImportOptions` gives a strict mode, bounds, and alarms from the limits of the set.
- Security: an import installs no write policy, so writes stay refused. No row of the set runs code, and the report
  holds no text of the set.
- New `WriteHandler`, set with `writeHandler(..)`: the server waits for it before it applies and answers a permitted
  write. A refusal, a failure or no outcome in time gives an error, and nothing changes.
- New limit `ServerLimits.maxWriteHandlerTime`: 2 s by default, 100 ms to 60 s. The server does not ask the handler
  about writes to the Device object and to Network Port objects.
- Security: the handler sees only the writes that the write policy permitted. Each refusal of the handler counts in
  `writesDenied`, with a `WRITE_DENIED` event.
- New device simulator, a program in the jar. With no code, it publishes one device of an EDE file set, or every device
  of the set behind a gateway, on BACnet/IP.
- Security: the simulator refuses every write unless `--allow-write` names the source address. It always refuses
  device control and the other changes from the network.
- New pages for the simulator: a tutorial, its options and its security. The package of the simulator is not part of
  the API.
- The compatibility page has new results with three third-party clients: objects loaded from an EDE file, copies of
  third-party devices, and the device simulator.
- The library is now in the Maven repository https://maven.monindo.com. The README shows how to add it, for Maven and
  Gradle, and links to the API documentation and the SBOM there.
- The API documentation links to the API documentation of bacnet-common in the Maven repository.
- The README has a new section "SBOM and signatures", with the fingerprint of the release key.
- The issue form "Protocol anomaly" also takes a probe report of a device, from the command `bacnet probe`.
- Security: the GitHub workflow `central` is removed, so GitHub records no build provenance of the jars.

## 0.1.3 - 2026-12-18

- Security: `fromAddresses(..)` of each policy and `peerFilter(..)` now decide on the original requester, not on the
  router that delivered the request. Before, a policy that named a router accepted every host behind it.
- Security: if clients reach your server through a BACnet router, `fromAddresses(..)` now refuses them, and a peer
  filter drops them. To accept them, write the policy as a lambda over the request.
- `RemoteWrite`, `RemoteDeviceControl`, `RemoteObjectManagement`, `RemoteFileWrite` and `RemoteAlarmAcknowledgement`
  have a new `requester()` and `optionalRequester()`. The former constructors stay.
- Their records have a new component `requester`. A record pattern over these records needs the new component.
- Devices behind a gateway: one `BACnetServer` for each device on a virtual network, with its own Device object,
  objects and policies. New page `docs/bacnet/publish-devices-behind-a-gateway.md`.
- The devices share the request threads of their virtual network. The gateway and each device publish read-only
  Network Port objects with the routing table.
- Security: each refusal event (`WRITE_DENIED` and the other `*_DENIED` events) now ends with its cause. The client
  still gets only the standard error.
- Security: the new event `PEER_REFUSED` tells you that the peer filter dropped a unicast request. It comes once per
  peer and minute. The client then gets no answer.
- New builder setting `anomalyReports(boolean)`, off by default. The server logs one line for each frame that it
  cannot decode, and for each answer that does not belong to its exchange.
- Each report has a link to the issue form of this repository. The server sends nothing. With `node(..)`, set it on
  the node: the server builder refuses it.
- Security: a report holds the frame without passwords, keys, most string contents and IP addresses. A report of an
  exception in a decoder has no issue link: send it privately.
- New page `docs/bacnet/report-a-protocol-anomaly.md` and new issue form "Protocol anomaly".
- The compatibility page has the results with devices behind a gateway: the bacnet-stack tools, BACpypes3 and
  BACnet4J, on the network of the gateway and behind a router.
- The API documentation gives the lifecycle, policies, defaults, ranges, failures and threads of each public type. Its
  examples are tested. It links to the API documentation of bacnet-common.
- The README shows the dependency from Maven Central, for Maven and Gradle.
- The build checks the API documentation. A broken link, tag or example fails the build.
- New file `CHANGELOG.md` with the changes of each version. The README links to it.

## 0.1.2 - 2026-12-16

- No change to the code.
- First release on Maven Central.
- Security: each file on Maven Central has a PGP signature, and the jars have a build provenance.
- The pom has the URL of this repository and the developer.
- New GitHub workflow `central` (`.github/workflows/central.yml`). It builds and tests each published release.

## 0.1.1 - 2026-12-16

- No change to the code.
- New page `docs/bacnet/compatibility.md`: the results with third-party clients (bacnet-stack tools, BACnet4J,
  BACpypes3, PLC4Go), with the standard test cases (145 of 148 pass, 3 are permitted behaviours) and with the BACnet/SC
  hub cases.
- `LICENSE` contains only the AGPL-3.0 text, so that GitHub identifies the licence. The copyright line stays in
  `NOTICE`.
- The jars that you build contain `LICENSE` and `NOTICE` in `META-INF`.
- The README has a new structure and links to the other Monindo protocol libraries.
- The documentation names the repositories (`bacnet-java-common`, `bacnet-java-client`, `bacnet-java-server`). The Maven
  coordinates do not change.

## 0.1.0 - 2026-12-15

- First public release.
- A Device object, and analog, binary and multi-state input, output and value objects. You can add proprietary
  properties and object types.
- BACnet/IP (IPv4), BACnet/IPv6 and BACnet/SC, with the BACnet/SC hub function and direct connections.
- Read and write services with a 16-slot priority array, and COV notifications.
- File objects, trend logs, and event states set by the application or by the out-of-range algorithm.
- Optional storage, so that changes from clients survive a restart.
- Security: the server denies writes, device control, object management, file writes and alarm acknowledgements from the
  network until your application installs a policy for them.
