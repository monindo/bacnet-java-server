# Compatibility

The third-party BACnet clients that were tested against bacnet-java-server, and the result of a run of standard
test cases. The tests ran from 2026-12-05 to 2026-12-17 on the development code of that date. Version 0.1.0 was
released on 2026-12-15.

## Test conditions

- Each client runs unmodified, in a container, on an isolated network. The server runs in another container.
- The clients are software implementations. No physical controller or workstation was tested.
- For the tests, the server allows writes and device control. By default, it refuses them.

## Basic services, 2026-12-05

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

## Other services, 2026-12-13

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
   [`acceptNonStandardWriteGroup(true)`](handle-services.md#receive-writegroup-from-stacks-that-use-another-layout)
   accepts it.

## Standard test cases, 2026-12-14

A test tool of this project sends 148 standard test cases to the server: discovery, ReadProperty and
ReadPropertyMultiple, writes and the priority array, COV, object types, error answers, segmentation, device
management, other services, BACnet/IP and network messages. 145 pass. The other 3 show a behaviour that the standard permits:

| Test case | Behaviour of the server |
|---|---|
| A change of Present_Value is notified | The COV notification of a write goes out before the answer to that write. The standard permits both orders. |
| DeviceCommunicationControl disables the device | The server has a password, and the test case sends none. |
| What-Is-Network-Number | In this test, the node of the server has no configured network number and is not a gateway, so it does not answer. The standard requires this. |

On 2026-12-13, the BACnet/SC hub function of the server passed the 38 hub test cases of the same tool: connection
rules, certificate checks, TLS version, heartbeat and disconnect.

## Virtual devices behind a gateway, 2026-12-17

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

## Legend

| Value | Meaning |
|---|---|
| Yes | Every tested operation works |
| Partial | Some tested operations work; the note gives the cause |
| – | Not tested |

These projects are independent of this one. The versions are the tested ones.
