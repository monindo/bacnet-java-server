# Architecture

bacnet-java-server is the BACnet/IP server. It runs on bacnet-java-common's codecs, transport and transaction state
machine (see `bacnet-java-common/docs/explanation/architecture.md`, which also lists the modules and their exports).

## Layers

```
application ──► BACnetServer (API: objects, local commands, WritePolicy, write listener,  .server  exported
                   │           DeviceControlPolicy, reinitialize handler, time-sync listener,
                   │           ObjectManagement/FileWrite/AlarmAcknowledgement policies and listeners)
                   │
                   ▼
               DefaultBACnetServer ── one handler per service family (property, COV, discovery,
                   │                  device management, object management, file, alarm and event)
                   │                  RequestScheduler (bounded queue, request workers)
                   │                  ObjectDatabase (the objects and one lock) ── files, Trend Logs, events,
                   │                  object creation, Network Port
                   │                  CovEngine, SegmentSender, ResponseCache      .server.internal  internal
                   ▼
               bacnet-java-common: request decoders and ACK encoders per service family, codecs, transport, TSM
```

- **Node**: the server runs on a `BACnetNode`, its own or one [shared with a client](../how-to/run-on-a-node.md). The node holds the
  socket, the `TransactionManager` and the receive path. The server keeps its builder, limits and lifecycle.
- **Receive thread**: peer filter, BVLC/NPDU/APDU decoding, duplicate cache, request rate limit, then a bounded
  queue to the request **workers**. Who-Is and Who-Has are answered on the receive thread (I-Am rate limit);
  Segment-ACK and Abort go to `SegmentSender`; answers to the server's confirmed COV notifications go to the node's
  `TransactionManager`.
- **Order**: a request that asks a policy (a write, DeviceCommunicationControl, ReinitializeDevice, CreateObject,
  DeleteObject, AtomicWriteFile, AcknowledgeAlarm) runs in the order received from its peer. Such requests never take
  every worker, so a slow policy does not delay reads. `maxConcurrentRequests(1)` runs every request in arrival order.
- **Workers**: decode and execute RP, RPM, WP, WPM, SubscribeCOV(Property), DeviceCommunicationControl and
  ReinitializeDevice. Writes: `WritePolicy` first; with a `WriteHandler`, the same checks on a private copy of the
  object, then the handler, which the worker waits for; then `ObjectDatabase.write` (property, priority, datatype
  and range checks), then the audit event and the write listener on the callback executor. Listeners run one at a time, in order. Device management:
  `DeviceControlPolicy`, then the password, then the SimpleACK; the new communication state, or the reinitialize
  handler (on the callback executor), comes after the ACK. CreateObject, DeleteObject, AtomicWriteFile and
  AcknowledgeAlarm: their policy first (only the Device object's DeleteObject is refused before it), then the object database, then the audit event and the listener. ReadRange, AtomicReadFile and
  GetEventInformation are cut to the requester's answer budget (its max-APDU × the segments both sides accept);
  GetAlarmSummary and GetEnrollmentSummary are built from the event states the application set or the out-of-range
  algorithm computed. Any other service: Reject. `DecodeException`: Reject with its reason.
- **Communication state** (DeviceCommunicationControl): a volatile state read by the receive thread (DISABLED: drop
  everything but DCC and ReinitializeDevice, BVLC NAKs included) and by the initiation paths (COV notifications,
  I-Have); entering a disabled state fails the confirmed notifications in flight. A time duration is one timer on
  the scheduler, replaced by each request.
- **Time synchronisation**: decoded on the receive thread, never answered, handed to the optional listener on the
  callback executor.
- **Answers**: a ComplexACK that fits min(requester max APDU, 1476) goes out whole; otherwise `SegmentSender` sends it
  in segments if the requester accepts them and the segment count is allowed, else Abort. Answers are kept in the
  `ResponseCache` so a retransmission is answered again without executing twice. Segmented answers are not kept;
  `reexecuteSegmentedReads` lets a repeated read run again.
- **COV**: `ObjectDatabase` reports changes outside its lock; `CovEngine` compares with the COV increment (REAL) or
  any change, and with Status_Flags, then sends unconfirmed notifications or confirmed ones through the
  `TransactionManager`. A sweeper (1 s) expires subscriptions.


Only `com.monindo.protocol.bacnet.server` is exported by `module-info.java`; the module requires the common module
transitively. `ModuleDescriptorTest` fails the build if another package is exported or opened, or if the module
requires anything else.

## Threads and executors

| Thread | Owner | Purpose |
|---|---|---|
| receive thread (`bacnet-server-<n>`) | library | reads the socket; filtering, decoding, duplicate check, queueing; Who-Is and Who-Has |
| request workers (`bacnet-server-<n>`) | library | execute confirmed requests; `maxConcurrentRequests`, default 4 |
| scheduler | application if supplied, else one library daemon thread | segment and notification timeouts, subscription and duplicate-cache sweep, DeviceCommunicationControl time duration |
| state thread (`bacnet-server-<n>`) | library, only with a `stateStore` | calls `StateStore.commit`, one batch at a time |
| callback executor | application if supplied, else four library daemon threads | listeners (one at a time, in order), diagnostic events (one at a time, in order) |

`close()` shuts down only the executors the server created.

