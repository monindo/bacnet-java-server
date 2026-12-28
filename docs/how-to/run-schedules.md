# Run schedules

A Schedule object writes a value to other objects at the times that you give: a setpoint for the office hours, a pump for
the night. A Calendar object holds the special dates. The server executes both.

## 1. Add the objects that the schedule writes

```java
server.addObject(LocalObject.analogValue(1, "Setpoint").commandable()
        .relinquishDefault(new BACnetValue.Real(18f)).build());
```

An output is always commandable. Make a value `commandable()`, so that an operator can override the schedule at a more
urgent priority. A value that is only `writable()` also works: the last write wins.

## 2. Add a calendar

```java
BACnetValue.Date christmas = new BACnetValue.Date(BACnetValue.Date.UNSPECIFIED, 12, 25,
        BACnetValue.Date.UNSPECIFIED);                            // each year
server.addObject(LocalObject.calendar(1, "Holidays")
        .dateList(List.of(new CalendarEntry.OfDate(christmas))).build());
```

An entry is a date, a range of dates, or a week and a day of a month.

## 3. Add the schedule

```java
DailySchedule work = new DailySchedule(List.of(
        new TimeValue(new BACnetValue.Time(7, 0, 0, 0), new BACnetValue.Real(21f)),
        new TimeValue(new BACnetValue.Time(19, 0, 0, 0), BACnetValue.Null.INSTANCE)));
DailySchedule closed = new DailySchedule(List.of());
SpecialEvent holiday = new SpecialEvent(
        new SpecialEventPeriod.OfCalendarReference(ObjectIdentifier.of(ObjectType.CALENDAR, 1)),
        List.of(new TimeValue(new BACnetValue.Time(0, 0, 0, 0), new BACnetValue.Real(16f))),
        10);                                                      // 1 (first) to 16
server.addObject(LocalObject.schedule(1, "Office hours")
        .weeklySchedule(List.of(work, work, work, work, work, closed, closed))   // Monday first
        .exceptionSchedule(List.of(holiday))
        .scheduleTarget(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1))
        .priorityForWriting(Priority.of(14))
        .build());
```

- A value applies from its time until the next time of the same day. It does not continue after midnight: put a value at
  00:00 for the start of a day.
- `Null` means no value. The schedule then takes its default. The default is also `Null` unless you call
  `scheduleDefault(..)`: the schedule releases its priority, and the setpoint goes back to 18.
- On a holiday, the values of the calendar replace the values of the week.
- `effectivePeriod(..)` limits the schedule to some dates, such as the heating season.

## 4. Drive your process

The write listener and the write handler get only what the network writes. Install one more listener for the schedules:

```java
builder.scheduledWriteListener(w -> plc.apply(w.target().objectIdentifier(), w.value()));
```

`w.value()` is `Null` when the schedule releases its priority. For a commandable object, read the value that applies with
`server.presentValue(object)`. When `w.failure()` has a text, the member does not have the value: log it.

## 5. Let clients change the schedule

The server refuses every change by default. Permit the operator station:

```java
builder.writePolicy(WritePolicy.fromAddresses(operators))                 // a set of InetAddress
        .listElementPolicy(change -> trusted.contains(change.peer()));     // a set of BACnetAddress
```

- The write policy decides on the weekly schedule, the exceptions, the period, the default, the members, the priority, and
  the dates of a calendar.
- The list policy decides on AddListElement and RemoveListElement, for the members and the dates.
- A client that adds a member needs a second permission: the server asks the write policy about a write of this client to
  that member. A policy for one schedule does not open the other objects.
- A client cannot give a priority more urgent than the one that you gave. To permit more, call
  `highestPriorityForWriting(..)`.
- To keep the changes after a restart, use a [state store](persist-state.md).

Your application changes a schedule or a calendar with `setProperty`:

```java
server.setProperty(ObjectIdentifier.of(ObjectType.CALENDAR, 1), PropertyIdentifier.DATE_LIST,
        Datatypes.listOf(CalendarEntry.TYPE).encode(List.of(new CalendarEntry.OfDate(christmas))));
```

