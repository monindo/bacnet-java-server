package com.monindo.protocol.bacnet.server.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.server.EdeImportOptions;
import com.monindo.protocol.bacnet.server.simulator.SimulatorOptions.Generator;
import com.monindo.protocol.bacnet.server.simulator.SimulatorOptions.Mode;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The command line of the simulator: what it accepts, its defaults, and a clear one-line refusal of the rest. */
class SimulatorOptionsTest {

    private static final String[] DEVICE = {"--ede-dir", "/sets", "--ede-prefix", "Plant", "--bind", "192.0.2.30",
        "--device", "6001"};
    private static final String[] GATEWAY = {"--ede-dir", "/sets", "--ede-prefix", "Plant", "--bind", "192.0.2.30",
        "--gateway", "4300", "--network", "100", "--virtual-network", "2101"};

    private static String[] with(String[] base, String... more) {
        String[] all = Arrays.copyOf(base, base.length + more.length);
        System.arraycopy(more, 0, all, base.length, more.length);
        return all;
    }

    private static String[] without(String[] base, String option) {
        List<String> all = new ArrayList<>(List.of(base));
        int i = all.indexOf(option);
        all.remove(i + 1);
        all.remove(i);
        return all.toArray(String[]::new);
    }

    @Test
    void oneDeviceWithTheDefaults() throws Exception {
        SimulatorOptions o = SimulatorOptions.parse(DEVICE);
        assertThat(o.edeDir()).isEqualTo(Path.of("/sets"));
        assertThat(o.edePrefix()).isEqualTo("Plant");
        assertThat(o.charset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(o.bind()).isEqualTo(InetAddress.getByName("192.0.2.30"));
        assertThat(o.bindsAllInterfaces()).isFalse();
        assertThat(o.port()).isEqualTo(47808);
        assertThat(o.broadcast()).isEmpty();
        assertThat(o.mode()).isEqualTo(Mode.DEVICE);
        assertThat(o.instance()).isEqualTo(6001);
        assertThat(o.name()).isEmpty();
        assertThat(o.allowWrite()).isEmpty();
        assertThat(o.strict()).isFalse();
        assertThat(o.vendorId()).isEqualTo(999);
        assertThat(o.generator()).isEmpty();
        assertThat(o.period()).isEqualTo(5);
        assertThat(o.seed()).isEqualTo(1);
        assertThat(o.stateDir()).isEmpty();
        assertThat(o.importOptions()).isEqualTo(EdeImportOptions.DEFAULT);
    }

    @Test
    void everyOptionOfAGateway() throws Exception {
        SimulatorOptions o = SimulatorOptions.parse(with(GATEWAY, "--gateway-name", "Site", "--charset",
                "windows-1252", "--port", "47809", "--broadcast", "192.0.2.255", "--allow-write", "192.0.2.10",
                "--allow-write", "192.0.2.11", "--strict", "--max-devices", "20", "--max-objects", "500",
                "--vendor-id", "1234", "--generator", "walk", "--period", "60", "--seed", "-42", "--state-dir",
                "/var/sim"));
        assertThat(o.mode()).isEqualTo(Mode.GATEWAY);
        assertThat(o.instance()).isEqualTo(4300);
        assertThat(o.gatewayName()).isEqualTo("Site");
        assertThat(o.network()).isEqualTo(100);
        assertThat(o.virtualNetwork()).isEqualTo(2101);
        assertThat(o.charset().name()).isEqualTo("windows-1252");
        assertThat(o.port()).isEqualTo(47809);
        assertThat(o.broadcast()).contains(InetAddress.getByName("192.0.2.255"));
        assertThat(o.allowWrite()).containsExactly(InetAddress.getByName("192.0.2.10"),
                InetAddress.getByName("192.0.2.11"));
        assertThat(o.importOptions()).isEqualTo(EdeImportOptions.DEFAULT.withStrict(true).withBounds(20, 500));
        assertThat(o.vendorId()).isEqualTo(1234);
        assertThat(o.generator()).contains(Generator.WALK);
        assertThat(o.period()).isEqualTo(60);
        assertThat(o.seed()).isEqualTo(-42);
        assertThat(o.stateDir()).contains(Path.of("/var/sim"));
    }

    @Test
    void theGatewayHasADefaultNameAndADeviceCanHaveOne() throws Exception {
        assertThat(SimulatorOptions.parse(GATEWAY).gatewayName()).isEqualTo("EDE gateway");
        assertThat(SimulatorOptions.parse(with(DEVICE, "--name", "Boiler")).name()).contains("Boiler");
        assertThat(SimulatorOptions.parse(with(DEVICE, "--generator", "ramp")).generator()).contains(Generator.RAMP);
    }

    @Test
    void allInterfacesIsAnExplicitChoiceWithABroadcastAddress() throws Exception {
        String[] all = with(without(DEVICE, "--bind"), "--bind", "0.0.0.0");
        assertThatThrownBy(() -> SimulatorOptions.parse(all)).hasMessage("--bind 0.0.0.0 needs --broadcast");
        assertThat(SimulatorOptions.parse(with(all, "--broadcast", "192.0.2.255")).bindsAllInterfaces()).isTrue();
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                Arguments.of(without(DEVICE, "--ede-dir"), "--ede-dir is required"),
                Arguments.of(without(DEVICE, "--ede-prefix"), "--ede-prefix is required"),
                Arguments.of(without(DEVICE, "--bind"), "--bind is required"),
                Arguments.of(with(DEVICE, "--colour", "red"), "unknown option --colour (--help gives the usage)"),
                Arguments.of(with(DEVICE, "red"), "argument 9 is not an option (--help gives the usage)"),
                Arguments.of(with(DEVICE, "--port"), "--port needs a value"),
                Arguments.of(with(DEVICE, "--port", "1", "--port", "2"), "--port is given twice"),
                Arguments.of(with(DEVICE, "--strict", "--strict"), "--strict is given twice"),
                Arguments.of(with(DEVICE, "--port", "65536"), "--port: give a number from 0 to 65535"),
                Arguments.of(with(DEVICE, "--port", "-1"), "--port: give a number from 0 to 65535"),
                Arguments.of(with(DEVICE, "--port", "x"), "--port: give a number from 0 to 65535"),
                Arguments.of(with(DEVICE, "--port", "99999999999"), "--port: give a number from 0 to 65535"),
                Arguments.of(with(without(DEVICE, "--device"), "--device", "4194303"),
                        "--device: give a number from 0 to 4194302"),
                Arguments.of(with(DEVICE, "--vendor-id", "65536"), "--vendor-id: give a number from 0 to 65535"),
                Arguments.of(with(DEVICE, "--max-devices", "0"), "--max-devices: give a number from 1 to 1000"),
                Arguments.of(with(DEVICE, "--max-objects", "10001"),
                        "--max-objects: give a number from 1 to 10000"),
                Arguments.of(with(without(DEVICE, "--bind"), "--bind", "192.0.2.300"),
                        "--bind: give an IPv4 address, such as 192.0.2.10"),
                Arguments.of(with(without(DEVICE, "--bind"), "--bind", "host.example"),
                        "--bind: give an IPv4 address, such as 192.0.2.10"),
                Arguments.of(with(DEVICE, "--broadcast", "::1"), "--broadcast: give an IPv4 address, such as 192.0.2.10"),
                Arguments.of(with(DEVICE, "--allow-write", "192.0.2"),
                        "--allow-write: give an IPv4 address, such as 192.0.2.10"),
                Arguments.of(with(DEVICE, "--charset", "no-such-charset"),
                        "--charset: give a character set of Java, such as UTF-8 or windows-1252"),
                Arguments.of(with(DEVICE, "--charset", "?"),
                        "--charset: give a character set of Java, such as UTF-8 or windows-1252"),
                Arguments.of(with(without(DEVICE, "--ede-dir"), "--ede-dir", ""), "--ede-dir: give a directory"),
                Arguments.of(with(DEVICE, "--state-dir", "a\0b"), "--state-dir: give a directory"),
                Arguments.of(with(DEVICE, "--generator", "sine"), "--generator: give ramp or walk"),
                Arguments.of(with(DEVICE, "--generator", "walk", "--seed", "1.5"), "--seed: give a 64-bit integer"),
                Arguments.of(with(DEVICE, "--generator", "walk", "--seed", "99999999999999999999"),
                        "--seed: give a 64-bit integer"),
                Arguments.of(with(DEVICE, "--period", "10"), "--period needs --generator"),
                Arguments.of(with(DEVICE, "--seed", "7"), "--seed needs --generator"),
                Arguments.of(with(DEVICE, "--generator", "ramp", "--period", "3601"),
                        "--period: give a number from 1 to 3600"),
                Arguments.of(with(DEVICE, "--name", " "), "--name: give 1 to 256 characters"),
                Arguments.of(with(DEVICE, "--name", "x".repeat(257)), "--name: give 1 to 256 characters"),
                Arguments.of(with(DEVICE, "--gateway", "4300"), "give one of --device and --gateway"),
                Arguments.of(without(DEVICE, "--device"), "give one of --device and --gateway"),
                Arguments.of(with(DEVICE, "--network", "100"), "--network does not go with --device"),
                Arguments.of(with(DEVICE, "--gateway-name", "Site"), "--gateway-name does not go with --device"),
                Arguments.of(with(GATEWAY, "--name", "Boiler"), "--name does not go with --gateway"),
                Arguments.of(with(GATEWAY, "--gateway-name", ""), "--gateway-name: give 1 to 256 characters"),
                Arguments.of(without(GATEWAY, "--network"), "--gateway needs --network and --virtual-network"),
                Arguments.of(without(GATEWAY, "--virtual-network"),
                        "--gateway needs --network and --virtual-network"),
                Arguments.of(with(without(GATEWAY, "--virtual-network"), "--virtual-network", "100"),
                        "--network and --virtual-network must differ"),
                Arguments.of(with(without(GATEWAY, "--network"), "--network", "65535"),
                        "--network: give a number from 1 to 65534"),
                Arguments.of(with(without(DEVICE, "--ede-prefix"), "--ede-prefix", "a/b"), null));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void aBadCommandLineIsRefusedOnOneLine(String[] args, String message) {
        assertThatThrownBy(() -> SimulatorOptions.parse(args)).isInstanceOfSatisfying(SimulatorException.class, e -> {
            if (message != null) {
                assertThat(e).hasMessage(message);
            } else {
                assertThat(e.getMessage()).startsWith("--ede-prefix: ");
            }
            assertThat(e.getStackTrace()).as("the launcher prints one line").isEmpty();
            assertThat(e.getCause()).isNull();
        });
    }

    @Test
    void writesArePermittedFromAtMost32Addresses() throws Exception {
        List<String> args = new ArrayList<>(List.of(DEVICE));
        for (int i = 1; i <= 32; i++) {
            args.add("--allow-write");
            args.add("192.0.2." + i);
        }
        assertThat(SimulatorOptions.parse(args.toArray(String[]::new)).allowWrite()).hasSize(32);
        args.add("--allow-write");
        args.add("192.0.2.33");
        assertThatThrownBy(() -> SimulatorOptions.parse(args.toArray(String[]::new)))
                .hasMessage("--allow-write: at most 32 addresses");
    }

    @Test
    void helpPrintsTheUsageAndStartsNothing() throws Exception {
        PrintStream saved = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            Simulator.main(new String[] {"--device", "1", "--help"});
        } finally {
            System.setOut(saved);
        }
        String usage = bytes.toString(StandardCharsets.UTF_8);
        assertThat(usage).isEqualTo(Simulator.USAGE).startsWith("Usage: Simulator --ede-dir <dir>");
        for (String option : List.of("--ede-dir", "--ede-prefix", "--charset", "--strict", "--max-devices",
                "--max-objects", "--bind", "--port", "--broadcast", "--device", "--name", "--gateway",
                "--gateway-name", "--network", "--virtual-network", "--allow-write", "--vendor-id", "--generator",
                "--period", "--seed", "--state-dir", "--help")) {
            assertThat(usage).as("usage of %s", option).contains("  " + option + " ");
        }
    }

    @Test
    void mainRefusesABadCommandLineWithTheException() {
        assertThatThrownBy(() -> Simulator.main(new String[] {"--device", "1"}))
                .isInstanceOf(SimulatorException.class).hasMessage("--ede-dir is required");
    }
}
