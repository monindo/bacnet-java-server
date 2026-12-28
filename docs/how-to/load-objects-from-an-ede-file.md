# Load the objects of a device from an EDE file

Use this guide when an EDE file set describes the objects that a server must publish. Examples: a stand-in for a
device that is not installed yet, a test bench, or the copy of a site from a set that a client collected.

The EDE files, and how to read and write them, are described in the EDE pages of bacnet-java-common. The table of
the columns that the server keeps is in the Javadoc of `EdeImport`.

## Read the set

```java
EdeSet set = Ede.readSet(Path.of("/etc/plant/ede"), "Plant", EdeReadOptions.of(StandardCharsets.UTF_8));
```

1. Put the four files of the set in one directory, for example `Plant_EDE.csv` and `Plant_StateTexts.csv`.
2. Give the directory, the prefix of the file names and the character set of the files.

The values of the server come only from the set. No row or column of the set runs code.

## Load one device

```java
EdeDevice boiler = EdeImport.device(set, 6001, EdeImportOptions.DEFAULT);
BACnetServer server = BACnetServer.builder()
        .bindAddress(InetAddress.getByName("192.0.2.30"))
        .device(boiler.instance(), boiler.name().orElse("Boiler"))
        .vendor(999, "Example")
        .build();
boiler.objects().forEach(server::addObject);
server.start();
```

1. Give the device instance of the rows to load. The set can hold more devices.
2. Give the server the instance and the name of the device. The name comes from the Device row of the set. When the
   set has no Device row, give your own name.
3. Add each object to the server, then start it.

The first Present_Value of each object is the present-value-default column. Without it, the value is 0, inactive
or state 1. An analog object whose range excludes 0 starts at its minimum. To change the value, call
`updatePresentValue(..)` or `command(..)` on the server, as for any object.

## Load each device of a set behind a gateway

```java
for (EdeDevice d : EdeImport.devices(set, EdeImportOptions.DEFAULT)) {
    BACnetNode node = BACnetNode.builder()
            .virtualNetwork(virtual)
            .device(d.instance(), d.name().orElse("device " + d.instance()))
            .vendor(999, "Example")
            .build();
    BACnetServer server = BACnetServer.builder()
            .node(node)
            .build();
    d.objects().forEach(server::addObject);
    server.start();
}
```

1. Start the gateway first. See [publish several devices behind one gateway](publish-devices-behind-a-gateway.md).
2. Load every device of the set. The list has one entry for each device instance, in the order of the set.
3. Make one node and one server for each device, as for any virtual device.

Keep each node and each server, and close them when the application stops.

## Read the report

```java
for (EdeImportIssue issue : boiler.issues()) {
    log.log(System.Logger.Level.WARNING, "EDE row not kept: " + issue);
}
```

The import skips a row or a column that the server cannot keep, and reports it. An issue gives the device, the
object, the column and the reason. It never holds text of the set, so you can log it.

| Reason | What the import did |
|---|---|
| `UNSUPPORTED_TYPE` | skipped the row: the server cannot make an object of this type from the set, for example a Schedule |
| `NOT_FOR_THIS_TYPE` | ignored the column: the object type has no such property, for example units on a binary input |
| `NOT_KEPT` | ignored the column: the server does not follow it, for example settable `Y` on an input |
| `INVALID_VALUE` | ignored the column, or skipped the row for a bad name: the value is empty, too long or out of range |
| `DUPLICATE_NAME` | skipped the row: another object of the device has the same name |
| `NO_STATES` | skipped the row: a multi-state row has no state texts, so its number of states is unknown |

## Refuse a set that the server cannot keep completely

```java
try {
    EdeImport.device(set, 6001, EdeImportOptions.DEFAULT.withStrict(true));
} catch (EdeImportException e) {
    log.log(System.Logger.Level.ERROR, "EDE set refused: " + e.getMessage());
}
```

A strict import throws at the first issue, and gives no objects. `e.issue()` gives that issue.

## Limit the size of a set

```java
EdeImportOptions bounded = EdeImportOptions.DEFAULT.withBounds(50, 2000);
```

1. Give the largest number of devices in the set.
2. Give the largest number of rows of one device, without its Device row.

The import checks the whole set before it makes an object. A set that is too large throws `EdeImportException`. By
default, a set can have 1000 devices and 10000 rows for each device.

## Make alarms from the limits

```java
EdeImportOptions alarms = EdeImportOptions.DEFAULT.withEventPriority(100);
```

An analog row with hi-limit, low-limit and notification-class then gets the out-of-range algorithm and alarm
reporting, at this priority. The server shows the alarm in Event_State and in the alarm summaries. To send
notifications, add the Notification Class objects of the set: see
[Send alarm notifications](send-alarm-notifications.md). Without this option, the import ignores these three columns and reports them.

## Allow writes

```java
BACnetServer server = BACnetServer.builder()
        .bindAddress(InetAddress.getByName("192.0.2.30"))
        .device(boiler.instance(), boiler.name().orElse("Boiler"))
        .vendor(999, "Example")
        .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))
        .build();
```

An import installs no policy. The server refuses every write until you give it a write policy. The settable column
gives the access of each object:

- `Y`: the object is commandable, with a priority array.
- Empty: a value object is writable, without a priority array.
- `N`: the object is read-only. The server refuses a write to it, whatever the policy.

Outputs are always commandable, and inputs are always read-only.

## Connect the objects to your data

```java
for (Map.Entry<ObjectIdentifier, EdePoint> row : boiler.points().entrySet()) {
    row.getValue().vendorAddress().ifPresent(address -> plc.bind(address, row.getKey()));
}
```

The keyname and the vendor-specific address are not BACnet properties. The import keeps them in `points()`, with
the row of each object. Use them to connect each object to the data of your application.

## Check the result

1. Read the Object_List of each device from a BACnet client.
2. Find each object of the set, except the rows in the report.
3. Optional: collect the set again with the `EdeCollector` of bacnet-java-client, and compare it with the loaded set.
   A value object with settable `N` comes back with an empty settable column: a client cannot see that a value
   object is read-only.
