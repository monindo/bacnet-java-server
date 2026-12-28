# Collect events from other devices

Other devices can send their alarms to your server. The server can keep them in an Event Log, and pass them on with a
Notification Forwarder. Without one of these objects, the server refuses event notifications.

## Know the risk

BACnet/IP does not authenticate the sender. A host that reaches the server can send a false alarm, which the server
then records or passes on. Accept only the devices that you know:

```java
builder.peerFilter(devices::contains);                        // a set of InetSocketAddress
```

The filter applies to every request, not only to events. It does not stop a host that uses a false address. For
that, use BACnet/SC or protect the network.

## Record the events

```java
server.addObject(LocalObject.eventLog(1, "Site events").bufferSize(2000).build());
```

- The log keeps the events that other devices send, and the events of this server. For the events of this server only,
  call `localEventsOnly()`.
- When the log is full, the oldest record goes. With `stopWhenFull()`, the log stops instead.
- A client reads Log_Buffer with ReadRange. With a [write policy](../reference/api-overview.md), it can write Enable, Stop_When_Full,
  Buffer_Size, Start_Time and Stop_Time, and purge the log with 0 in Record_Count.
- One record uses up to about 1500 octets of memory. With a
  [state store](persist-state.md), the newest records stay after a restart. Without one, the log is then empty.

To tell a supervisor that the log fills up, watch it with an Event Enrollment. This one sends a notification after each
100 new records:

```java
server.addObject(LocalObject.eventEnrollment(1, "Site events ready")
        .eventReporting(LocalObject.EventReporting.alarm(1, EventType.BUFFER_READY, 200))
        .monitors(ObjectIdentifier.of(ObjectType.EVENT_LOG, 1), PropertyIdentifier.LOG_BUFFER)
        .eventParameters(new EventParameter.OfBufferReady(new BufferReadyParameter(100, 0)))
        .build());
```

Do not give two logs an enrollment of 1 record each: each notification is then a new event for the other log.

## Forward the events

With a forwarder, each device needs one recipient only: your server. The forwarder has the list of the operator
stations.

```java
server.addObject(LocalObject.notificationForwarder(1, "Alarm forwarder")
        .recipients(List.of(supervisor))                      // a Destination, as for a Notification Class
        .build());
```

1. Put the permanent recipients in `recipients`. [Send alarm notifications](send-alarm-notifications.md) shows how to
   make a `Destination`.
2. To let operator stations subscribe for a time, permit AddListElement on Subscribed_Recipients with a
   `ListElementPolicy`. A subscription lasts 1 to 10080 minutes. The station adds itself again before the end.
3. To forward the alarms of this server too, add its own Device object to the recipients of its Notification Class.

The forwarder changes the process identifier only. The recipient sees the device that detected the alarm, and
acknowledges the alarm at that device.

To forward less:

| Setting | Effect |
|---|---|
| `processIdentifierFilter(5)` | only the notifications that were sent to process 5 |
| `localEventsOnly()` | only the events of this server |
| Port_Filter, from the network | on a gateway: port 1 is the BACnet/IP network, port 2 is the virtual network |
| Out_Of_Service, or `setOutOfService` | nothing |

## Prevent loops

- A notification that came as a global broadcast is not forwarded. One that came as a local broadcast does not go back to
  that network.
- The forwarder refuses a global broadcast and its own server as recipients.
- The server does not forward the same notification twice within 10 seconds. Two forwarders that send to each other thus stop.
  A `NOTIFICATION_UNDELIVERED` event tells you: correct one of the two lists.

Forwarded notifications have a queue of their own. A flood of them does not remove an alarm of this server.
