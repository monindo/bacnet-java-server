# Simulate a device from its EDE file

In this tutorial, you start a simulated boiler controller from a small EDE file. You find it and read it with a
BACnet client, and you see that the simulator refuses writes. Then you permit writes from your client. You write no
code.

## Before you start

You need:

- a computer with Java 21 or later and `curl`, for the simulator;
- a second computer, or a virtual machine, on the same network, with the command-line tools of the open-source BACnet
  Stack project: `bacwi`, `bacrp` and `bacwp`;
- a test network. Do not do this tutorial on a plant network: see [Security of the simulator](../explanation/simulator-security.md).

In this tutorial, the simulator computer has the address `192.0.2.30`, and the client computer has the address
`192.0.2.10`. Use the addresses of your computers.

## 1. Get the simulator

The simulator is in the `bacnet-server` jar. It also needs the `bacnet-common` jar of the same version.

1. Open a terminal on the simulator computer.
2. Set `VERSION` to the latest version of `bacnet-server`. The `<release>` element of
   https://maven.monindo.com/com/monindo/protocol/bacnet-server/maven-metadata.xml gives it.
3. Download the two jars into a directory `lib`:

```
VERSION=<latest version>
mkdir lib
curl -fsSLo lib/bacnet-common-$VERSION.jar \
    https://maven.monindo.com/com/monindo/protocol/bacnet-common/$VERSION/bacnet-common-$VERSION.jar
curl -fsSLo lib/bacnet-server-$VERSION.jar \
    https://maven.monindo.com/com/monindo/protocol/bacnet-server/$VERSION/bacnet-server-$VERSION.jar
```

## 2. Write the EDE file

An EDE file is a table with one row for each object of a device. This one describes device 6001: its Device object,
a supply temperature (analog input 1) and a mixing valve (analog output 1).

1. Make a directory `ede`.
2. Save this text as `ede/Demo_EDE.csv`:

```
# BACnet engineering data exchange (EDE) layout 2.3;;;;;;;;;;;;;;;;
PROJECT_NAME;Demo;;;;;;;;;;;;;;;
VERSION_OF_REFERENCEFILE;1;;;;;;;;;;;;;;;
TIMESTAMP_OF_LAST_CHANGE;2026-12-20;;;;;;;;;;;;;;;
AUTHOR_OF_LAST_CHANGE;Example;;;;;;;;;;;;;;;
VERSION_OF_LAYOUT;2.3;;;;;;;;;;;;;;;
#mandatory;mandatory;mandatory;mandatory;mandatory;optional;optional;optional;optional;optional;optional;optional;optional;optional;optional;optional;optional
#keyname;device obj.-instance;object-name;object-type;object-instance;description;present-value-default;min-present-value;max-present-value;settable;supports COV;hi-limit;low-limit;state-text-reference;unit-code;vendor-specific-address;notification-class
Boiler;6001;Demo boiler;8;6001;Boiler room;;;;N;N;;;;;;
Boiler.Supply;6001;Supply temperature;0;1;;55.5;0;120;N;;;;;;;
Boiler.Valve;6001;Mixing valve;1;1;;40;0;100;Y;;;;;;;
```

The prefix of the file name, `Demo`, is the name of the set. A full set can also have a state-text file, a unit file
and an object-type file with the same prefix. This tutorial does not need them.

## 3. Start the simulator

Run this command on the simulator computer:

```
java -p lib -m com.monindo.protocol.bacnet.server/com.monindo.protocol.bacnet.server.simulator.Simulator \
    --ede-dir ede --ede-prefix Demo --device 6001 --bind 192.0.2.30 2>&1
```

The simulator prints one line for each fact. The `event:` lines start with the time:

```
event: ... INFO STATE_CHANGED - server NEW -> RUNNING
start: bind 192.0.2.30, port 47808, broadcast of the interface
mode: device 6001
device 6001: 2 objects, 0 issues
writes: refused
running: stop with Ctrl+C
```

Device 6001 is now on the network, with two objects. Leave the simulator running.

## 4. Find the device

On the client computer, send a Who-Is for device 6001:

```
bacwi 6001
```

The simulated device answers with an I-Am:

```
;Device   MAC (hex)            SNET  SADR (hex)           APDU
;-------- -------------------- ----- -------------------- ----
  6001    C0:00:02:1E:BA:C0    0     00                   1476
;
; Total Devices: 1
```

The MAC is the address `192.0.2.30` and the port 47808, in hexadecimal.

## 5. Read a value

Read the Present_Value of the supply temperature:

```
bacrp 6001 analog-input 1 present-value
```

The answer is the present-value-default of the EDE file:

```
55.500000
```

## 6. Try to write

Command the mixing valve to 25 %, at priority 8:

```
bacwp 6001 analog-output 1 present-value 8 -1 4 25
```

The simulator refuses the write:

```
BACnet Error: security: write-access-denied
```

The simulator also prints an `event:` line with `WARNING WRITE_DENIED 192.0.2.10:47808`. By default, the simulator
refuses every write.

## 7. Permit writes from your client

1. On the simulator computer, press Ctrl+C. The simulator prints `stopped`.
2. Start it again, with the address of the client computer:

```
java -p lib -m com.monindo.protocol.bacnet.server/com.monindo.protocol.bacnet.server.simulator.Simulator \
    --ede-dir ede --ede-prefix Demo --device 6001 --bind 192.0.2.30 --allow-write 192.0.2.10 2>&1
```

The line `writes: permitted from 192.0.2.10` replaces `writes: refused`.

3. On the client computer, write again:

```
bacwp 6001 analog-output 1 present-value 8 -1 4 25
```

The simulator accepts the write:

```
WriteProperty Acknowledged!
```

4. Read the value back:

```
bacrp 6001 analog-output 1 present-value
```

```
25.000000
```

The simulator prints an `event:` line with `INFO WRITE_ACCEPTED 192.0.2.10:47808 analog-output,1 present-value @8`.

## 8. Stop the simulator

Press Ctrl+C on the simulator computer. The simulator closes the device and prints `stopped`.

The simulator did not keep the value 25. At the next start, the valve has the value of the file again, 40. To keep
accepted writes, use `--state-dir`.

## Next steps

- Publish every device of a set behind one gateway, change the inputs with a generator, or keep the writes across
  restarts: see [Simulator options](../reference/simulator-options.md).
- Understand what the simulator protects: see [Security of the simulator](../explanation/simulator-security.md).
- Load the objects of an EDE set in your own Java server: see
  [Load the objects of a device from an EDE file](../how-to/load-objects-from-an-ede-file.md).
