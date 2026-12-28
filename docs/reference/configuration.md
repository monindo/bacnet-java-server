# Configuration

## Builder (`BACnetServer.builder()`)

| Setting | Default | Range / notes |
|---|---|---|
| `device(int, String)` | **none: required** | instance 0..4194302, non-empty name |
| `vendor(int, String)` | **none: required** | identifier 0..65535 |
| `bindAddress(InetAddress)` / `bindAllInterfaces()` | **none: one is required** | IPv4, or an IPv6 address for BACnet/IPv6 (all interfaces is IPv4). A server bound to one address also receives the broadcasts of that interface (Who-Is, Who-Has), with a fixed port |
| `node(BACnetNode)` | none (the server builds its own) | share a [node](../how-to/run-on-a-node.md) with a client; excludes the binding (`secureConnect` included), identity, timer and thread settings |
| `port(int)` | 47808 | 0..65535 (0 = ephemeral, tests) |
| `broadcastAddress(InetAddress)` / `broadcastPort(int)` | directed broadcast of the bound interface / the local port (47808 if ephemeral) | destination of broadcast I-Am |
| `multicastGroup(InetAddress)` | `ff02::bac0` | BACnet/IPv6 only; `broadcastAddress` and `broadcastPort` are refused there |
| `apduTimeout(Duration)` / `retries(int)` / `segmentTimeout(Duration)` | 3 s / 3 / the APDU timeout | published in the Device object; used for segmented responses and confirmed notifications. The server waits four segment timeouts for the next segment of a segmented request |
| `writePolicy(WritePolicy)` | `WritePolicy.denyAll()` | **security default**: decides WriteProperty and WritePropertyMultiple |
| `stateStore(StateStore)` | none (nothing survives a restart) | a change from a client is answered only after the store committed it; see [keep changes across restarts](../how-to/persist-state.md) |
| `deviceProperty(PropertyIdentifier, BACnetValue)` | none | a read-only proprietary property of the Device object; see [proprietary properties](../how-to/add-proprietary-properties.md) |
| `writeHandler(WriteHandler)` | none (each permitted write is applied and answered at once) | carries out each permitted write before it is applied and answered; a refusal, a failure or no outcome within `maxWriteHandlerTime` gives an Error and changes nothing; asked on a request worker, which waits; not asked for the Device object and Network Ports (see [the API page](api-overview.md)) |
| `writeListener(Consumer<RemoteWrite>)` | none | called after each committed network write, on the callback executor |
| `deviceControlPolicy(DeviceControlPolicy)` | `DeviceControlPolicy.denyAll()` | **security default**: decides DeviceCommunicationControl and ReinitializeDevice |
| `deviceControlPassword(char[])` | none (a request password is then ignored) | 1..20 characters; copied; checked after the policy; overwritten on `close()` |
| `reinitializeHandler(Consumer<RemoteDeviceControl.Reinitialize>)` | none (ReinitializeDevice refused) | called after the SimpleACK, on the callback executor |
| `objectManagementPolicy(ObjectManagementPolicy)` | `ObjectManagementPolicy.denyAll()` | **security default**: decides CreateObject and DeleteObject (the Device object is never deleted) |
| `objectManagementListener(Consumer<RemoteObjectManagement>)` | none | called after each executed CreateObject (with the identifier created) and DeleteObject, on the callback executor |
| `fileWritePolicy(FileWritePolicy)` | `FileWritePolicy.denyAll()` | **security default**: decides AtomicWriteFile, and with the `writePolicy` a write of File_Size, which makes a file shorter |
| `fileWriteListener(Consumer<RemoteFileWrite>)` | none | called after each committed AtomicWriteFile or write of File_Size (no data, the new size as start position), on the callback executor |
| `alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy)` | `AlarmAcknowledgementPolicy.denyAll()` | **security default**: decides AcknowledgeAlarm |
| `alarmAcknowledgementListener(Consumer<RemoteAlarmAcknowledgement>)` | none | called after each applied AcknowledgeAlarm, on the callback executor |
| `listElementPolicy(ListElementPolicy)` | `ListElementPolicy.denyAll()` | **security default**: decides AddListElement and RemoveListElement |
| `allowBroadcastRecipients(boolean)` | `false` | **security default**: a broadcast address in a Recipient_List is refused; with `true`, each alarm can go to every device of a network. For the recipients of `timeMaster`, it applies to a client only |
| `allowRemoteScheduleTargets(boolean)` | `false` | **security default**: a member of a Schedule on another device is refused; with `true`, a client that can write the member list makes this server write to other devices. Some devices [refuse the priority](../how-to/run-schedules.md#if-the-device-refuses-the-priority) of these writes |
| `allowRemoteLogMembers(boolean)` | `false` | **security default**: a logged property of another device is refused; with `true`, a client that can write the members of a Trend Log Multiple makes this server read other devices; see [how to record trends](../how-to/record-trends.md) |
| `scheduledWriteListener(Consumer<ScheduledWrite>)` | none | called after each write of a Schedule and for each new failure, on the callback executor; see [how to run schedules](../how-to/run-schedules.md) |
| `timeMaster(TimeMaster)` | none (the server sends no time) | the server sends its time to other devices, and the Device object has the settings; a client can change them only with the policies above; see [how to send the time](../how-to/send-the-time.md) |
| `clock(Clock)` | the clock and the time zone of the computer | the time of the schedules, the logs, the events, the time master and the Device object; read at least once a second; must be thread-safe and must not block |
| `privateTransferHandler`, `textMessageHandler`, `lifeSafetyHandler`, `writeGroupListener`, `youAreListener`, `whoAmIListener`, `auditNotificationHandler`, `auditLogQueryHandler`, `authRequestHandler` | none (not executed) | see [how to handle services](../how-to/handle-services.md) |
| `timeSyncListener(Consumer<TimeSynchronization>)` | none (counted, discarded, not in Protocol_Services_Supported) | called on the callback executor; the server sets no clock |
| `peerFilter(Predicate<InetSocketAddress>)` | none (every source) | drops datagrams before decoding; a request through a router is also tested on its requester, and dropped when the requester is unknown (see `fromAddresses` in [the API page](api-overview.md)); a dropped request sent to the server alone raises `PEER_REFUSED`, once per peer and minute, and a dropped broadcast is only counted; runs on the receive thread and must not block; refused on a data link |
| `iAmReply(IAmReply)` | `BROADCAST` | `UNICAST` answers the requester only (both are conformant); a remote requester always gets a unicast answer |
| `announceOnStart(boolean)` | true | broadcast I-Am at `start()` |
| `modelName`, `description`, `location` | short defaults | Device properties, at most 256 characters |
| `firmwareRevision`, `applicationSoftwareVersion` | the library version | Device properties, at most 256 characters |
| `reexecuteSegmentedReads(boolean)` | false | what a [repeated long read](#repeated-long-reads) gets |
| `limits(ServerLimits)` | `ServerLimits.defaults()` | below |
| `callbackExecutor(Executor)` | four library daemon threads | not shut down by `close()` when supplied |
| `scheduler(ScheduledExecutorService)` | one library daemon thread | not shut down by `close()` when supplied |
| `threadFactory(ThreadFactory)` | daemon threads named `bacnet-server-<n>` | used for the receive thread, the request workers and library executors |
| `diagnosticListener(DiagnosticListener)` | `System.Logger` | |
| `anomalyReports(boolean)` | `false` | log a [report of each protocol anomaly](../how-to/report-a-protocol-anomaly.md); a node setting: refused with `node(..)` |
| `secureConnect(SecureConnect)` | none (BACnet/IP only) | the server's own BACnet/SC node: primary hub, optional failover hub (`failoverHub`), reconnect timers 2..300 s / 2..600 s (defaults 10 s / 600 s). Both hubs are tried in order, the primary again while on the failover |
| `hub(ScHub)` | none (no hub function) | requires `secureConnect`. `ScHub.builder(...)`: bind address and port, certificate, key and CA files, `maxConnections` (64), `idleClose` (600 s), `connectWait` (10 s), `maxBvlc` (8192). **Failover use:** no setting is needed for a failover hub. It forwards only between its own connections; the server's own node is one of them only while it is connected to this hub, so a failover hub whose node is on the primary hub does not bridge the two networks (`ServerSecureConnectTest`) |
| `directConnect(ScDirectAccept)` | none (no direct connections accepted) | requires `secureConnect`; independent of `hub`. `ScDirectAccept.builder(bind, port)`: `advertisedUris` (the `wss://` URIs returned to a node that asks for this one through the hub, at most 8, possibly none), `maxConnections` (16, 1..256), `connectWait` (10 s). The listener uses the node's credentials and the server's `peerFilter`; `dc.bsc.bacnet.org` only. The server then advertises "direct connections accepted". Initiating is a `SecureConnect` option (`directConnectInitiate`, `maxDirectConnections`, `directConnectIdleClose`, `directPeer`), off by default |
| `networkPort(ScNetworkPort)` | none (a B/IP-only server has no Network Port and no Device_UUID) | **required** with `secureConnect`, refused without it. `ScNetworkPort.builder(instance, name)`: `description`, `networkNumber` (1..65534; else 0 and UNKNOWN), `certificateFiles(first)` (four consecutive File instances: operational certificate, two issuer certificates, certificate signing request; each at most `certificateFileSize` 2048..65536, default 16384), `store(ScPortStore)`. The Network Port and its files are built in: outside `maxObjects`, never deleted or removed. Without a store the whole port is read-only; with one, the configurable properties (hub URIs, reconnect and heartbeat timers, direct and hub function enables) and the Command property accept writes only when the `WritePolicy` permits them (deny-all by default). Changes wait as pending (Changes_Pending) until ReinitializeDevice ACTIVATE_CHANGES or WARMSTART: `ScPortStore.activate(ScPortChanges)` runs first, then the `reinitializeHandler`; the application rebuilds the server. Commands: DISCARD_CHANGES, VALIDATE_CHANGES, and GENERATE_CSR_FILE when `ScPortStore.supportsCsr()` (PKCS #10 from the `ScCsrSigner` the store returns, a new key pair each time; the library never sees a private key). `BACnetServer.resetToFactoryDefaults()` wipes the certificate files, closes the server and calls `ScPortStore.erase()` |

## Repeated long reads

A request is repeated when it has the same peer address and port, invoke id, service and parameters as an earlier one.
This applies inside the duplicate window: APDU timeout × (retries + 1), 12 s by default. The server does not keep an
answer that it sent in segments.

| `reexecuteSegmentedReads` | A repeat after the segments are sent |
|---|---|
| `false` (default) | gets an Abort, usually out-of-resources. Nothing is executed |
| `true` | is executed again and answered, if it is one of the reads below |

The reads are ReadProperty, ReadPropertyMultiple, ReadRange, AtomicReadFile, GetEventInformation, GetAlarmSummary and
GetEnrollmentSummary. No other request is executed twice. The same rule applies to a long answer that the server
refused to send in segments.

Set `true` for a client that reuses an invoke id soon after a long read. Such a client otherwise sees its second read
fail.

**Security effect:** BACnet/IP source addresses can be forged. With `true`, each forged repeat can send a new
segmented answer to the forged address. Forged requests with new invoke ids can already do this. The request rate and
segmented response limits below apply in both cases.

## Limits (`ServerLimits.builder()`)

| Limit | Default | Effect when reached |
|---|---|---|
| `maxObjects` | 10000 | `addObject` throws `IllegalStateException`; CreateObject gets resources/no-space-for-object |
| `maxFileSize` | 1 MiB (0..64 MiB) | a File object with a larger maximum or content is refused by `addObject`; AtomicWriteFile past a file's maximum gets services/file-full |
| `maxLogBufferSize` | 10000 records (1..1000000) | a Trend Log, a Trend Log Multiple or an Event Log with a larger Buffer_Size is refused by `addObject` |
| `minLogIntervalSeconds` | 1 (1..86400) | a Trend Log or a Trend Log Multiple with a shorter Log_Interval is refused by `addObject`; a write of Log_Interval below it gets property/value-out-of-range |
| `maxLogMembers` | 32 (1..1000) | members of a Trend Log Multiple: a longer list gets Error resources/no-space-to-write-property; `addObject` refuses it. A log holds at most Buffer_Size × members values |
| `maxWriteHandlerTime` | 2 s (100 ms..60 s) | with a `writeHandler`: the longest wait for it; then Error device/operational-problem, and the write is never applied |
| `stateCommitTimeout` | 2 s (100 ms..60 s) | with a `stateStore`: a commit that takes longer is not answered; a request that waits longer for a busy store gets Error device/device-busy |
| `maxQueuedRequests` | 256 | request dropped (no answer, counted) |
| `maxConcurrentRequests` | 4 (1..64) | requests wait in the queue; with 1 they run one after the other |
| `maxRequestsPerSecond` | 1000 | request dropped (counted) |
| `maxErrorRepliesPerSecond` | 20 | Reject / Abort / NAK not sent |
| `maxIAmPerSecond` | 10 | Who-Is or Who-Has not answered, `RATE_LIMITED` event |
| `maxCovSubscriptions` / `maxCovSubscriptionsPerPeer` | 256 / 32 | Error resources/no-space-to-add-list-element |
| waiting confirmed notifications (not a setting) | 4096, or `maxCovSubscriptions` when larger; 64 per subscriber | notification counted in `covNotificationsFailed`; on a shared node, the bound of the node applies |
| `maxRecipientsPerClass` | 32 | a longer Recipient_List of a Notification Class or a forwarder, a longer Subscribed_Recipients, or a longer list of the time master: Error no-space-to-write-property or no-space-to-add-list-element; `addObject` refuses it |
| `maxPendingNotifications` | 1000, and as many forwarded ones | the oldest waiting event notification is dropped, counted in `eventNotificationsDropped`, with a `NOTIFICATION_UNDELIVERED` event |
| `maxNotificationsPerSecond` | 20 | for each recipient; more event notifications wait |
| `maxScheduleEntries` | 1000 (7..100000) | time values and special events of a Schedule together, or entries of a Date_List: a longer configuration gets Error resources/no-space-to-write-property or no-space-to-add-list-element; `addObject` refuses it |
| `maxScheduleTargets` | 32 (1..1000) | members of a Schedule: as above |
| `maxCovLifetime` | 24 h (8 h..30 days) | longer lifetime: Error services/value-out-of-range |
| `maxSegmentsPerResponse` | 64 (2, 4, 8, 16, 32, 64) | Abort buffer-overflow |
| `maxSegmentedResponses` / `maxSegmentedResponsesPerPeer` | 16 / 4 | Abort out-of-resources |
| `maxSegmentedRequests` / `maxSegmentedRequestsPerPeer` | 16 / 4 (0 = segmented requests off) | Abort out-of-resources |
| `maxSegmentsPerRequest` | 64 | Abort buffer-overflow |
| `maxListElements` | 1000 | Error no-space-to-add-list-element |
| `proposedWindowSize` | 16 | 1..127 |
| `duplicateCacheSize` | 512 | oldest entry evicted; 0 disables duplicate detection |
| `maxNestingDepth` / `maxDecodedValues` | 32 / 10000 | Reject |
| `maxDiagnosticEventsPerSecond` | 10 | counted in `eventsSuppressed` |

The defaults assume a segmented building-automation network. Tighten the limits for a larger or less trusted network.
