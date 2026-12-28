# Send alarm notifications

The server can detect an alarm, send a notification to each recipient, and record who acknowledged it. You need three
things: a Notification Class, an object with an alarm, and a recipient.

## 1. Add a Notification Class

The Notification Class holds the priorities, the acknowledgement rule and the recipient list. Its number is its
instance.

```java
server.addObject(LocalObject.notificationClass(1, "Critical alarms")
        .priorities(40, 60, 200)                                  // to offnormal, to fault, to normal: 0 is the highest
        .ackRequired(new EventTransitions(true, true, false))     // the same order
        .build());
```

An object can name a class that does not exist. The server then keeps the event state, and sends nothing.

## 2. Add an alarm to a point

```java
server.addObject(LocalObject.analogInput(2, "Supply temperature").presentValue(20f)
        .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100))
        .outOfRange(new LocalObject.OutOfRange(80f, 5f, 1f, true, true, 10))   // high, low, deadband, both on, 10 s
        .build());
```

The first argument of `alarm` is the number of the Notification Class. The priority and the acknowledgement rule of the
class replace the ones that you give here.

| Object | Method | Alarm when |
|---|---|---|
| analog | `outOfRange(OutOfRange)` | the value is above the high limit or below the low limit |
| binary or multi-state input or value | `changeOfState(ChangeOfState)` | the value is one of the alarm values |
| binary or multi-state output | `commandFailure(seconds)` | the feedback differs from the command |
| any of them | none of these methods | your application calls `setEventState` |

- `timeDelayNormal(seconds)` gives another delay for the return to normal.
- For `commandFailure`, give the state of the equipment with `server.updateFeedbackValue(object, value)`.
- For a fault, call `server.setReliability(object, reliability)`. The object goes to `fault`, and back to `normal` with
  0. Its alarm does not change during the fault.

## 3. Watch a property of another object

Use an Event Enrollment for a second limit on a point, or for an object that has no alarm of its own.

```java
ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 2);
server.addObject(LocalObject.eventEnrollment(1, "Supply temperature, first warning")
        .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 150))
        .monitors(supply, PropertyIdentifier.PRESENT_VALUE)
        .eventParameters(new EventParameter.OfOutOfRange(new OutOfRangeParameter(0, 10f, 70f, 1f)))
        .build());
```

1. Add the monitored object first.
2. Choose the algorithm with the type of `EventParameter`: change of bit string, change of state, change of value,
   command failure, floating limit, out of range, unsigned range, change of character string, change of status flags or
   buffer ready.
3. If necessary, add `faultParameters(..)`.

The monitored object must be in the same server. If the property does not exist or has another datatype, the
Reliability of the enrollment is `configuration-error`, and its state is `fault`.

## 4. Add the recipients

Give the recipients that you know in the configuration:

```java
Destination supervisor = new Destination(
        new DaysOfWeek(true, true, true, true, true, true, true),
        new BACnetValue.Time(0, 0, 0, 0), new BACnetValue.Time(23, 59, 59, 99),
        new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 5000)),
        1, true, EventTransitions.ALL);                           // process identifier, confirmed, transitions

server.addObject(LocalObject.notificationClass(1, "Critical alarms").priorities(40, 60, 200)
        .recipients(List.of(supervisor)).build());
```

Or let a supervisor add itself. Permit it, and permit its acknowledgements:

```java
builder.listElementPolicy(change -> trusted.contains(change.peer()))     // a set of BACnetAddress
        .writePolicy(WritePolicy.fromAddresses(supervisors))              // a set of InetAddress
        .alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.fromAddresses(supervisors));
```

Without these policies, the server refuses each change. Permit only the changes that you need: this `writePolicy` permits
every write from these addresses.

- A recipient is a device or an address. For a device, the server asks for the address with Who-Is.
- The server refuses a multicast address, its own address, and a broadcast. Its own Device object stands for its
  [Notification Forwarder](collect-events-from-other-devices.md). To permit a broadcast, call
  `allowBroadcastRecipients(true)`. Each alarm then goes to every device of the network.
- A recipient list survives a restart only with a [state store](persist-state.md).
- An alarm that the server finds before `start()` is sent when the server starts.

## 5. Tell something that is not an alarm

An alert is a message without a state: a filter was changed, a report is ready. Your application issues it.

```java
server.addObject(LocalObject.alertEnrollment(1, "Maintenance messages")
        .eventReporting(LocalObject.EventReporting.alerts(1, 200)).build());

server.issueAlert(ObjectIdentifier.of(ObjectType.ALERT_ENROLLMENT, 1),
        supply,                                                   // the object that the alert is about
        12,                                                       // your number for this type of alert
        List.of(new ExtendedNotificationParameter.OfUnsigned(3)));
```

The recipients of the Notification Class receive it. Nobody acknowledges an alert, and it is not sent again. Give the
meaning of your numbers to the people who configure the recipients: the standard does not define them.

## 6. Check the delivery

A `NOTIFICATION_UNDELIVERED` [diagnostic event](../reference/api-overview.md) tells you about each notification that did not reach a
recipient. Its detail names the object, the recipient and the cause:

| Cause | What to do |
|---|---|
| no address found | start the recipient, or give its address in place of its device number |
| not acknowledged | look at the recipient and the network; the detail says if the recipient refused the notification |
| too many notifications wait | find the source of the burst, or raise `maxPendingNotifications` |
| communication is disabled | a client sent DeviceCommunicationControl |
| longer than one APDU | shorten the texts and values in the notification |
| no Notification Forwarder | the class names this server: add a forwarder, or remove this recipient |

A recipient does not confirm an unconfirmed notification, so its loss on the network gives no event.

The counters are in `server.statistics()`:

| Counter | Meaning |
|---|---|
| `eventNotificationsSent` | notifications sent, one for each recipient |
| `eventNotificationsFailed` | confirmed notifications that a recipient refused or did not acknowledge |
| `eventNotificationsDropped` | notifications not sent: no address found for the recipient, too many waited, or DeviceCommunicationControl stopped them |

A notification that failed or was dropped is not sent again later. The alarm stays in the event state, and a supervisor finds it with
GetEventInformation. The [limits](../reference/configuration.md) give the size of the queue and the rate for each
recipient.

BACnet/IP does not authenticate the sender of a message. A host that uses the address or the device number of a
recipient can receive its alarms or acknowledge them. Use BACnet/SC, or protect the network.
