# Simulator options

The device simulator publishes the devices of an EDE file set on BACnet/IP. It is a program in the `bacnet-server`
jar. To learn to use it, see [Simulate a device from its EDE file](../tutorials/simulate-a-device-from-its-ede-file.md). For its
security limits, see [Security of the simulator](../explanation/simulator-security.md).

## Command

```
java -p <dir> -m com.monindo.protocol.bacnet.server/com.monindo.protocol.bacnet.server.simulator.Simulator <options>
```

`<dir>` holds `bacnet-common-<version>.jar` and `bacnet-server-<version>.jar`, of the same version. The simulator needs
Java 21 or later.

Each option is `--name value`, or `--name` alone for a flag. Give each option once. Only `--allow-write` can be
repeated.

## Options of the set

| Option | Value | Default | Description |
|---|---|---|---|
| `--ede-dir` | a directory | required | The directory of the EDE files. |
| `--ede-prefix` | 1 to 128 characters | required | The prefix of the file names: `<prefix>_EDE.csv`, `<prefix>_StateTexts.csv`, `<prefix>_Units.csv`, `<prefix>_ObjTypes.csv`. Only the EDE file is required. |
| `--charset` | a Java character set name | `UTF-8` | The character set of the files, for example `windows-1252`. |
| `--strict` | flag | off | Refuse the set at the first row or column that the server cannot keep. Without it, the simulator skips that row or column and prints an `issue:` line. |
| `--max-devices` | 1 to 1000 | 1000 | The largest number of devices in the set. A larger set is refused. |
| `--max-objects` | 1 to 10000 | 10000 | The largest number of rows of one device, without its Device row. A larger set is refused. |

The rows that become objects, and the columns that the simulator keeps, are the same as for
[loading the objects of a device from an EDE file](../how-to/load-objects-from-an-ede-file.md).

## Options of the network

| Option | Value | Default | Description |
|---|---|---|---|
| `--bind` | an IPv4 address of the computer, or `0.0.0.0` | required | The local address. `0.0.0.0` binds all interfaces, and then needs `--broadcast`. |
| `--port` | 0 to 65535 | 47808 | The UDP port. With 0, the system chooses a free port, and the simulator receives no broadcast. |
| `--broadcast` | an IPv4 address | the directed broadcast address of the interface | The address of the local broadcasts, such as the I-Am at the start. |

A simulator bound to one address also receives the broadcasts of its interface (Who-Is, Who-Has).

## Options of one device

| Option | Value | Default | Description |
|---|---|---|---|
| `--device` | 0 to 4194302 | | The device instance of the rows to publish. |
| `--name` | 1 to 256 characters | the object-name of the Device row | The device name. Required when the set has no Device row for the device. |

## Options of a gateway

With these options, every device of the set becomes a virtual device behind one gateway device. BACnet clients reach
the devices through the gateway, as through a BACnet router.

| Option | Value | Default | Description |
|---|---|---|---|
| `--gateway` | 0 to 4194302 | | The instance of the gateway device. It must not be a device of the set. |
| `--gateway-name` | 1 to 256 characters | `EDE gateway` | The name of the gateway device. |
| `--network` | 1 to 65534 | required with `--gateway` | The number of the BACnet network of the gateway. |
| `--virtual-network` | 1 to 65534 | required with `--gateway` | The number of the network of the devices. It must be different from `--network` and free on your site. |

Each virtual device has the name of its Device row. A device without a Device row is named `device <instance>`. Its
MAC address on the virtual network is its instance, in 3 octets.

Give one of `--device` and `--gateway`. `--name` does not go with `--gateway`. `--gateway-name`, `--network` and
`--virtual-network` do not go with `--device`.

## Options of the behaviour

