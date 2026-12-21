package com.monindo.protocol.bacnet.server.simulator;

import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdeFormatException;
import com.monindo.protocol.bacnet.ede.EdeReadOptions;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.ede.EdeWarning;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.EdeDevice;
import com.monindo.protocol.bacnet.server.EdeImport;
import com.monindo.protocol.bacnet.server.EdeImportException;
import com.monindo.protocol.bacnet.server.EdeImportIssue;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.server.simulator.SimulatorOptions.Mode;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * The device simulator: one device of an EDE set, or every device of the set behind a gateway, on BACnet/IP. The
 * values come from the set. Writes are refused unless {@code --allow-write} lists the requesters. The options are in
 * {@link SimulatorOptions}; {@code --help} prints them.
 *
 * <pre>java -p lib -m com.monindo.protocol.bacnet.server/com.monindo.protocol.bacnet.server.simulator.Simulator
 *     --ede-dir /etc/plant/ede --ede-prefix Plant --device 6001 --bind 192.0.2.30</pre>
 *
 * <p>Standard output gets one line for each fact: the start, each device, each import issue, each diagnostic event,
 * the stop. No line holds text of the set. Anomaly reports go to the {@link System.Logger}
 * {@code com.monindo.protocol.bacnet.anomaly}, which is standard error with the JDK default.
 *
 * <p>An instance is a running simulation: {@link #close()} stops it. Thread-safe.
 */
public final class Simulator implements AutoCloseable {

    /** The Vendor_Name of each device. */
    static final String VENDOR_NAME = "Simulator";
    /** The Model_Name of each device. */
    static final String MODEL_NAME = "EDE simulator";
    /** The range of an analog input that has no Min_Pres_Value and Max_Pres_Value. */
    static final double DEFAULT_MIN = 0;
    static final double DEFAULT_MAX = 100;

    static final String USAGE = """
            Usage: Simulator --ede-dir <dir> --ede-prefix <prefix> --bind <IPv4> (--device <instance> | \
            --gateway <instance> --network <n> --virtual-network <n>) [options]

            The set:
              --ede-dir <dir>            the directory of the EDE files (required)
              --ede-prefix <prefix>      the prefix of the file names, as in <prefix>_EDE.csv (required)
              --charset <name>           the character set of the files (default UTF-8)
              --strict                   refuse the set at the first row or column that cannot be kept
              --max-devices <n>          the largest number of devices in the set, 1 to 1000 (default 1000)
              --max-objects <n>          the largest number of rows of one device, 1 to 10000 (default 10000)
            The network:
              --bind <IPv4>              the local address (required); 0.0.0.0 is all interfaces and needs --broadcast
              --port <n>                 the UDP port, 0 to 65535 (default 47808)
              --broadcast <IPv4>         the broadcast address (default: the one of the interface)
            One device:
              --device <instance>        the device of the set to simulate
              --name <text>              the device name (default: the name of its Device row)
            Every device behind a gateway:
              --gateway <instance>       the instance of the gateway device
              --gateway-name <text>      the name of the gateway device (default "EDE gateway")
              --network <n>              the number of the network of the gateway, 1 to 65534
              --virtual-network <n>      the number of the network of the devices, 1 to 65534
            Behaviour:
              --allow-write <IPv4>       permit writes from this address; repeat it, at most 32 times
                                         (default: every write is refused)
              --vendor-id <n>            the vendor identifier of the devices, 0 to 65535 (default 999)
              --generator ramp|walk      change the analog inputs at each period (default: static values)
              --period <s>               the period of the generator, 1 to 3600 seconds (default 5)
              --seed <n>                 the start of the walk sequence (default 1)
              --state-dir <dir>          keep accepted writes in <dir>/<instance>.state across restarts
              --help                     print this text

            BACnet/IP has no authentication: run the simulator on a test network only.
            """;

    private final PrintStream out;
    private final List<Runnable> closers = new ArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** One thread for the callbacks of every node, so that close can wait for the last event before "stopped". */
    private final ExecutorService events = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bacnet-simulator-events");
        t.setDaemon(true);
        return t;
    });
    private volatile int port;
    private volatile ValueGenerator generator;
    private volatile ScheduledExecutorService scheduler;

    private Simulator(PrintStream out) {
        this.out = out;
    }

    /**
     * Runs the simulator until the process stops (Ctrl+C or a termination signal).
     *
     * @param args the options; {@code --help} prints the usage and starts nothing
     * @throws SimulatorException   if the options, the set or a state file are refused, or a socket cannot be bound
     * @throws InterruptedException if the main thread is interrupted while it waits
     */
    public static void main(String[] args) throws SimulatorException, InterruptedException {
        PrintStream out = System.out;
        if (List.of(args).contains("--help")) {
            out.print(USAGE);
            return;
        }
        Simulator simulator = start(SimulatorOptions.parse(args), out);
        Runtime.getRuntime().addShutdownHook(new Thread(simulator::close, "bacnet-simulator-stop"));
        new CountDownLatch(1).await();
    }

    /**
     * Reads the set, imports it, then builds and starts the nodes and servers. Nothing stays open when this throws.
     *
     * @param options the checked options
     * @param out     receives the lines of the simulator
     * @return the running simulation
     * @throws SimulatorException if the set cannot be read or is refused, a state file cannot be loaded, or a socket
     *                            cannot be bound
     */
    static Simulator start(SimulatorOptions options, PrintStream out) throws SimulatorException {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(out, "out");
        EdeSet set = read(options);
        for (EdeWarning w : set.warnings()) {
            out.println("warning: " + w);
        }
        List<EdeDevice> devices = importSet(set, options);
        if (options.stateDir().isPresent() && !Files.isDirectory(options.stateDir().get())) {
            throw new SimulatorException("--state-dir: not a directory");
        }
        Simulator simulator = new Simulator(out);
        try {
            simulator.open(options, devices);
        } catch (SimulatorException e) {
            simulator.close();
            throw e;
        }
        return simulator;
    }

    /**
     * The local UDP port of the simulator.
     *
     * @return the port that the system bound, also when {@code --port 0} let it choose
     */
    int port() {
        return port;
    }

    /**
     * The generator of the analog inputs.
     *
     * @return the generator, or empty without {@code --generator}
     */
    Optional<ValueGenerator> generator() {
        return Optional.ofNullable(generator);
    }

    /**
     * Stops the generator, closes the servers and the nodes in the reverse order of their start, prints their last
     * events, then prints {@code stopped}. Idempotent.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
            try {
                s.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (int i = closers.size() - 1; i >= 0; i--) {
            closers.get(i).run();
        }
        events.shutdown();
        try {
            events.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        out.println("stopped");
    }

    private static EdeSet read(SimulatorOptions options) throws SimulatorException {
        try {
            return Ede.readSet(options.edeDir(), options.edePrefix(), EdeReadOptions.of(options.charset()));
        } catch (EdeFormatException e) {
            throw new SimulatorException("EDE set refused: " + e.getMessage());
        } catch (IOException e) {
            throw new SimulatorException("EDE set cannot be read: " + e.getMessage());
        }
    }

    private static List<EdeDevice> importSet(EdeSet set, SimulatorOptions options) throws SimulatorException {
        List<EdeDevice> devices;
        try {
            devices = options.mode() == Mode.DEVICE
                    ? List.of(EdeImport.device(set, options.instance(), options.importOptions()))
                    : EdeImport.devices(set, options.importOptions());
        } catch (EdeImportException e) {
            throw new SimulatorException("EDE set refused: " + e.getMessage());
        }
        if (devices.isEmpty()) {
            throw new SimulatorException("EDE set refused: it has no device");
        }
        if (options.mode() == Mode.DEVICE) {
            if (options.name().isEmpty() && devices.get(0).name().isEmpty()) {
                throw new SimulatorException("device " + options.instance() + " has no Device row: give --name");
            }
        } else if (devices.stream().anyMatch(d -> d.instance() == options.instance())) {
            throw new SimulatorException("--gateway: device " + options.instance() + " is in the set");
        }
        return devices;
    }

    private void open(SimulatorOptions options, List<EdeDevice> devices) throws SimulatorException {
        List<BACnetServer> servers = new ArrayList<>();
        BACnetServer first;
        if (options.mode() == Mode.DEVICE) {
            EdeDevice d = devices.get(0);
            BACnetNode.Builder node = identity(network(BACnetNode.builder(), options), d.instance(),
                    options.name().or(d::name).orElseThrow(), options);
            d.description().ifPresent(node::description);
            BACnetNode built = node.build();
            closers.add(built::close);
            first = device(built, d, options);
            servers.add(first);
        } else {
            VirtualNetwork virtual = VirtualNetwork.builder(options.virtualNetwork()).build();
            closers.add(virtual::close);
            BACnetNode gatewayNode = identity(network(BACnetNode.builder(), options)
                    .networkNumber(options.network()).routeTo(virtual), options.instance(),
                    options.gatewayName(), options).build();
            closers.add(gatewayNode::close);
            first = BACnetServer.builder().node(gatewayNode).diagnosticListener(this::event).build();
            closers.add(first::close);
            startServer(first, options.instance());
            for (EdeDevice d : devices) {
                BACnetNode.Builder node = identity(BACnetNode.builder().virtualNetwork(virtual), d.instance(),
                        d.name().orElse("device " + d.instance()), options);
                d.description().ifPresent(node::description);
                BACnetNode built = node.build();
                closers.add(built::close);
                servers.add(device(built, d, options));
            }
        }
        port = first.localAddress().getPort();
        report(options, devices);
        if (options.generator().isPresent()) {
            startGenerator(options, devices, servers);
        }
        out.println("running: stop with Ctrl+C");
    }

    private static BACnetNode.Builder network(BACnetNode.Builder node, SimulatorOptions options) {
        if (options.bindsAllInterfaces()) {
            node.bindAllInterfaces();
        } else {
            node.bindAddress(options.bind());
        }
        node.port(options.port());
        options.broadcast().ifPresent(node::broadcastAddress);
        return node;
    }

    private BACnetNode.Builder identity(BACnetNode.Builder node, int instance, String name,
                                        SimulatorOptions options) {
        return node.device(instance, name).vendor(options.vendorId(), VENDOR_NAME).modelName(MODEL_NAME)
                .diagnosticListener(this::event).anomalyReports(true).callbackExecutor(events);
    }

    /** Builds and starts the server of one device of the set, with its objects, its write policy and its store. */
    private BACnetServer device(BACnetNode node, EdeDevice d, SimulatorOptions options) throws SimulatorException {
        BACnetServer.Builder builder = BACnetServer.builder().node(node).diagnosticListener(this::event);
        if (!options.allowWrite().isEmpty()) {
            builder.writePolicy(WritePolicy.fromAddresses(new LinkedHashSet<>(options.allowWrite())));
        }
        options.stateDir().ifPresent(dir -> builder.stateStore(new SimulatorStateStore(dir, d.instance())));
        BACnetServer server = builder.build();
        closers.add(server::close);
        try {
            d.objects().forEach(server::addObject);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new SimulatorException("device " + d.instance() + ": an object of the set is refused");
        }
        startServer(server, d.instance());
        return server;
    }

    private static void startServer(BACnetServer server, int instance) throws SimulatorException {
        try {
            server.start();
        } catch (BACnetTransportException e) {
            throw new SimulatorException("device " + instance + " cannot start: " + e.getMessage());
        } catch (UncheckedIOException e) {
            throw new SimulatorException("device " + instance + " cannot start: " + e.getCause().getMessage());
        }
    }

    private void report(SimulatorOptions options, List<EdeDevice> devices) {
        out.println("start: bind " + options.bind().getHostAddress() + ", port " + port + ", broadcast "
                + options.broadcast().map(InetAddress::getHostAddress).orElse("of the interface"));
        out.println(options.mode() == Mode.DEVICE ? "mode: device " + options.instance()
                : "mode: gateway " + options.instance() + " on network " + options.network()
                + ", devices on virtual network " + options.virtualNetwork());
        for (EdeDevice d : devices) {
            for (EdeImportIssue issue : d.issues()) {
                out.println("issue: " + issue);
            }
            boolean named = options.mode() == Mode.DEVICE || d.name().isPresent();
            out.println("device " + d.instance() + ": " + d.objects().size() + " objects, " + d.issues().size()
                    + " issues" + (named ? "" : ", no Device row: named \"device " + d.instance() + "\""));
        }
        out.println(options.allowWrite().isEmpty() ? "writes: refused"
                : "writes: permitted from " + options.allowWrite().stream().map(InetAddress::getHostAddress)
                .collect(Collectors.joining(", ")));
        options.stateDir().ifPresent(dir -> out.println("state: " + dir.toAbsolutePath()));
    }

    /** One generator for the analog inputs of every device; its thread is the only one that steps it. */
    private void startGenerator(SimulatorOptions options, List<EdeDevice> devices, List<BACnetServer> servers) {
        ValueGenerator g = new ValueGenerator(options.generator().orElseThrow(), options.seed());
        for (int i = 0; i < devices.size(); i++) {
            BACnetServer server = servers.get(i);
            for (LocalObject object : devices.get(i).objects()) {
                ObjectIdentifier id = object.identifier();
                if (!id.type().equals(ObjectType.ANALOG_INPUT)) {
                    continue;
                }
                double min = DEFAULT_MIN;
                double max = DEFAULT_MAX;
                if (object.minPresValue().isPresent() && object.maxPresValue().isPresent()) {
                    min = object.minPresValue().get();
                    max = object.maxPresValue().get();
                }
                double start = server.presentValue(id) instanceof BACnetValue.Real r ? r.value() : min;
                g.add(min, max, start, v -> server.updatePresentValue(id, new BACnetValue.Real((float) v)));
            }
        }
        generator = g;
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bacnet-simulator-generator");
            t.setDaemon(true);
            return t;
        });
        scheduler = s;
        s.scheduleAtFixedRate(g::step, options.period(), options.period(), TimeUnit.SECONDS);
        out.println("generator: " + options.generator().orElseThrow().name().toLowerCase(java.util.Locale.ROOT)
                + " on " + g.size() + " analog inputs, every " + options.period() + " s");
    }

    private void event(DiagnosticEvent e) {
        out.println("event: " + e.time() + " " + e.kind().severity() + " " + e.kind() + " "
                + (e.peer() == null ? "-" : e.peer()) + " " + e.detail());
    }
}
