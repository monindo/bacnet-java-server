# How to handle list changes, messages and commands

The server executes none of these services until you install a policy or a handler. Without one, the request gets a
refusal.

## Let clients change lists

```java
builder.listElementPolicy(change -> trusted.contains(change.peer()));
```

The property must be a writable list. A `WritePolicy` does not permit list changes. Your write listener gets each
change.

## Handle messages and commands

| Builder method | Service | Your handler returns |
|---|---|---|
| `privateTransferHandler` | PrivateTransfer | the result, or empty to refuse |
| `textMessageHandler` | TextMessage | `true` to accept |
| `lifeSafetyHandler` | LifeSafetyOperation | `true` to accept |
| `writeGroupListener` | WriteGroup | nothing |
| `whoAmIListener` | Who-Am-I | nothing |
| `youAreListener` | You-Are for your vendor and model | nothing |
| `auditNotificationHandler` | audit notifications | nothing |
| `auditLogQueryHandler` | AuditLogQuery | the answer, or empty to refuse |
| `authRequestHandler` | AuthRequest | the answer, or empty to refuse |

```java
builder.textMessageHandler(request -> {
    log(request.request().message().text());
    return true;
});
```

A handler runs on a request worker. Make it thread-safe. The server writes no object and changes no identity by itself.

## Receive WriteGroup from stacks that use another layout

Some stacks send WriteGroup in another layout than the one of the standard, for example bacnet-stack and BACnet4J.
The server drops such a request. It raises a `MALFORMED_DATAGRAM` event that names the layout. To accept it:

```java
builder.writeGroupListener(listener).acceptNonStandardWriteGroup(true);
```

- Your listener gets the same `WriteGroupRequest` for all layouts.
- Each request accepted in another layout raises a `NON_STANDARD_ENCODING` event with the peer and the layout.
- Leave the option off when all your devices follow the standard.

## Ask for a device identity

Call `server.sendWhoAmI(serialNumber)` after `start()`. Install a `youAreListener` to receive the answer.

## Assign a device identity

Install a `whoAmIListener`. Answer with `broadcastYouAre` when you know the serial number:

```java
builder.whoAmIListener(request -> found.add(request.request()));
// later, on your own thread
WhoAmIRequest device = found.take();
server.broadcastYouAre(new YouAreRequest(device.vendorId(), device.modelName(), device.serialNumber(),
        Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 1234)), Optional.empty()));
```

- Anyone on the network can send Who-Am-I. Check the serial number before you assign an identity.
- The server sends nothing while communication is disabled.

The source of a request is not authenticated on BACnet/IP. Check it in your policy or handler.
