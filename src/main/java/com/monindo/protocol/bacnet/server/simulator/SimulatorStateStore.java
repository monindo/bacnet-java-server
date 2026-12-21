package com.monindo.protocol.bacnet.server.simulator;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.StoredState;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps the stored states of one device in one file, {@code <instance>.state}. A commit writes a temporary file,
 * forces it to disk, then renames it over the file, so the file holds the states before or after a batch, never a part.
 *
 * <p>The file is bounded: at most {@value #MAX_BYTES} bytes and {@value #MAX_ENTRIES} states. A larger file, or one
 * that is cut short, is refused at load; a commit that would pass a bound applies nothing. The file is not encrypted
 * and not authenticated. Thread-safe.
 */
final class SimulatorStateStore implements StateStore {

    /** The largest file. */
    static final int MAX_BYTES = 1 << 20;
    /** The largest number of states. */
    static final int MAX_ENTRIES = 10_000;
    /** The first four octets of a file: "BSS1". */
    static final int MAGIC = 0x4253_5331;

    private final String name;
    private final Path file;
    private final Path temporary;
    private final Map<ObjectIdentifier, byte[]> states = new LinkedHashMap<>();

    /**
     * Makes the store of one device.
     *
     * @param directory the directory of the state files
     * @param instance  the device instance, which names the file
     */
    SimulatorStateStore(Path directory, int instance) {
        this.name = instance + ".state";
        this.file = directory.resolve(name);
        this.temporary = directory.resolve(name + ".tmp");
    }

    /**
     * The file of the store.
     *
     * @return {@code <directory>/<instance>.state}
     */
    Path file() {
        return file;
    }

    @Override
    public synchronized List<StoredState> load() throws IOException {
        states.clear();
        byte[] content;
        try {
            if (Files.size(file) > MAX_BYTES) {
                throw new IOException("state file " + name + " is larger than " + MAX_BYTES + " bytes");
            }
            content = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return List.of();
        }
        states.putAll(decode(content));
        List<StoredState> result = new ArrayList<>();
        states.forEach((object, state) -> result.add(new StoredState(object, state)));
        return result;
    }

    @Override
    public synchronized void commit(StateBatch batch) throws IOException {
        Map<ObjectIdentifier, byte[]> next = new LinkedHashMap<>(states);
        batch.removes().forEach(next::remove);
        for (StoredState s : batch.saves()) {
            next.put(s.object(), s.state());
        }
        byte[] content = encode(next);
        try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining()) {
                out.write(buffer);
            }
            out.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        states.clear();
        states.putAll(next);
    }

    @Override
    public synchronized void erase() throws IOException {
        states.clear();
        Files.deleteIfExists(file);
        Files.deleteIfExists(temporary);
    }

    /** The file content: the magic, the count, then each state as object, length and octets. */
    private static byte[] encode(Map<ObjectIdentifier, byte[]> states) throws IOException {
        if (states.size() > MAX_ENTRIES) {
            throw new IOException("more than " + MAX_ENTRIES + " states");
        }
        long size = 8;
        for (byte[] state : states.values()) {
            size += 8L + state.length;
        }
        if (size > MAX_BYTES) {
            throw new IOException("the states need more than " + MAX_BYTES + " bytes");
        }
        ByteBuffer out = ByteBuffer.allocate((int) size);
        out.putInt(MAGIC).putInt(states.size());
        states.forEach((object, state) -> out.putInt(object.encoded()).putInt(state.length).put(state));
        return out.array();
    }

    private Map<ObjectIdentifier, byte[]> decode(byte[] content) throws IOException {
        Map<ObjectIdentifier, byte[]> result = new LinkedHashMap<>();
        ByteBuffer in = ByteBuffer.wrap(content);
        try {
            if (in.getInt() != MAGIC) {
                throw damaged("is not a state file");
            }
            int count = in.getInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw damaged("holds more than " + MAX_ENTRIES + " states");
            }
            for (int i = 0; i < count; i++) {
                ObjectIdentifier object = ObjectIdentifier.fromEncoded(in.getInt());
                int length = in.getInt();
                if (length < 0 || length > in.remaining()) {
                    throw damaged("is cut short");
                }
                byte[] state = new byte[length];
                in.get(state);
                if (result.put(object, state) != null) {
                    throw damaged("holds an object twice");
                }
            }
        } catch (BufferUnderflowException e) {
            throw damaged("is cut short");
        }
        if (in.hasRemaining()) {
            throw damaged("has octets after its last state");
        }
        return result;
    }

    private IOException damaged(String what) {
        return new IOException("state file " + name + " " + what);
    }
}
