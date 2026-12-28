# Compatibility

The third-party BACnet clients that were tested against bacnet-java-server, and the result of a run of standard test
cases. The tests ran on 2026-12-28. Each section gives its date and its version.

## Test conditions

- Each client runs unmodified, in a container, on an isolated network. The server runs in another container.
- The clients are software implementations. No physical controller or workstation was tested.
- For the tests, the server allows writes and device control. By default, it refuses them. The tests of objects
  loaded from an EDE file keep the default. The tests of the device simulator use its own options only.

## Basic services, 2026-12-28

Version 0.2.1.

| Client | Discovery | Read | Write with priority, relinquish | Refused write | Unknown object and property |
|---|---|---|---|---|---|
| bacnet-stack 1.8.0-rc4, command-line tools | Yes | Yes | Yes | Yes | Yes |
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes | Yes | Yes | Yes | Yes |
| BACpypes3 0.1.1 (1) | Yes | Partial (2) | Yes | Yes | Yes |
| PLC4X PLC4Go (8bac91b) (1) | Yes | Partial (3) | Yes | Yes | Partial (4) |

For each result, the same client gets the same outcome from at least one other server of the test: bacnet-stack,
BACnet4J or BACpypes3.

1. BACnet4J, BACpypes3 and PLC4Go are libraries. Each runs through a small test program that uses only its public
   API.
2. With BACpypes3, the read of Status_Flags gives no output.
3. PLC4Go cannot read Status_Flags.
4. PLC4Go waits until its timeout for the answer to an unknown property.

## Other services, 2026-12-28

Version 0.2.1.

| Client | Services | Result |
|---|---|---|
| BACnet4J 7.0.0-SNAPSHOT (1) | TextMessage, LifeSafetyOperation, AddListElement, RemoveListElement, SubscribeCOVPropertyMultiple, PrivateTransfer | Partial (5) |
| BACnet4J 7.0.0-SNAPSHOT (1) | Segmented WritePropertyMultiple (600 writes), segmented AtomicWriteFile (10240 octets, read back intact) | Yes |
| BACpypes3 0.1.1 (1) | TextMessage, PrivateTransfer, LifeSafetyOperation, AddListElement, RemoveListElement (also of a missing element), SubscribeCOVPropertyMultiple, segmented WritePropertyMultiple (600 writes), segmented AtomicWriteFile (10240 octets, read back intact): 10 tests | Yes |
| bacnet-stack 1.8.0-rc4, command-line tools | ConfirmedPrivateTransfer, UnconfirmedPrivateTransfer, AddListElement, RemoveListElement, You-Are | Yes |
| bacnet-stack 1.8.0-rc4, command-line tools | WriteGroup | Yes, with a setting (6) |
| bacnet-stack 1.8.0-rc4, device without identity | Who-Am-I from the device, You-Are from the server | Yes |

5. A PrivateTransfer with one primitive parameter is rejected: BACnet4J encodes that parameter without the enclosing
   tags. PrivateTransfer with a constructed parameter passes.
