# bacnet-java-server documentation

Start with [the API page](bacnet/api.md): it shows how to build a server, publish objects and install the write
policy. Use [the configuration page](bacnet/configuration.md) for every builder setting, its default and its range,
and [the architecture page](bacnet/architecture.md) to understand the threads and the receive path.

| Page | Content |
|---|---|
| [bacnet/api.md](bacnet/api.md) | how to use the server API, with examples |
| [bacnet/configuration.md](bacnet/configuration.md) | builder settings and limits with defaults |
| [bacnet/persist-state.md](bacnet/persist-state.md) | keep changes from clients across restarts |
| [bacnet/add-proprietary-properties.md](bacnet/add-proprietary-properties.md) | publish proprietary properties and object types |
| [bacnet/handle-services.md](bacnet/handle-services.md) | list changes, messages and commands from clients |
| [bacnet/run-on-a-node.md](bacnet/run-on-a-node.md) | run the server and a client on one port |
| [bacnet/publish-devices-behind-a-gateway.md](bacnet/publish-devices-behind-a-gateway.md) | publish several devices behind one gateway node |
| [bacnet/report-a-protocol-anomaly.md](bacnet/report-a-protocol-anomaly.md) | log anomaly reports, send one to the maintainers |
| [bacnet/architecture.md](bacnet/architecture.md) | layers, receive path, threads |
| [bacnet/compatibility.md](bacnet/compatibility.md) | third-party clients tested, results by service |

Maintenance: each page describes the current code. Update a page when the public API, a default or a behaviour that
it describes changes. `DocsConsistencyTest` checks that every page is indexed here and that its links resolve.
