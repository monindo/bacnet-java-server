# Keep changes across restarts

By default, a server keeps everything in memory. After a restart it has the values that your application configured.
Give the server a `StateStore` to keep what changed after that.

## 1. Write a store

The store has three methods:

- `load()` returns every stored state.
- `commit(StateBatch)` applies a batch. It applies all of the batch or nothing. The data is on disk when it returns.
- `erase()` removes every stored state.

This store keeps all states in one file. It writes a new file, forces it to disk, then renames it over the old one.

```java
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.StoredState;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class FileStateStore implements StateStore {

    private final Path file;
    private final Path temporary;
    private final Map<ObjectIdentifier, byte[]> states = new LinkedHashMap<>();

    public FileStateStore(Path file) {
        this.file = file.toAbsolutePath();
        this.temporary = this.file.resolveSibling(this.file.getFileName() + ".tmp");
    }

    @Override
    public synchronized List<StoredState> load() throws IOException {
        states.clear();
        if (Files.exists(file)) {
            try (InputStream bytes = Files.newInputStream(file); DataInputStream in = new DataInputStream(bytes)) {
                for (int left = in.readInt(); left > 0; left--) {
                    ObjectIdentifier object = ObjectIdentifier.fromEncoded(in.readInt());
                    int length = in.readInt();
                    byte[] state = in.readNBytes(length);
                    if (state.length != length) {
                        throw new EOFException("state file is cut short");
                    }
                    states.put(object, state);
                }
            }
        }
        List<StoredState> result = new ArrayList<>();
        states.forEach((object, state) -> result.add(new StoredState(object, state)));
        return result;
    }

    @Override
    public synchronized void commit(StateBatch batch) throws IOException {
        Map<ObjectIdentifier, byte[]> next = new LinkedHashMap<>(states);
        batch.removes().forEach(next::remove);
        batch.saves().forEach(s -> next.put(s.object(), s.state()));
        write(next);
        states.clear();
        states.putAll(next);
    }

    @Override
    public synchronized void erase() throws IOException {
        Files.deleteIfExists(temporary);
        Files.deleteIfExists(file);
        states.clear();
    }

    private void write(Map<ObjectIdentifier, byte[]> content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(content.size());
        for (Map.Entry<ObjectIdentifier, byte[]> e : content.entrySet()) {
            out.writeInt(e.getKey().encoded());
            out.writeInt(e.getValue().length);
            out.write(e.getValue());
        }
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        // Makes the rename durable. Remove these lines on Windows, which cannot open a directory.
        try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        }
    }
}
```

This store writes the whole file for each change. If your files or your object list are large, use a database with
transactions instead.

## 2. Give the store to the server

```java
BACnetServer server = BACnetServer.builder()
        .device(1234, "Gateway")
        .vendor(999, "Example")
        .bindAllInterfaces()
        .stateStore(new FileStateStore(Path.of("/var/lib/gateway/bacnet.state")))
        .anomalyReports(true)
        .build();
server.addObject(LocalObject.analogValue(1, "Setpoint").writable().presentValue(21f).build());
server.start(); // loads the stored changes into the objects
```

1. Add every object before `start()`. The server leaves out the state of an object that does not exist at that time.
2. Read the values after `start()`, then drive your process from them.
3. Handle a failure of `start()`. It throws `UncheckedIOException` when the store cannot be loaded.

A store does not permit any write. Network writes stay refused until you install a
[write policy](../reference/api-overview.md).

## 3. Protect the file

The library does not encrypt or sign the stored states. A person who can change the file can command your points at
the next start.

1. Give access to the directory to the account of the server only.
2. Protect the file also because it holds the addresses of the alarm recipients.
3. Do not publish secrets in a File object.

The store never receives a password.

## 4. Monitor the store

Watch `server.statistics().stateStoreFailures()`. It counts commits that failed or took too long, and states that the
server left out at start.

## What the server stores

The server stores what changed after configuration:

- commands and written values, `Out_Of_Service`, and writable event settings;
- recipient lists, with the addresses of the recipients;
- event states, their time stamps and their acknowledgements;
- the settings and subscriptions of a Notification Forwarder;
- the settings of a Schedule and the dates of a Calendar;
- the recipients and the interval of the time master;
- the settings of an Event Log, a Trend Log or a Trend Log Multiple, and its newest records, at most 256 KiB for each log;
- writable proprietary properties and lists;
- the content of writable files;
- objects that clients created, and the deletion of objects;
- `Database_Revision`.

It does not store measured input values, reliability, COV subscriptions, or the Network Port.
Your application supplies those again. For the Network Port, use `ScPortStore`.

After a restart, an alarm of an input stays as it was until you give the first value with `updatePresentValue`. An object
that was in `fault` stays in `fault` until you call `setReliability`. The server sends no notification again for an alarm
that it stored.

A Schedule calculates its value again after a restart, and writes it to its members. While it is out of service, it keeps the
value that was written. The server leaves out a stored member that your application does not permit any more.

New records of an Event Log are written at most once a second, those of the Trend Logs once a minute, and both at
`close()`. After a restart, a log that is enabled gets a `log-interrupted` record. The records and `Total_Record_Count` go
on from there. If your application gives other members to a Trend Log Multiple, the server leaves out its stored records: they
belong to the old members. A crash can lose the records of the last second, or of the last minute for a Trend Log.

If your application gives old records to a Trend Log before `start()`, it can continue to do so: the server does not add a
record again when the store has one with the same time and value.

Version 0.2.0 and earlier do not read a state that contains an event state, a schedule or a Trend Log Multiple. If you go back to one of them, it leaves out
the stored state of these objects.

## What clients see

The server answers a change only after `commit` returns. One request is one batch.

| Store | Answer to the client |
|---|---|
| `commit` returns | the normal acknowledgement |
| `commit` throws | Error `device` / `operational-problem`; nothing changes |
| the store is busy too long | Error `device` / `device-busy`; nothing changes |
| `commit` takes longer than `stateCommitTimeout` (2 s) | no answer |

After a timeout, the server waits for the store. If the commit then succeeds, the server applies the change. It also
sends the acknowledgement if the client can still be waiting for it. If the commit fails, nothing changes.

`WritePropertyMultiple` stores the writes that succeed before the first refused one. A write to the Network Port
splits such a request into parts that are stored one after the other.

Your own calls, for example `updatePresentValue` or `command`, never wait for the store. The server writes their
changes within about one second. A call that you make while a client request is stored wins over that request.
`close()` writes the pending changes first.

To erase the stored state, call `server.resetToFactoryDefaults()`. It also closes the server.
