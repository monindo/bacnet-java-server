package com.monindo.protocol.bacnet.server.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdeDocument;
import com.monindo.protocol.bacnet.ede.EdeHeader;
import com.monindo.protocol.bacnet.ede.EdeLayout;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeWriteOptions;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A set, a device or a state file that the simulator refuses: one line, exit status 1, and no server left open. The
 * line never holds text of the set.
 */
@Timeout(30)
class SimulatorRefusalTest {

    @TempDir
    Path dir;
    private Path set;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

    @BeforeEach
    void writeSet() throws Exception {
        set = SampleSet.write(Files.createDirectory(dir.resolve("set")));
    }

    private List<String> args(String... more) {
        List<String> args = new ArrayList<>(List.of("--ede-dir", set.toString(), "--ede-prefix", SampleSet.PREFIX,
                "--bind", "127.0.0.1", "--port", "0", "--broadcast", "127.0.0.1"));
        args.addAll(List.of(more));
        return args;
    }

    private String refusal(List<String> args) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(
                () -> Simulator.start(SimulatorOptions.parse(args.toArray(String[]::new)), out).close());
        assertThat(t).isInstanceOf(SimulatorException.class);
        assertThat(t.getStackTrace()).isEmpty();
        assertThat(t.getMessage()).doesNotContain(SampleSet.FIRST_NAME, "supply", "Boiler room");
        return t.getMessage();
    }

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aDirectoryWithoutTheSetIsRefused() throws Exception {
        List<String> args = args("--device", "6201");
        args.set(1, dir.resolve("none").toString());
        assertThat(refusal(args)).startsWith("EDE set refused: ");
        assertThat(output()).doesNotContain("start:");
    }

    @Test
    void aSetThatCannotBeReadIsRefused() throws Exception {
        Path file = Files.writeString(dir.resolve("file"), "not a directory");
        List<String> args = args("--device", "6201");
        args.set(1, file.toString());
        assertThat(refusal(args)).startsWith("EDE set cannot be read: ");
    }

    @Test
    void aStrictImportRefusesTheSetAtTheFirstIssue() {
        assertThat(refusal(args("--device", "6201", "--strict"))).startsWith("EDE set refused: ")
                .contains("device 6201");
    }

    @Test
    void aSetOverTheBoundsIsRefused() {
        assertThat(refusal(args("--device", "6201", "--max-objects", "2"))).startsWith("EDE set refused: ");
        assertThat(refusal(args("--gateway", "4300", "--network", "100", "--virtual-network", "2101",
                "--max-devices", "1"))).startsWith("EDE set refused: ");
    }

    @Test
    void aDeviceThatIsNotInTheSetIsRefused() {
        assertThat(refusal(args("--device", "9999"))).startsWith("EDE set refused: ").contains("9999");
    }

    @Test
    void aDeviceWithoutADeviceRowNeedsAName() throws Exception {
        assertThat(refusal(args("--device", "6202"))).isEqualTo("device 6202 has no Device row: give --name");
        Simulator.start(SimulatorOptions.parse(args("--device", "6202", "--name", "second").toArray(String[]::new)),
                out).close();
        assertThat(output()).contains("device 6202: 2 objects, 0 issues");
    }

    @Test
    void theGatewayCannotHaveTheInstanceOfADeviceOfTheSet() {
        assertThat(refusal(args("--gateway", "6201", "--network", "100", "--virtual-network", "2101")))
                .isEqualTo("--gateway: device 6201 is in the set");
    }

    @Test
    void aSetWithoutDevicesIsRefused() throws Exception {
        Path empty = Files.createDirectory(dir.resolve("empty"));
        Ede.writeSet(EdeSet.of(new EdeDocument(new EdeHeader("Empty", "1", "2026-12-20", "tests", EdeLayout.V2_3),
                List.of()), List.of()), empty, "Empty", EdeWriteOptions.DEFAULT);
        List<String> args = args("--gateway", "4300", "--network", "100", "--virtual-network", "2101");
        args.set(1, empty.toString());
        args.set(3, "Empty");
        assertThat(refusal(args)).isEqualTo("EDE set refused: it has no device");
    }

    @Test
    void theStateDirectoryMustExist() throws Exception {
        Path file = Files.writeString(dir.resolve("file"), "x");
        assertThat(refusal(args("--device", "6201", "--state-dir", file.toString())))
                .isEqualTo("--state-dir: not a directory");
    }

    @Test
    void aDamagedStateFileStopsTheStartAndClosesWhatWasOpen() throws Exception {
        Path state = Files.createDirectory(dir.resolve("state"));
        Files.write(state.resolve("6201.state"), new byte[] {1, 2, 3, 4, 0, 0, 0, 0});
        assertThat(refusal(args("--device", "6201", "--state-dir", state.toString())))
                .isEqualTo("device 6201 cannot start: state file 6201.state is not a state file");
        assertThat(output()).doesNotContain("running").endsWith("stopped" + System.lineSeparator());
    }

    @Test
    void anAddressOfAnotherHostCannotBeBound() {
        List<String> args = args("--device", "6201");
        args.set(5, "192.0.2.1");
        assertThat(refusal(args)).startsWith("device 6201 cannot start: ");
        assertThat(output()).endsWith("stopped" + System.lineSeparator());
    }
}
