package com.monindo.protocol.bacnet.server.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StoredState;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The state file of one device: a round trip, an atomic replace, and the refusal of a damaged or large file. */
class SimulatorStateStoreTest {

    private static final ObjectIdentifier A = ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1);
    private static final ObjectIdentifier B = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 2);

    @TempDir
    Path dir;

    private static StateBatch saves(StoredState... states) {
        return new StateBatch(List.of(states), Set.of());
    }

    private void write(ByteBuffer content) throws IOException {
        Files.write(dir.resolve("6201.state"), java.util.Arrays.copyOf(content.array(), content.position()));
    }

    private void refused(String message) {
        assertThatThrownBy(() -> new SimulatorStateStore(dir, 6201).load()).isInstanceOf(IOException.class)
                .hasMessage("state file 6201.state " + message);
    }

    @Test
    void withoutAFileThereIsNoState() throws Exception {
        assertThat(new SimulatorStateStore(dir, 6201).load()).isEmpty();
    }

    @Test
    void aCommittedStateIsLoadedByTheNextStore() throws Exception {
        SimulatorStateStore store = new SimulatorStateStore(dir, 6201);
        assertThat(store.file()).isEqualTo(dir.resolve("6201.state"));
        store.load();
        store.commit(saves(new StoredState(A, new byte[] {1, 2, 3}), new StoredState(B, new byte[0])));
        store.commit(new StateBatch(List.of(new StoredState(A, new byte[] {4})), Set.of(B)));

        assertThat(new SimulatorStateStore(dir, 6201).load()).containsExactly(new StoredState(A, new byte[] {4}));
        assertThat(new SimulatorStateStore(dir, 6202).load()).as("another device, another file").isEmpty();
        assertThat(dir.resolve("6201.state.tmp")).as("the temporary file was renamed").doesNotExist();
    }

    @Test
    void aCommitPastTheBoundAppliesNothing() throws Exception {
        SimulatorStateStore store = new SimulatorStateStore(dir, 6201);
        store.commit(saves(new StoredState(A, new byte[] {9})));
        byte[] before = Files.readAllBytes(store.file());
        assertThatThrownBy(() -> store.commit(saves(new StoredState(B, new byte[SimulatorStateStore.MAX_BYTES]))))
                .isInstanceOf(IOException.class).hasMessage("the states need more than 1048576 bytes");
        assertThat(Files.readAllBytes(store.file())).isEqualTo(before);
        store.commit(saves(new StoredState(B, new byte[] {8})));
        assertThat(new SimulatorStateStore(dir, 6201).load()).containsExactly(new StoredState(A, new byte[] {9}),
                new StoredState(B, new byte[] {8}));
    }

    @Test
    void aCommitOfTooManyStatesAppliesNothing() throws Exception {
        SimulatorStateStore store = new SimulatorStateStore(dir, 6201);
        StoredState[] many = new StoredState[SimulatorStateStore.MAX_ENTRIES + 1];
        for (int i = 0; i < many.length; i++) {
            many[i] = new StoredState(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, i), new byte[0]);
        }
        assertThatThrownBy(() -> store.commit(saves(many))).isInstanceOf(IOException.class)
                .hasMessage("more than 10000 states");
        assertThat(store.file()).doesNotExist();
    }

    @Test
    void eraseRemovesTheFile() throws Exception {
        SimulatorStateStore store = new SimulatorStateStore(dir, 6201);
        store.commit(saves(new StoredState(A, new byte[] {1})));
        store.erase();
        assertThat(store.file()).doesNotExist();
        assertThat(store.load()).isEmpty();
        store.erase();
    }

    @Test
    void aFileLargerThanTheBoundIsRefused() throws Exception {
        Files.write(dir.resolve("6201.state"), new byte[SimulatorStateStore.MAX_BYTES + 1]);
        assertThatThrownBy(() -> new SimulatorStateStore(dir, 6201).load()).isInstanceOf(IOException.class)
                .hasMessage("state file 6201.state is larger than 1048576 bytes");
    }

    @Test
    void aDamagedFileIsRefused() throws Exception {
        write(ByteBuffer.allocate(16).putInt(0x01020304).putInt(0));
        refused("is not a state file");

        write(ByteBuffer.allocate(16).putInt(SimulatorStateStore.MAGIC).putInt(SimulatorStateStore.MAX_ENTRIES + 1));
        refused("holds more than 10000 states");
        write(ByteBuffer.allocate(16).putInt(SimulatorStateStore.MAGIC).putInt(-1));
        refused("holds more than 10000 states");

        write(ByteBuffer.allocate(16).putInt(SimulatorStateStore.MAGIC).putInt(2).putInt(A.encoded()).putInt(0));
        refused("is cut short");
        write(ByteBuffer.allocate(16).putInt(SimulatorStateStore.MAGIC).putInt(1).putInt(A.encoded()).putInt(5));
        refused("is cut short");
        write(ByteBuffer.allocate(16).putInt(SimulatorStateStore.MAGIC).putInt(1).putInt(A.encoded()).putInt(-1));
        refused("is cut short");
        write(ByteBuffer.allocate(4).putShort((short) 1));
        refused("is cut short");

        write(ByteBuffer.allocate(32).putInt(SimulatorStateStore.MAGIC).putInt(2).putInt(A.encoded()).putInt(0)
                .putInt(A.encoded()).putInt(0));
        refused("holds an object twice");
        write(ByteBuffer.allocate(32).putInt(SimulatorStateStore.MAGIC).putInt(1).putInt(A.encoded()).putInt(0)
                .put((byte) 7));
        refused("has octets after its last state");
    }
}
