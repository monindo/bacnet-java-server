package com.monindo.protocol.bacnet.server.simulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The simulator started from an own EDE set on 127.0.0.1, read and written by the library's client over BACnet/IP:
 * one device, a gateway with every device of the set, the write policy, the state files and the generator.
 */
@Timeout(60)
class SimulatorEndToEndTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final DeviceIdentifier FIRST = DeviceIdentifier.of(SampleSet.FIRST);
    private static final DeviceIdentifier SECOND = DeviceIdentifier.of(SampleSet.SECOND);

    @TempDir
    Path dir;
    private Path set;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
    private final List<AutoCloseable> open = new ArrayList<>();

    @BeforeEach
    void writeSet() throws Exception {
        set = SampleSet.write(Files.createDirectory(dir.resolve("set")));
    }

    @AfterEach
    void closeAll() throws Exception {
        for (int i = open.size() - 1; i >= 0; i--) {
            open.get(i).close();
        }
    }

    private Simulator start(String... more) throws Exception {
        List<String> args = new ArrayList<>(List.of("--ede-dir", set.toString(), "--ede-prefix", SampleSet.PREFIX,
                "--bind", "127.0.0.1", "--port", "0", "--broadcast", "127.0.0.1"));
        args.addAll(List.of(more));
        Simulator simulator = Simulator.start(SimulatorOptions.parse(args.toArray(String[]::new)), out);
        open.add(simulator);
        return simulator;
    }

    private BACnetClient client(int simulatorPort) throws Exception {
        BACnetClient client = BACnetClient.builder().bindAddress(LOOPBACK).port(0).broadcastAddress(LOOPBACK)
                .broadcastPort(simulatorPort).apduTimeout(Duration.ofMillis(1_000)).retries(1).build();
        open.add(client);
        client.connect();
        return client;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private static ErrorCode errorOf(CompletionStage<?> stage) {
        Throwable t = catchThrowable(() -> await(stage));
        assertThat(t).isInstanceOf(BACnetErrorException.class);
        return ((BACnetErrorException) t).error().errorCode();
    }

    private static CompletionStage<Void> writeValve(BACnetClient client, float value) {
        return client.writeProperty(FIRST, SampleSet.VALVE, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Real(value), Priority.of(8));
    }

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Waits at most 3 s for a line of the output. */
    private void awaitOutput(String text) throws InterruptedException {
        for (int i = 0; i < 150 && !output().contains(text); i++) {
            Thread.sleep(20);
        }
        assertThat(output()).contains(text);
    }

    @Test
    void oneDeviceAnswersWithTheValuesOfTheSetAndRefusesWrites() throws Exception {
        Simulator simulator = start("--device", "6201");
        BACnetClient client = client(simulator.port());
        client.registerDevice(FIRST, BACnetAddress.ip(LOOPBACK, simulator.port()));

        ObjectIdentifier device = ObjectIdentifier.of(ObjectType.DEVICE, SampleSet.FIRST);
        assertThat(await(client.readProperty(FIRST, device, PropertyIdentifier.OBJECT_NAME)))
                .isEqualTo(BACnetValue.CharacterString.of(SampleSet.FIRST_NAME));
        assertThat(await(client.readProperty(FIRST, device, PropertyIdentifier.MODEL_NAME)))
                .isEqualTo(BACnetValue.CharacterString.of(Simulator.MODEL_NAME));
        assertThat(await(client.readProperty(FIRST, device, PropertyIdentifier.VENDOR_IDENTIFIER)))
                .isEqualTo(new BACnetValue.Unsigned(999));
        BACnetValue list = await(client.readProperty(FIRST, device, PropertyIdentifier.OBJECT_LIST));
        assertThat(((BACnetValue.ValueList) list).values()).contains(new BACnetValue.ObjectId(SampleSet.SUPPLY),
                new BACnetValue.ObjectId(SampleSet.VALVE)).doesNotContain(new BACnetValue.ObjectId(SampleSet.SCHEDULE));
        assertThat(await(client.readProperty(FIRST, SampleSet.SUPPLY, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(21.5f));

        assertThat(errorOf(writeValve(client, 10f))).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
        assertThat(await(client.readProperty(FIRST, SampleSet.VALVE, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(40f));
        awaitOutput("WRITE_DENIED 127.0.0.1:");

        assertThat(output()).contains("start: bind 127.0.0.1, port " + simulator.port() + ", broadcast 127.0.0.1",
                "mode: device 6201", "issue: device 6201, schedule,1, column 4: UNSUPPORTED_TYPE",
                "device 6201: 6 objects, 1 issues", "writes: refused", "running: stop with Ctrl+C");
        assertThat(output()).doesNotContain(SampleSet.FIRST_NAME, "Boiler room");
    }

    @Test
    void anAllowedAddressWritesAndTheStateSurvivesARestart() throws Exception {
        Path state = Files.createDirectory(dir.resolve("state"));
        String[] options = {"--device", "6201", "--allow-write", "127.0.0.1", "--state-dir", state.toString()};
        Simulator simulator = start(options);
        BACnetClient client = client(simulator.port());
        client.registerDevice(FIRST, BACnetAddress.ip(LOOPBACK, simulator.port()));
        await(writeValve(client, 12.5f));
        assertThat(await(client.readProperty(FIRST, SampleSet.VALVE, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(12.5f));
        assertThat(output()).contains("writes: permitted from 127.0.0.1", "state: " + state.toAbsolutePath());
        int port = simulator.port();
        simulator.close();
        simulator.close();
        assertThat(state.resolve("6201.state")).exists();
        try (DatagramSocket free = new DatagramSocket(new InetSocketAddress(LOOPBACK, port))) {
            assertThat(free.getLocalPort()).as("close() frees the port").isEqualTo(port);
        }

        Simulator again = start(options);
        client.registerDevice(FIRST, BACnetAddress.ip(LOOPBACK, again.port()));
        assertThat(await(client.readProperty(FIRST, SampleSet.VALVE, PropertyIdentifier.PRESENT_VALUE)))
                .as("the command is stored").isEqualTo(new BACnetValue.Real(12.5f));
    }

    @Test
    void aGatewayRoutesToEveryDeviceOfTheSet() throws Exception {
        Simulator simulator = start("--gateway", "4300", "--network", "100", "--virtual-network", "2101",
                "--allow-write", "127.0.0.1");
        BACnetClient client = client(simulator.port());
        InetSocketAddress gateway = new InetSocketAddress(LOOPBACK, simulator.port());
        for (int instance : new int[] {SampleSet.FIRST, SampleSet.SECOND}) {
            client.registerDevice(DeviceIdentifier.of(instance), BACnetAddress.remote(gateway, 2101,
                    new byte[] {(byte) (instance >> 16), (byte) (instance >> 8), (byte) instance}));
        }
        client.registerDevice(DeviceIdentifier.of(4300), BACnetAddress.ip(gateway));

        assertThat(await(client.readProperty(DeviceIdentifier.of(4300), ObjectIdentifier.of(ObjectType.DEVICE, 4300),
                PropertyIdentifier.OBJECT_NAME))).isEqualTo(BACnetValue.CharacterString.of("EDE gateway"));
        assertThat(await(client.readProperty(FIRST, SampleSet.SUPPLY, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(21.5f));
        assertThat(await(client.readProperty(SECOND, ObjectIdentifier.of(ObjectType.DEVICE, SampleSet.SECOND),
                PropertyIdentifier.OBJECT_NAME))).isEqualTo(BACnetValue.CharacterString.of("device 6202"));
        await(writeValve(client, 30f));
        assertThat(await(client.readProperty(FIRST, SampleSet.VALVE, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(30f));

        assertThat(output()).contains("mode: gateway 4300 on network 100, devices on virtual network 2101",
                "device 6201: 6 objects, 1 issues",
                "device 6202: 2 objects, 0 issues, no Device row: named \"device 6202\"");
    }

    @Test
    void theGeneratorChangesTheAnalogInputsInTheirRange() throws Exception {
        Simulator simulator = start("--device", "6201", "--generator", "ramp", "--period", "3600");
        assertThat(output()).contains("generator: ramp on 2 analog inputs, every 3600 s");
        ValueGenerator generator = simulator.generator().orElseThrow();
        BACnetClient client = client(simulator.port());
        client.registerDevice(FIRST, BACnetAddress.ip(LOOPBACK, simulator.port()));

        generator.step();
        assertThat(await(client.readProperty(FIRST, SampleSet.SUPPLY, PropertyIdentifier.PRESENT_VALUE)))
                .as("21.5 plus 1 %% of 0..50").isEqualTo(new BACnetValue.Real(22f));
        assertThat(await(client.readProperty(FIRST, SampleSet.OUTSIDE, PropertyIdentifier.PRESENT_VALUE)))
                .as("0 plus 1 %% of the default range 0..100").isEqualTo(new BACnetValue.Real(1f));

        simulator.close();
        assertThat(output()).endsWith("stopped" + System.lineSeparator());
        assertThat(start("--device", "6201").generator()).isEmpty();
    }
}
