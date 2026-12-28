# Send the time to other devices

A controller without a correct clock runs its schedules at the wrong time. The server can send the time to these devices: at an
interval, at a fixed minute of the hour or of the day, or when you ask for it. BACnet calls this function the time master.

Give one time master to a network. Two of them can send different times.

## 1. Check the clock of your server

The server sends the time of its `clock`: by default, the clock and the time zone of the computer. Synchronize the computer
with a time server first. A wrong clock makes each recipient wrong.

If the computer has another time zone than the devices, give the zone:

```java
builder.clock(Clock.system(ZoneId.of("Europe/Paris")));
```

## 2. Choose the recipients

```java
Recipient controller = new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 5001));
builder.timeMaster(TimeMaster.builder()
        .utcRecipients(List.of(controller))                  // UTC
        .recipients(List.of(TimeMaster.LOCAL_BROADCAST))     // the local time, to the local network
        .interval(Duration.ofHours(1))
        .alignIntervals(Duration.ofMinutes(5))               // at 00:05, 01:05, 02:05
        .build());
```

- `recipients(..)` gets the local time of the server. Use it for devices in the same time zone.
- `utcRecipients(..)` gets UTC. Use it for a device that supports UTCTimeSynchronization and has a correct `UTC_Offset`.
- Put each device in one list only.
- The server finds the address of a device with Who-Is. An address also works: `new Recipient.OfAddress(..)`.

## 3. Choose the time

| You want | Settings |
|---|---|
| at the start, then every 6 hours | `interval(Duration.ofHours(6))` |
| each hour, on the hour | `interval(Duration.ofHours(1))` and `alignIntervals(Duration.ZERO)` |
| each night at 03:10 | `interval(Duration.ofDays(1))` and `alignIntervals(Duration.ofMinutes(190))` |
| only when the application asks | no `interval` |

An aligned interval must divide a day. The times are local times. Avoid a time between 01:00 and 03:00, when many zones change to
or from daylight saving time.

To send the time now, for example after a correction of the clock:

```java
server.sendTimeSynchronization();
```

## 4. Let a client change the settings

The Device object has the settings as properties: `Time_Synchronization_Recipients`, `UTC_Time_Synchronization_Recipients`,
`Time_Synchronization_Interval` (minutes), `Align_Intervals` and `Interval_Offset` (minutes). The server refuses each change by
default. Permit the operator station:

```java
builder.writePolicy(WritePolicy.fromAddresses(operators))                 // a set of InetAddress
        .listElementPolicy(change -> trusted.contains(change.peer()));     // a set of BACnetAddress
```

A client with this permission chooses who gets messages from your server. It cannot add a broadcast address, unless you call
`allowBroadcastRecipients(true)`. To keep the changes after a restart, use a [state store](persist-state.md).

Your application changes a setting with `setProperty`:

```java
server.setProperty(ObjectIdentifier.of(ObjectType.DEVICE, 1234),
        PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL, new BACnetValue.Unsigned(30));
```

## 5. Check that the devices follow

A recipient never answers. Read its `Local_Date` and `Local_Time` to see that it follows.

- `server.statistics()` has the counters `timeSynchronizationsSent` and `timeSynchronizationsFailed`.
- The [diagnostic event](../reference/api-overview.md#diagnostics) `TIME_SYNCHRONIZATION_UNDELIVERED` names a recipient whose
  address the server did not find in 30 seconds.
- While DeviceCommunicationControl stops the messages of the server, it sends no time. It continues at the next interval.

## Do not make a loop

Your server can also receive the time: see `timeSyncListener`. If it corrects its clock from the network and also sends the
time, a wrong clock can go from one device to the next. Take the time from one trusted device, and do not send it back to that
device. Anybody on the network can send a time synchronization, so check the sender.