## 6. Write to another device

By default, a schedule writes objects of its own server only. To permit other devices:

```java
builder.allowRemoteScheduleTargets(true);
```

Each client that can write the member list can then make your server write to any device, with the address of your server.
Permit it only when you trust these clients.

The server finds the device with Who-Is. When the device does not answer, the server tries again each minute. When the
device refuses the value, the server does not try again until the value changes.

### If the device refuses the priority

A schedule always writes with a priority: `priorityForWriting(..)`, or 16. This is a rule of BACnet, and you cannot turn it
off. What the other device does depends on its object:

| Object on the other device | Result |
|---|---|
| Commandable: it has a `priority-array` | The write works. |
| Not commandable, on most devices | The write works. The device ignores the priority. |
| Not commandable, on some devices, for example devices built on BACnet4J | The device refuses each write with `property`/`write-access-denied`. |

In the last case, the Reliability of the schedule is `configuration-error`. The `SCHEDULED_WRITE_FAILED` diagnostic event
gives the error. Another priority does not help.

If you can change the other device, make its object commandable. If not, let your application send the value, without a
priority:

1. Add a local object, the relay, and make it the only target of the schedule:

```java
ObjectIdentifier relay = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 10);
server.addObject(LocalObject.analogValue(10, "Boiler setpoint relay").commandable().build());
server.addObject(LocalObject.schedule(2, "Boiler hours")
        .weeklySchedule(List.of(week, week, week, week, week, week, week))
        .scheduleDefault(new BACnetValue.Real(16f))      // never Null: the boiler cannot take it
        .scheduleTarget(relay)
        .build());
```

2. Send each value of the relay with a client. Add this to the listener of step 4: a server has one listener.

```java
builder.scheduledWriteListener(w -> {
    if (w.target().objectIdentifier().equals(relay) && w.failure().isEmpty()) {
        client.writeProperty(boiler, setpoint, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), w.value())
                .whenComplete((ok, failure) -> {
                    if (failure != null) {
                        log.accept("the boiler does not have " + w.value() + ": " + failure.getMessage());
                    }
                });
    }
});
```

`client` is a `BACnetClient` of [bacnet-java-client](https://github.com/monindo/bacnet-java-client). Give it another UDP port
than the server, and do not set `defaultWritePriority`. Call `client.connect()` before `server.start()`: the schedule writes
its value at the start.

- You do not need `allowRemoteScheduleTargets(true)`: the target is local.
- The server does not know if the boiler has the value. The Reliability of the schedule does not show a failure of your
  write, and the server does not repeat it. Repeat it in your application if the device can be off.
- The relay sends what the schedule writes, not the present value of the relay. Do not permit clients to write the relay.

## 7. Follow the time of the network

A schedule uses the clock and the time zone of the computer. To use another time zone:

```java
builder.clock(Clock.system(ZoneId.of("Europe/Paris")));
```

The server never sets a clock. If the computer has no correct time, give a `Clock` of your own, and correct it in the
`timeSyncListener`. Anybody on the network can send a time synchronization, so check the sender.

The value follows the clock within one second, also at midnight, at a change to daylight saving time and after a
correction. The server does not repeat the times that a correction skipped.

## 8. Check the schedule

| Reliability | Cause | What to do |
|---|---|---|
| `configuration-error` | a member does not exist, is not writable, refuses the value, or [refuses the priority](#if-the-device-refuses-the-priority); a calendar does not exist; the values have different datatypes | read the `SCHEDULED_WRITE_FAILED` [diagnostic event](../reference/api-overview.md#diagnostics): it names the member and the cause |
| `communication-failure` | another device does not answer, or DeviceCommunicationControl stopped the writes | look at the device and the network |

`server.statistics()` has the counters `scheduledWrites` and `scheduledWritesFailed`.

To stop a schedule for a time, call `server.setOutOfService(schedule, true)`. Its value then stays until you write one with
`updatePresentValue`, and the server writes that value to the members. It does not release the priority: write `Null` for
that.
