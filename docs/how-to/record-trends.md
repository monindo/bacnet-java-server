# Record trends

A Trend Log object keeps the history of one value. A Trend Log Multiple object keeps the history of several values with one
time for each record. The server fills both, and clients read them with ReadRange.

## 1. Record a value at an interval

```java
ObjectIdentifier temperature = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
server.addObject(LocalObject.analogInput(1, "Room temperature").units(62).build());   // 62: degrees Celsius
server.addObject(LocalObject.trendLog(1, "Temperature history")
        .logDeviceObjectProperty(temperature, PropertyIdentifier.PRESENT_VALUE)
        .logInterval(Duration.ofMinutes(5))
        .alignIntervals(Duration.ZERO)     // at 10:00, 10:05, 10:10
        .bufferSize(2_016)                 // 7 days
        .build());
```

When the buffer is full, the oldest record goes. To keep the oldest records instead, call `stopWhenFull()`.

## 2. Record each change

For a value that changes at times that you do not know, record the changes:

```java
server.addObject(LocalObject.trendLog(2, "Temperature changes")
        .logDeviceObjectProperty(temperature, PropertyIdentifier.PRESENT_VALUE)
        .logChanges(0.5f)                  // each 0.5 degrees
        .build());
```

`logChanges()` without a value uses the `covIncrement` of the object. A change of the status flags is also a record. The
property must be on your server.

## 3. Record several values together

```java
ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
server.addObject(LocalObject.analogValue(1, "Setpoint").writable().build());
server.addObject(LocalObject.trendLogMultiple(1, "Room history")
        .logMember(temperature, PropertyIdentifier.PRESENT_VALUE)
        .logMember(setpoint, PropertyIdentifier.PRESENT_VALUE)
        .logInterval(Duration.ofMinutes(15))
        .bufferSize(2_880)                 // 30 days
        .build());
```

A member that the server cannot read has an error at its position. The other members keep their values.

## 4. Record on demand

Leave out `logInterval` and `logChanges`. The log then takes a sample when a client writes TRUE to Trigger. Your application
can add a record at any time:

```java
server.logRecord(ObjectIdentifier.of(ObjectType.TREND_LOG_MULTIPLE, 1), Instant.now(),
        List.of(new BACnetValue.Real(20.5f), new BACnetValue.Real(21f)));     // one value for each member
```

## 5. Let clients change a log

The server refuses every change by default. Permit the operator station:

```java
builder.writePolicy(WritePolicy.fromAddresses(operators));                    // a set of InetAddress
```

- A client can then stop a log, empty it, and change its interval, its size and its times.
- A client can also change the members of a Trend Log Multiple, and make it polled or triggered. New members empty the log.
- To keep the changes and the records after a restart, use a [state store](persist-state.md).

## 6. Record values of other devices

By default, a log reads objects of its own server only. To permit other devices:

```java
builder.allowRemoteLogMembers(true);
```

Each client that can write the members of a Trend Log Multiple can then make your server read any device, with the address
of your server. Permit it only when you trust these clients.

Then give the device of the property:

```java
server.addObject(LocalObject.trendLog(3, "Outside air")
        .logDeviceObjectProperty(new DeviceObjectPropertyReference(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 7),
                PropertyIdentifier.PRESENT_VALUE, Optional.empty(),
                Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 5001))))
        .logInterval(Duration.ofMinutes(10))
        .build());
```

The server finds the device with Who-Is and reads the property with ReadProperty. It waits 5 seconds. Use an interval that is
longer than this time.

## 7. Find why a value is missing

| Record | Cause | What to do |
|---|---|---|
| error `object` / `unknown-object` | the logged object does not exist | correct the member, or add the object |
| error `property` / `invalid-data-type` | the property is not a number, a state, a set of bits or `Null` | log another property |
| error `communication` / `unknown-device` | no device answered Who-Is with this instance | look at the network and at the device instance |
| error `communication` / `timeout` | the device did not answer in 5 seconds, or DeviceCommunicationControl stopped the server | look at the device |
| `log-disabled` | Enable is FALSE | write TRUE to Enable |
| `buffer-purged` | a client emptied the log, or changed its members or its size | none |
| `log-interrupted` | the server restarted | none |

A Trend Log adds one failure for a series of samples that fail. A Trend Log Multiple adds each record.
