# Security of the simulator

The device simulator is a test tool. It answers every BACnet/IP client that can reach it. This page explains what
it protects, what it does not protect, and why you run it on a test network only. The options are in
[Simulator options](../reference/simulator-options.md).

## BACnet/IP has no authentication

A BACnet/IP device cannot know who sends a request. Each host that can send UDP datagrams to the port of the
simulator can discover its devices and read every object. The simulator adds no password or encryption.

Run the simulator on a network that only your test equipment uses: a separate switch, a VLAN or a virtual network.
Do not run it on a plant network, for three reasons:

- The devices of the set become visible to every BACnet client of that network, including the supervisory system.
- A simulated device with the instance of a real device causes a conflict. Clients can then send their requests to the
  wrong device.
- A simulated device answers as a real device does. An operator can take its values for real measurements.

Choose the bind address with care. `--bind` has no default. `--bind 0.0.0.0` makes the simulator reachable from each
network of the computer.

## What `--allow-write` protects

Without `--allow-write`, the simulator refuses every write. With it, the simulator accepts writes from the listed
IPv4 addresses only.

The simulator decides on the source address of the UDP datagram. That address is not proof of the sender: a host on
the same network can send a datagram with the address of another host. Use `--allow-write` to keep your test tools
apart, not to stop an attacker.

A client behind a BACnet router is refused, even when its address is listed. The router hides the address of the
client from the simulator.

The simulator refuses the other changes from the network in all cases: device communication control,
reinitialization, object creation and deletion, file writes, list changes and alarm acknowledgements.

## The state files

With `--state-dir`, the simulator keeps the accepted writes in one file for each device. The files are not encrypted
and not signed. A person who can change a file can set the commanded values of the device at its next start.

Give the directory to the user who runs the simulator only. The simulator refuses a file that is damaged or larger
than 1 MiB, and then does not start.

## The EDE set

The simulator reads the set as data. No row or column of the set runs code. The texts of the set, such as names and
descriptions, never go to the output, so you can share the output in a bug report.

The simulator limits the size of the set: the size of each file, the number of rows, the number of devices
(`--max-devices`) and the number of rows of one device (`--max-objects`). It checks the limits before it publishes
anything.

## Reports of protocol anomalies

The simulator logs a report when a client sends a frame that it cannot decode. A report holds the frame without its
passwords, keys and texts, and with other addresses in place of the real ones. The simulator sends the report nowhere:
you decide if you send it. See [Report a protocol anomaly](../how-to/report-a-protocol-anomaly.md).