| Option | Value | Default | Description |
|---|---|---|---|
| `--allow-write` | an IPv4 address; at most 32 | none: every write is refused | Permit WriteProperty and WritePropertyMultiple from this address. Repeat the option for more addresses. |
| `--vendor-id` | 0 to 65535 | 999 | The Vendor_Identifier of each device. |
| `--generator` | `ramp` or `walk` | none: the values stay as in the set | Change the Present_Value of each analog input at each period. |
| `--period` | 1 to 3600 seconds | 5 | The time between two values of the generator. Only with `--generator`. |
| `--seed` | a 64-bit integer | 1 | The start of the random sequence of `walk`. The same seed gives the same values. Only with `--generator`. |
| `--state-dir` | an existing directory | none: nothing is kept | Keep the accepted writes across restarts, in one file for each device: `<dir>/<instance>.state`. |
| `--help` | flag | | Print the options and start nothing. |

The settable column of the set still decides which objects a client can write: an input is read-only, an output is
commandable, and a value object is commandable (`Y`), writable (empty) or read-only (`N`).

The simulator refuses every other change from the network, with no option to permit it: device communication
control, reinitialization, object creation and deletion, file writes, list changes and alarm acknowledgements.

### Generators

The range of an analog input is its Min_Pres_Value and Max_Pres_Value, from the set. Without them, it is 0 to 100.
The first value is the value of the set, moved into the range.

| Generator | At each period |
|---|---|
| `ramp` | Add 1 % of the range. After the maximum, go back to the minimum. |
| `walk` | Add a random step from -1 % to +1 % of the range. Stay in the range. |

While a client holds an analog input out of service, the input keeps the value that the client wrote. Generated
values are not kept in the state files.

### Each device

| Property | Value |
|---|---|
| Object_Name | the name of the Device row, `--name`, or `device <instance>` |
| Description | the description of the Device row, if there is one |
| Vendor_Identifier | `--vendor-id` |
| Vendor_Name | `Simulator` |
| Model_Name | `EDE simulator` |

## Output

The simulator writes one line for each fact to standard output. No line holds the text of the set: names,
descriptions and state texts stay out of the output.

| Line | When |
|---|---|
| `warning: <reason> at row <n>, column <n>` | the reader accepted something unusual in the files, such as a keyname used twice |
| `start: bind <address>, port <port>, broadcast <address>` | the sockets are open |
| `mode: device <instance>` or `mode: gateway <instance> on network <n>, devices on virtual network <m>` | at the start |
| `issue: device <instance>, <object>, column <n>: <reason>` | a row or a column of the set is not kept; the reasons are in [loading the objects of a device from an EDE file](../how-to/load-objects-from-an-ede-file.md#read-the-report) |
| `device <instance>: <n> objects, <n> issues` | for each device; in a gateway, also `no Device row: named "device <instance>"` |
| `writes: refused` or `writes: permitted from <addresses>` | at the start |
| `state: <directory>` | with `--state-dir` |
| `generator: <kind> on <n> analog inputs, every <s> s` | with `--generator` |
| `running: stop with Ctrl+C` | the simulator is ready |
| `event: <time> <level> <kind> <peer> <detail>` | a diagnostic event of a device or of the gateway, for example `WRITE_DENIED` for a refused write |
| `stopped` | the simulator closed its devices |

Reports of protocol anomalies go to standard error, through the `System.Logger` named
`com.monindo.protocol.bacnet.anomaly`. To keep both streams in one log, add `2>&1` to the command. See
[Report a protocol anomaly](../how-to/report-a-protocol-anomaly.md).

## Stop and exit status

Press Ctrl+C, or send the signal `TERM`. The simulator closes its devices and prints `stopped`.

| Exit status | Meaning |
|---|---|
| 0 | `--help` printed the options. |
| 1 | The simulator did not start. Java prints one line: `Exception in thread "main"`, the class `SimulatorException` and the cause. |
| 130 or 143 | The simulator stopped on Ctrl+C (signal `INT`) or on the signal `TERM`. |

The causes of exit status 1:

- an unknown option, a missing or bad value, or options that do not go together;
- the set cannot be read, is refused by `--strict`, or exceeds `--max-devices` or `--max-objects`;
- the device is not in the set, or the gateway instance is a device of the set;
- `--state-dir` is not a directory, or a state file is damaged or larger than 1 MiB;
- the address cannot be bound, for example because another program uses the port.

The simulator does not change or erase a damaged state file. Remove the file to start without the kept writes.