6. bacnet-stack sends WriteGroup in another layout than the standard one. The server drops it by default.
   [`acceptNonStandardWriteGroup(true)`](../how-to/handle-services.md#receive-writegroup-from-stacks-that-use-another-layout)
   accepts it.

## Alarm notifications, 2026-12-28

Version 0.2.1.

Each recipient adds itself to the recipient list, receives a confirmed alarm notification, acknowledges the alarm, and
receives the acknowledgement notification and the return to normal.

| Recipient | Add and remove itself | Alarm | Acknowledge | Acknowledgement notification | Return to normal |
|---|---|---|---|---|---|
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes | Yes | Yes | Yes | Yes |
| BACpypes3 0.1.1 (1) | Yes | Yes | Yes | Yes | Yes |

Then it subscribes to the Notification Forwarder of the server, receives an alarm and an alert through it, and reads
the Event Log with ReadRange.

| Recipient | Subscribe and unsubscribe | Forwarded alarm | Forwarded alert | Read the Event Log |
|---|---|---|---|---|
| BACnet4J 7.0.0-SNAPSHOT | Yes | Yes | Yes | Yes |
| BACpypes3 0.1.1 | Yes | Yes | Yes | Yes |

A test tool of this project runs 22 test cases of alarms: recipients, filters, limits, delays, acknowledgements,
summaries, the Event Log, the forwarder and alerts. 20 pass. In the other 2, the server does not do what the test case
expects:

| Test case | Behaviour of the server |
|---|---|
| A broadcast recipient | The server refuses the broadcast recipient and keeps the earlier recipient, which then receives the alarm. The test case expects no notification. |
| A fault, through a write of Reliability | Reliability is not writable from the network, so the test case makes no fault. The application sets it with `setReliability`. |


## Schedules, trend logs and time, 2026-12-28

Version 0.2.1.

BACpypes3 0.1.1 wrote a weekly schedule and an exception for a calendar, added a date to the calendar, and gave the
schedule two targets: an object of the server, then an object of a bacnet-stack 1.8.0-rc4 device. Each target got the
values.

BACpypes3 0.1.1 then gave a Trend Log Multiple two members, an object of the server and an object of the same
bacnet-stack device, and wrote Trigger. The record had the two values. It also read a record that a Trend Log made at
a change of value.

BACpypes3 0.1.1 also wrote the recipients and the interval of the time master, and received the local time and UTC.
The server then set the clock of a bacnet-stack device. With empty lists, it sent no more.

A test tool of this project runs 32 test cases of schedules, trend logs and time: dates, transitions, exceptions,
midnight, clock changes, daylight saving time, restarts, refused configurations, writes to another device, polled,
triggered and change-of-value logs, and the time master. 30 pass. The other 2:

| Test case | Behaviour of the server |
|---|---|
| A date range in a Calendar whose first or last date is only partly specified | The server refuses it with value-out-of-range. An end of a range is a complete date, or it is open. |
| What a Schedule keeps after a restart | The tested server has no state store, so its schedule starts again with the configured content. With a state store, the server keeps the changes. |

## Standard test cases, 2026-12-28

Version 0.2.1.

A test tool of this project sends 148 standard test cases to the server: discovery, ReadProperty and
ReadPropertyMultiple, writes and the priority array, COV, object types, error answers, segmentation, device
management, other services, BACnet/IP and network messages. 145 pass. The other 3 show a behaviour that the standard
permits:

| Test case | Behaviour of the server |
|---|---|
| A change of Present_Value is notified | The COV notification of a write goes out before the answer to that write. The standard permits both orders. |
| DeviceCommunicationControl disables the device | The server has a password, and the test case sends none. |
| What-Is-Network-Number | In this test, the node of the server has no configured network number and is not a gateway, so it does not answer. The standard requires this. |

On 2026-12-28, the BACnet/SC hub function of the server passed the 38 hub test cases of the same tool: connection
rules, certificate checks, TLS version, heartbeat and disconnect.

## Virtual devices behind a gateway, 2026-12-28

Version 0.2.1.

One gateway node (Device 4100 on network 100) routes to a virtual network (2001) with three virtual devices, 5001 to
5003. A write policy allows writes on 5001; 5002 and 5003 keep the default. Each client ran twice: on network 100,
and on network 300, behind a bacnet-stack router.

| Client | Discovery | Read | Write, allowed by the policy | Write, default | COV |
|---|---|---|---|---|---|
| bacnet-stack 1.8.0-rc4, command-line tools | Yes | Yes | Yes | Yes (refused) | Yes, confirmed and unconfirmed (7) |
| BACpypes3 0.1.1 (1) | Yes | Yes | Yes | Yes (refused) | Yes, confirmed |
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes | Yes | Yes | Yes (refused) | Yes, confirmed (8) |

The same suite of test cases as above, adapted to virtual devices, passed on network 100 (22 test cases) and behind
the router (the 12 that can pass a router).

7. The tools take the routing options (`--dnet`, `--dadr`, `--mac`) before the other arguments. `bacscov` finds the
   device with a Who-Is.
8. On network 100, BACnet4J reached the virtual devices only while the bacnet-stack router was stopped. That router
   also announces network 2001 on network 100, so BACnet4J sends its requests to the router. The router sends them
   back onto network 100, and the gateway discards a message that comes back to its own network. Behind the router,
   BACnet4J passed.

## Objects loaded from an EDE file, 2026-12-28

Version 0.2.1.

A server loads one device of an EDE file set that this project wrote: nine objects, analog, binary and multi-state.
A gateway loads the two devices of the same set as virtual devices. The set also has two rows that the server cannot
keep, a Schedule and a multi-state value without state texts: the import skips and reports them. No write policy is
installed. Each client reads the objects at their addresses and compares each answer with the set: names,
descriptions, units, ranges, relinquish defaults and state texts.

| Client | One device | Behind the gateway | Skipped rows are unknown objects | Write (refused) |
|---|---|---|---|---|
| bacnet-stack 1.8.0-rc4, command-line tools | Yes (9) | Yes (9) | Yes | Yes |
| BACpypes3 0.1.1 (1) | Yes | Yes | Yes | Yes |
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes | Yes | Yes | Yes |

The same suite of test cases as above, adapted to a server loaded from an EDE file, passed on the server (7 test
cases) and on the gateway (8).

Copy of a third-party device: the `EdeCollector` of bacnet-java-client reads a bacnet-stack server (72 objects) and a
BACpypes3 server (12 objects) into EDE file sets. The server loads each set as a new device, with another instance
and name. Each client then reads the source and the copy, and compares them property by property for each object
that the server loaded: name, description, units, ranges, priority array, relinquish default and state texts.

| Client | Copy of the bacnet-stack server (9 objects) | Copy of the BACpypes3 server (7 objects) |
|---|---|---|
| bacnet-stack 1.8.0-rc4, command-line tools | Yes (10) | Yes (11) |
| BACpypes3 0.1.1 (1) | Yes (10) | Yes (11) |
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes (10) | Yes (11) |

9. These tools show each octet of a text that is not printable ASCII as `.`. The server sends the correct text.
10. Each object of the source has an empty Description, and the copy has none: an EDE file cannot tell them apart.
    The other object types of the source, for example Trend Log and Schedule, are not in the copy: an EDE file does
    not carry their content.
11. The three multi-state objects of the source have no State_Text, so the file does not give their number of
    states. The server does not load them, and reports them.

## Device simulator, 2026-12-28

Version 0.2.1.

The [device simulator](simulator-options.md) runs in a container, as a user runs it, with the EDE file set of the
section above. One simulator publishes device 6001. Another publishes both devices of the set behind a gateway
(Device 4301, virtual network 2102). Both permit writes from the address of the bacnet-stack tools only
(`--allow-write`). Each client reads the objects and compares each answer with the set, as above.

| Client | One device | Behind the gateway | Write |
|---|---|---|---|
| bacnet-stack 1.8.0-rc4, command-line tools | Yes (9) | Yes (9) | Yes: accepted from the allowed address, read back, then relinquished |
| BACpypes3 0.1.1 (1) | Yes | Yes | Yes (refused) |
| BACnet4J 7.0.0-SNAPSHOT (1) | Yes | Yes | Yes (refused) |

The test cases of objects loaded from an EDE file passed on the simulator (7 test cases) and on its gateway (8). The
test cases of virtual devices passed on its gateway (20 of 22), with two exceptions by design (12):

12. The simulator has one write list for all its devices, so the test case that permits writes on one virtual device
    only does not apply. The simulator refuses DeviceCommunicationControl on every device, so the test case of
    device control gets an error.

## Legend

| Value | Meaning |
|---|---|
| Yes | Every tested operation works |
| Partial | Some tested operations work; the note gives the cause |
| – | Not tested |

These projects are independent of this one. The versions are the tested ones.
