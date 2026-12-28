# Documentation of bacnet-java-server

Start with [Make your first server](tutorials/first-server.md). Then use the how-to guides for a task, the reference
for exact names and defaults, and the explanation to understand the design.

## Tutorials

| Page | Content |
|---|---|
| [Make your first server](tutorials/first-server.md) | Give a temperature, see a refused write, then permit writes to one valve |
| [Simulate a device from its EDE file](tutorials/simulate-a-device-from-its-ede-file.md) | First steps with the device simulator: start a device from an EDE file, read it, write to it |

## How-to guides

| Page | Content |
|---|---|
| [Send alarm notifications](how-to/send-alarm-notifications.md) | Detect alarms and send them to recipients |
| [Collect events from other devices](how-to/collect-events-from-other-devices.md) | Record the events of other devices and pass them on |
| [Run schedules](how-to/run-schedules.md) | Write values at given times and on special dates |
| [Record trends](how-to/record-trends.md) | Keep a history of values that clients can read |
| [Send the time to other devices](how-to/send-the-time.md) | Keep the clocks of other devices correct |
| [Keep changes across restarts](how-to/persist-state.md) | Keep changes from clients across restarts |
| [Add proprietary properties and objects](how-to/add-proprietary-properties.md) | Publish proprietary properties and object types |
| [Handle list changes, messages and commands](how-to/handle-services.md) | List changes, messages and commands from clients |
| [Run the server and a client on one port](how-to/run-on-a-node.md) | Run the server and a client on one port |
| [Publish several devices behind one gateway](how-to/publish-devices-behind-a-gateway.md) | Publish several devices behind one gateway node |
| [Load the objects of a device from an EDE file](how-to/load-objects-from-an-ede-file.md) | Load the objects of one device, or of a gateway, from an EDE file set |
| [Report a protocol anomaly](how-to/report-a-protocol-anomaly.md) | Log anomaly reports, send one to the maintainers |

## Reference

| Page | Content |
|---|---|
| [API](reference/api-overview.md) | Use the server API, with examples |
| [Configuration](reference/configuration.md) | Builder settings and limits with defaults |
| [Simulator options](reference/simulator-options.md) | Every option of the device simulator, its output and its exit status |
| [Compatibility](reference/compatibility.md) | Third-party clients tested, results by service |

## Explanation

| Page | Content |
|---|---|
| [Security of the simulator](explanation/simulator-security.md) | Why the simulator belongs on a test network, and what `--allow-write` protects |
| [Architecture](explanation/architecture.md) | Layers, receive path, threads |

## Maintenance

Each page describes the current code. Update a page when the public API, a default or a behaviour that it describes
changes. `DocsConsistencyTest` checks that every page is in this index and that its links resolve.
