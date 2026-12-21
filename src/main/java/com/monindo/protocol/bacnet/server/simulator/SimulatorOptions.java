package com.monindo.protocol.bacnet.server.simulator;

import com.monindo.protocol.bacnet.ede.EdeFile;
import com.monindo.protocol.bacnet.server.EdeImportOptions;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The options of one run of the simulator, as the command line gives them. The record is immutable and its values are
 * checked: {@link #parse(String...)} is the only way to make one from text.
 *
 * @param edeDir         the directory of the set
 * @param edePrefix      the prefix of the file names of the set
 * @param charset        the character set of the files
 * @param bind           the local IPv4 address, or {@code 0.0.0.0} for all interfaces
 * @param port           the local UDP port, 0 to 65535; 0 lets the system choose
 * @param broadcast      the broadcast address; empty: the directed broadcast address of the interface
 * @param mode           one device, or every device behind a gateway
 * @param instance       the device instance ({@link Mode#DEVICE}) or the gateway instance ({@link Mode#GATEWAY})
 * @param name           the device name ({@link Mode#DEVICE} only); empty: the name of the Device row
 * @param gatewayName    the name of the gateway device ({@link Mode#GATEWAY})
 * @param network        the network number of the gateway, 1 to 65534; 0 in {@link Mode#DEVICE}
 * @param virtualNetwork the number of the virtual network, 1 to 65534; 0 in {@link Mode#DEVICE}
 * @param allowWrite     the requesters whose writes are permitted; empty: every write is refused
 * @param strict         whether the first import issue refuses the set
 * @param maxDevices     the largest number of devices in the set
 * @param maxObjects     the largest number of rows of one device
 * @param vendorId       the vendor identifier of every device, 0 to 65535
 * @param generator      the generator of analog input values; empty: static values
 * @param period         the time between two generated values, in seconds, 1 to 3600
 * @param seed           the start of the {@link Generator#WALK} sequence
 * @param stateDir       the directory of the state files; empty: nothing is kept
 */
record SimulatorOptions(Path edeDir, String edePrefix, Charset charset, InetAddress bind, int port,
                        Optional<InetAddress> broadcast, Mode mode, int instance, Optional<String> name,
                        String gatewayName, int network, int virtualNetwork, List<InetAddress> allowWrite,
                        boolean strict, int maxDevices, int maxObjects, int vendorId, Optional<Generator> generator,
                        int period, long seed, Optional<Path> stateDir) {

    /** What the simulator publishes. */
    enum Mode {
        /** One device of the set, on the local network. */
        DEVICE,
        /** Every device of the set, as virtual devices behind a gateway. */
        GATEWAY
    }

    /** How the values of the analog inputs change. */
    enum Generator {
        /** Up by 1 % of the range at each period, then back to the minimum. */
        RAMP,
        /** A random step from -1 % to +1 % of the range at each period, kept in the range. */
        WALK
    }

    /** The largest number of {@code --allow-write} addresses. */
    static final int MAX_ALLOWED_WRITERS = 32;
    static final int DEFAULT_PORT = 47808;
    static final int DEFAULT_VENDOR_ID = 999;
    static final int DEFAULT_PERIOD = 5;
    static final long DEFAULT_SEED = 1;
    static final String DEFAULT_GATEWAY_NAME = "EDE gateway";
    static final int MAX_INSTANCE = 4_194_302;
    static final int MAX_NAME_LENGTH = 256;
    static final int MAX_PERIOD = 3600;

    private static final Set<String> VALUE_OPTIONS = Set.of("--ede-dir", "--ede-prefix", "--charset", "--bind",
            "--port", "--broadcast", "--device", "--name", "--gateway", "--gateway-name", "--network",
            "--virtual-network", "--allow-write", "--max-devices", "--max-objects", "--vendor-id", "--generator",
            "--period", "--seed", "--state-dir");
    private static final Set<String> FLAGS = Set.of("--strict");
    private static final Pattern OPTION_NAME = Pattern.compile("--[a-z][a-z-]{0,30}");
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,10}");
    private static final Pattern SIGNED = Pattern.compile("-?[0-9]{1,19}");
    private static final Pattern IPV4 = Pattern.compile("([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})");

    /**
     * Checks the components and copies the list.
     *
     * @throws NullPointerException if a component is {@code null}
     */
    SimulatorOptions {
        Objects.requireNonNull(edeDir, "edeDir");
        Objects.requireNonNull(edePrefix, "edePrefix");
        Objects.requireNonNull(charset, "charset");
        Objects.requireNonNull(bind, "bind");
        Objects.requireNonNull(broadcast, "broadcast");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(gatewayName, "gatewayName");
        allowWrite = List.copyOf(allowWrite);
        Objects.requireNonNull(generator, "generator");
        Objects.requireNonNull(stateDir, "stateDir");
    }

    /**
     * Whether the simulator binds to all interfaces ({@code --bind 0.0.0.0}).
     *
     * @return {@code true} for {@code 0.0.0.0}
     */
    boolean bindsAllInterfaces() {
        return bind.isAnyLocalAddress();
    }

    /**
     * The options of the import.
     *
     * @return strict or not, with the bounds
     */
    EdeImportOptions importOptions() {
        return EdeImportOptions.DEFAULT.withStrict(strict).withBounds(maxDevices, maxObjects);
    }

    /**
     * Reads the command line. {@code --help} is not an option here: the caller answers it first.
     *
     * @param args the arguments, each {@code --name value} or a flag
     * @return the checked options
     * @throws SimulatorException if an option is unknown, given twice, without its value or out of range, if a
     *                            required option is missing, or if two options cannot go together
     */
    static SimulatorOptions parse(String... args) throws SimulatorException {
        Map<String, List<String>> given = collect(args);
        Path edeDir = path("--ede-dir", required(given, "--ede-dir"));
        String edePrefix = prefix(required(given, "--ede-prefix"));
        Charset charset = charset(optional(given, "--charset").orElse(StandardCharsets.UTF_8.name()));
        InetAddress bind = ipv4("--bind", required(given, "--bind"));
        int port = number(given, "--port", 0, 65_535, DEFAULT_PORT);
        Optional<InetAddress> broadcast = optional(given, "--broadcast").isPresent()
                ? Optional.of(ipv4("--broadcast", optional(given, "--broadcast").get())) : Optional.empty();
        if (bind.isAnyLocalAddress() && broadcast.isEmpty()) {
            throw new SimulatorException("--bind 0.0.0.0 needs --broadcast");
        }

        boolean device = given.containsKey("--device");
        boolean gateway = given.containsKey("--gateway");
        if (device == gateway) {
            throw new SimulatorException("give one of --device and --gateway");
        }
        Mode mode = device ? Mode.DEVICE : Mode.GATEWAY;
        int instance = number(given, device ? "--device" : "--gateway", 0, MAX_INSTANCE, 0);
        Optional<String> name = Optional.empty();
        String gatewayName = DEFAULT_GATEWAY_NAME;
        int network = 0;
        int virtualNetwork = 0;
        if (device) {
            refuse(given, "--device", "--gateway-name", "--network", "--virtual-network");
            name = optional(given, "--name").isPresent()
                    ? Optional.of(text("--name", optional(given, "--name").get())) : Optional.empty();
        } else {
            refuse(given, "--gateway", "--name");
            gatewayName = text("--gateway-name", optional(given, "--gateway-name").orElse(DEFAULT_GATEWAY_NAME));
            network = number(given, "--network", 1, 65_534, -1);
            virtualNetwork = number(given, "--virtual-network", 1, 65_534, -1);
            if (network < 0 || virtualNetwork < 0) {
                throw new SimulatorException("--gateway needs --network and --virtual-network");
            }
            if (network == virtualNetwork) {
                throw new SimulatorException("--network and --virtual-network must differ");
            }
        }

        List<InetAddress> allowWrite = new ArrayList<>();
        for (String address : given.getOrDefault("--allow-write", List.of())) {
            allowWrite.add(ipv4("--allow-write", address));
        }
        if (allowWrite.size() > MAX_ALLOWED_WRITERS) {
            throw new SimulatorException("--allow-write: at most " + MAX_ALLOWED_WRITERS + " addresses");
        }

        Optional<Generator> generator = optional(given, "--generator").isPresent()
                ? Optional.of(generator(optional(given, "--generator").get())) : Optional.empty();
        for (String option : List.of("--period", "--seed")) {
            if (generator.isEmpty() && given.containsKey(option)) {
                throw new SimulatorException(option + " needs --generator");
            }
        }
        Optional<Path> stateDir = optional(given, "--state-dir").isPresent()
                ? Optional.of(path("--state-dir", optional(given, "--state-dir").get())) : Optional.empty();

        return new SimulatorOptions(edeDir, edePrefix, charset, bind, port, broadcast, mode, instance, name,
                gatewayName, network, virtualNetwork, allowWrite, given.containsKey("--strict"),
                number(given, "--max-devices", 1, EdeImportOptions.DEFAULT.maxDevices(),
                        EdeImportOptions.DEFAULT.maxDevices()),
                number(given, "--max-objects", 1, EdeImportOptions.DEFAULT.maxObjectsPerDevice(),
                        EdeImportOptions.DEFAULT.maxObjectsPerDevice()),
                number(given, "--vendor-id", 0, 65_535, DEFAULT_VENDOR_ID), generator,
                number(given, "--period", 1, MAX_PERIOD, DEFAULT_PERIOD), seed(given), stateDir);
    }

    /** Groups the values by option, in order. Only {@code --allow-write} can be repeated. */
    private static Map<String, List<String>> collect(String... args) throws SimulatorException {
        Map<String, List<String>> given = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (FLAGS.contains(option)) {
                if (given.putIfAbsent(option, List.of()) != null) {
                    throw new SimulatorException(option + " is given twice");
                }
                continue;
            }
            if (!VALUE_OPTIONS.contains(option)) {
                throw new SimulatorException(OPTION_NAME.matcher(option).matches()
                        ? "unknown option " + option + " (--help gives the usage)"
                        : "argument " + (i + 1) + " is not an option (--help gives the usage)");
            }
            if (i + 1 == args.length) {
                throw new SimulatorException(option + " needs a value");
            }
            List<String> values = given.computeIfAbsent(option, o -> new ArrayList<>());
            if (!values.isEmpty() && !option.equals("--allow-write")) {
                throw new SimulatorException(option + " is given twice");
            }
            values.add(args[++i]);
        }
        return given;
    }

    private static String required(Map<String, List<String>> given, String option) throws SimulatorException {
        return optional(given, option).orElseThrow(() -> new SimulatorException(option + " is required"));
    }

    private static Optional<String> optional(Map<String, List<String>> given, String option) {
        List<String> values = given.get(option);
        return values == null ? Optional.empty() : Optional.of(values.get(0));
    }

    /** Refuses the options that do not go with {@code with}. */
    private static void refuse(Map<String, List<String>> given, String with, String... options)
            throws SimulatorException {
        for (String option : options) {
            if (given.containsKey(option)) {
                throw new SimulatorException(option + " does not go with " + with);
            }
        }
    }

    private static int number(Map<String, List<String>> given, String option, int min, int max, int fallback)
            throws SimulatorException {
        Optional<String> value = optional(given, option);
        if (value.isEmpty()) {
            return fallback;
        }
        String text = value.get();
        long n = UNSIGNED.matcher(text).matches() ? Long.parseLong(text) : -1;
        if (n < min || n > max) {
            throw new SimulatorException(option + ": give a number from " + min + " to " + max);
        }
        return (int) n;
    }

    private static long seed(Map<String, List<String>> given) throws SimulatorException {
        Optional<String> value = optional(given, "--seed");
        if (value.isEmpty()) {
            return DEFAULT_SEED;
        }
        try {
            if (SIGNED.matcher(value.get()).matches()) {
                return Long.parseLong(value.get());
            }
        } catch (NumberFormatException e) {
            // out of the range of a long: refused below
        }
        throw new SimulatorException("--seed: give a 64-bit integer");
    }

    /** An IPv4 address in dotted form; never a host name, so that nothing asks a name server. */
    private static InetAddress ipv4(String option, String text) throws SimulatorException {
        Matcher m = IPV4.matcher(text);
        if (m.matches()) {
            byte[] address = new byte[4];
            boolean valid = true;
            for (int i = 0; i < 4; i++) {
                int octet = Integer.parseInt(m.group(i + 1));
                valid &= octet <= 255;
                address[i] = (byte) octet;
            }
            if (valid) {
                try {
                    return InetAddress.getByAddress(address);
                } catch (UnknownHostException e) {
                    // not reached: four octets are always an address
                }
            }
        }
        throw new SimulatorException(option + ": give an IPv4 address, such as 192.0.2.10");
    }

    private static String text(String option, String text) throws SimulatorException {
        int length = text.codePointCount(0, text.length());
        if (length < 1 || length > MAX_NAME_LENGTH || text.isBlank()) {
            throw new SimulatorException(option + ": give 1 to " + MAX_NAME_LENGTH + " characters");
        }
        return text;
    }

    private static Path path(String option, String text) throws SimulatorException {
        try {
            if (!text.isEmpty()) {
                return Path.of(text);
            }
        } catch (InvalidPathException e) {
            // refused below
        }
        throw new SimulatorException(option + ": give a directory");
    }

    private static String prefix(String text) throws SimulatorException {
        try {
            EdeFile.EDE.fileName(text);
            return text;
        } catch (IllegalArgumentException e) {
            throw new SimulatorException("--ede-prefix: " + e.getMessage());
        }
    }

    private static Charset charset(String text) throws SimulatorException {
        try {
            return Charset.forName(text);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
            throw new SimulatorException("--charset: give a character set of Java, such as UTF-8 or windows-1252");
        }
    }

    private static Generator generator(String text) throws SimulatorException {
        return switch (text) {
            case "ramp" -> Generator.RAMP;
            case "walk" -> Generator.WALK;
            default -> throw new SimulatorException("--generator: give ramp or walk");
        };
    }
}
