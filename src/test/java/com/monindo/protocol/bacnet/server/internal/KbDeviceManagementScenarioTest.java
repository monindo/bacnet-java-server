package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.DeviceManagementCodec;
import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.Password;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.kb.MiniJson;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs the KB lab scenarios DM-001..DM-009 ({@code knowledge-base/scenarios/device-management}) against this server,
 * in process, on the loopback interface. The scenario files are read as they are; this class interprets their
 * steps ({@code dcc}, {@code reinit}, {@code read}, {@code time-sync}, {@code utc-time-sync}, {@code listen},
 * {@code sleep}) and evaluates their checks ({@code eq}, {@code in}, {@code len}) the way the lab runner does:
 * a failed normative check is {@code fail}, a failed non-normative one is {@code differs}. Like the lab, the probe
 * uses a 3 s timeout, no retry, and appends the cleanup steps to the steps; each scenario gets a fresh server
 * ({@code isolation: fresh-server}).
 *
 * <p>The lab's targets set {@code dcc_password} only where the server needs one, so each scenario runs against two
 * targets: a server without a password (the placeholder then disappears from the steps) and a server with one (the
 * placeholder carries it). Both allow device control ({@link DeviceControlPolicy#allowAll()}) and install a
 * reinitialize handler and a time-sync listener. The expected outcome of every (target, scenario) pair is listed in
 * {@link #EXPECTED}, with the reason for each {@code differs}. The outcomes are written to
 * {@code target/kb-dm-scenarios.txt}.
 */
class KbDeviceManagementScenarioTest {

    private static final String PASSWORD = "lab-password";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(3);
    private static final Pattern PATH = Pattern.compile("steps\\[(\\d+)]\\.result\\.([a-z_]+)");
    /** The one filter of this runner: the server's datagrams without its Who-Is (the probe hears only the server). */
    private static final String WITHOUT_WHO_IS = "[?src==${server}:47808&&apdu.service!=who-is]";
    private static final int WHO_IS = 8;

    /** Expected outcome per target and scenario; every {@code differs} carries its reason. */
    private static final Map<String, String> EXPECTED = Map.ofEntries(
            Map.entry("no-password/DM-001", "pass"),
            Map.entry("no-password/DM-002", "pass"),
            Map.entry("no-password/DM-003", "differs: no password configured, so the request's password is ignored"
                    + " and the DCC is executed (simple-ack, no error_code)"),
            Map.entry("no-password/DM-004", "pass"),
            Map.entry("no-password/DM-005", "pass"),
            Map.entry("no-password/DM-006", "pass"),
            Map.entry("no-password/DM-007", "pass"),
            Map.entry("no-password/DM-008", "pass"),
            Map.entry("no-password/DM-009", "pass"),
            Map.entry("password/DM-001", "pass"),
            Map.entry("password/DM-002", "differs: the scenario sends no password, so the DISABLE gets"
                    + " password-failure and the read that follows is answered"),
            Map.entry("password/DM-003", "pass"),
            Map.entry("password/DM-004", "pass"),
            Map.entry("password/DM-005", "pass"),
            Map.entry("password/DM-006", "pass"),
            Map.entry("password/DM-007", "pass"),
            Map.entry("password/DM-008", "pass"),
            Map.entry("password/DM-009", "pass"));

    private static final Map<String, String> REPORT = new ConcurrentSkipListMap<>();

    private BACnetServer server;
    private ServerWireTest.Probe probe;
    private final List<RemoteDeviceControl.Reinitialize> reinitialized = new CopyOnWriteArrayList<>();
    private final List<TimeSynchronization> timeSyncs = new CopyOnWriteArrayList<>();
    private int invokeId;

    static Stream<Arguments> runs() {
        List<Arguments> runs = new ArrayList<>();
        for (String target : List.of("no-password", "password")) {
            for (int i = 1; i <= 9; i++) {
                runs.add(Arguments.of(target, "DM-00" + i));
            }
        }
        return runs.stream();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        if (probe != null) {
            probe.close();
        }
    }

    @AfterAll
    static void writeReport() throws IOException {
        if (REPORT.isEmpty()) {
            return;
        }
        StringBuilder out = new StringBuilder(
                "Device management scenarios DM-001..DM-009 against bacnet-server\n");
        REPORT.forEach((k, v) -> out.append(k).append(": ").append(v).append('\n'));
        Path file = Kb.basedir().resolve("target/kb-dm-scenarios.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, out, StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{1} on the {0} target")
    @MethodSource("runs")
    @Timeout(30)
    @Requirement({"REQ-DCC-001", "REQ-DCC-002", "REQ-DCC-003", "REQ-DCC-004", "REQ-DCC-005", "REQ-RD-001",
            "REQ-RD-002", "REQ-TS-001"})
    void kbScenario(String target, String id) throws Exception {
        Map<String, Object> scenario = Kb.object("scenarios/device-management/" + id + ".json");
        assertThat(scenario.get("id")).isEqualTo(id);
        assertThat(scenario.get("isolation")).isEqualTo("fresh-server");
        String password = target.equals("password") ? PASSWORD : null;
        start(password);

        List<Object> steps = new ArrayList<>(Kb.array(scenario, "steps"));
        steps.addAll(Kb.array(scenario, "cleanup"));
        List<Map<String, Object>> results = new ArrayList<>();
        for (Object step : steps) {
            results.add(run(MiniJson.object(step), password));
        }

        String outcome = "pass";
        List<String> details = new ArrayList<>();
        for (Object c : Kb.array(scenario, "checks")) {
            Map<String, Object> check = MiniJson.object(c);
            String result = check(check, results);
            details.add(check.get("path") + "=" + result);
            if (!result.startsWith("pass")) {
                boolean normative = Boolean.TRUE.equals(check.get("normative"));
                if (normative) {
                    outcome = "fail";
                } else if (!outcome.equals("fail")) {
                    outcome = "differs";
                }
            }
        }
        REPORT.put(target + "/" + id, outcome + " " + details);

        String expected = EXPECTED.get(target + "/" + id);
        assertThat(outcome).as("%s on %s: %s", id, target, details)
                .isEqualTo(expected.contains(":") ? expected.substring(0, expected.indexOf(':')) : expected);
        sideEffects(id, results);
    }

    /** What the scenarios cannot see on the wire: what reached the application callbacks. */
    private void sideEffects(String id, List<Map<String, Object>> results) throws InterruptedException {
        switch (id) {
            case "DM-004", "DM-009" -> {
                if ("simple-ack".equals(results.get(0).get("kind"))) {
                    awaitNonEmpty(reinitialized);
                    assertThat(reinitialized).singleElement()
                            .satisfies(r -> assertThat(r.state()).isEqualTo(ReinitializedState.WARMSTART));
                } else {
                    assertThat(reinitialized).isEmpty();
                }
            }
            case "DM-005" -> assertThat(reinitialized).isEmpty();
            case "DM-006", "DM-007" -> {
                awaitNonEmpty(timeSyncs);
                assertThat(timeSyncs).singleElement()
                        .satisfies(t -> assertThat(t.utc()).isEqualTo(id.equals("DM-007")));
            }
            default -> {
            }
        }
    }

    private static void awaitNonEmpty(List<?> list) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (list.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private void start(String password) throws Exception {
        probe = new ServerWireTest.Probe();
        BACnetServer.Builder b = BACnetServer.builder()
                .device(ServerLoopbackTest.INSTANCE, "DM scenario server")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(probe.port())
                .iAmReply(BACnetServer.IAmReply.UNICAST)
                .announceOnStart(false)
                .deviceControlPolicy(DeviceControlPolicy.allowAll())
                .reinitializeHandler(reinitialized::add)
                .timeSyncListener(timeSyncs::add);
        if (password != null) {
            char[] chars = password.toCharArray();
            b.deviceControlPassword(chars);
            java.util.Arrays.fill(chars, '\0');
        }
        server = b.build();
        ServerLoopbackTest.populate(server);
        server.start();
    }

    // ------------------------------------------------------------------ steps

    private Map<String, Object> run(Map<String, Object> step, String password) throws Exception {
        String op = (String) step.get("op");
        Duration timeout = step.containsKey("timeout")
                ? Duration.ofMillis((long) (((Number) step.get("timeout")).doubleValue() * 1000))
                : DEFAULT_TIMEOUT;
        return switch (op) {
            case "dcc" -> confirmed(ServiceChoice.DEVICE_COMMUNICATION_CONTROL, DeviceManagementCodec.encodeDeviceCommunicationControl(
                    step.containsKey("duration") ? (int) MiniJson.asLong(step.get("duration")) : -1,
                    (int) MiniJson.asLong(step.get("enable_disable")), password(step, password)), timeout);
            case "reinit" -> confirmed(ServiceChoice.REINITIALIZE_DEVICE, DeviceManagementCodec.encodeReinitializeDevice(
                    (int) MiniJson.asLong(step.get("state")), password(step, password)), timeout);
            case "read" -> confirmed(ServiceChoice.READ_PROPERTY, PropertyCodec.encodeReadProperty(
                    object((String) step.get("object")), PropertyReference.of(property((String) step.get("property"))),
                    64), timeout);
            case "time-sync" -> unconfirmed(ServiceChoice.TIME_SYNCHRONIZATION, LocalDateTime.now());
            case "utc-time-sync" -> unconfirmed(ServiceChoice.UTC_TIME_SYNCHRONIZATION,
                    LocalDateTime.now(ZoneOffset.UTC));
            case "listen" -> listen(Duration.ofMillis((long) (((Number) step.get("seconds")).doubleValue() * 1000)));
            case "sleep" -> {
                Thread.sleep((long) (((Number) step.get("seconds")).doubleValue() * 1000));
                yield Map.of();
            }
            default -> throw new AssertionError("step not supported by this runner: " + op);
        };
    }

    /** {@code ${dcc_password}} carries the target's password, or disappears when the target has none. */
    private static Password password(Map<String, Object> step, String targetPassword) {
        Object p = step.get("password");
        if (p == null) {
            return null;
        }
        String value = p.equals("${dcc_password}") ? targetPassword : (String) p;
        return value == null ? null : Password.adopt(value.toCharArray());
    }

    private static ObjectIdentifier object(String spec) {
        String[] parts = spec.split(",");
        assertThat(parts[0]).as("object type in %s", spec).isEqualTo("device");
        int instance = parts[1].equals("${device}") ? ServerLoopbackTest.INSTANCE : Integer.parseInt(parts[1]);
        return ObjectIdentifier.of(ObjectType.DEVICE, instance);
    }

    private static PropertyIdentifier property(String name) {
        return switch (name) {
            case "object-name" -> PropertyIdentifier.OBJECT_NAME;
            case "local-time" -> PropertyIdentifier.LOCAL_TIME;
            default -> throw new AssertionError("property not supported by this runner: " + name);
        };
    }

    private InetSocketAddress target() {
        return server.localAddress();
    }

    private Map<String, Object> confirmed(int service, byte[] params, Duration timeout) throws Exception {
        int id = invokeId++ & 0xFF;
        Apdu.ConfirmedRequest c = new Apdu.ConfirmedRequest(false, false, true, 0, 5, id, 0, 0, service, params);
        probe.send(Frames.unicast(BACnetAddress.ip(target()), true, c), target());
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            ServerWireTest.Received r = left <= 0 ? null : probe.receive(Duration.ofNanos(Math.max(left, 1_000_000)));
            if (r == null) {
                return Map.of("kind", "timeout");
            }
            Map<String, Object> result = answer(r.apdu(), id, service);
            if (result != null) {
                return result;
            }
        }
    }

    /** The lab's result for an answer to (invoke id, service), or null when the datagram answers something else. */
    private static Map<String, Object> answer(Apdu apdu, int id, int service) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        switch (apdu) {
            case Apdu.SimpleAck a when a.invokeId() == id && a.serviceChoice() == service -> out.put("kind", "simple-ack");
            case Apdu.ComplexAck a when a.invokeId() == id && a.serviceChoice() == service ->
                    out.put("kind", "complex-ack");
            case Apdu.Error e when e.invokeId() == id && e.serviceChoice() == service -> {
                BACnetError error = ErrorCodec.decodeError(service, e.parameters(), DecodeLimits.DEFAULT).error();
                out.put("kind", "error");
                out.put("error_class", error.errorClass().name());
                out.put("error_code", error.errorCode().name());
            }
            case Apdu.Reject r when r.invokeId() == id -> out.put("kind", "reject");
            case Apdu.Abort a when a.invokeId() == id -> out.put("kind", "abort");
            case null, default -> {
                return null;
            }
        }
        return out;
    }

    private Map<String, Object> unconfirmed(int service, LocalDateTime now) throws Exception {
        byte[] params = DeviceManagementCodec.encodeTimeSynchronization(
                new BACnetValue.Date(now.getYear(), now.getMonthValue(), now.getDayOfMonth(),
                        now.getDayOfWeek().getValue()),
                new BACnetValue.Time(now.getHour(), now.getMinute(), now.getSecond(), now.getNano() / 10_000_000));
        probe.send(Frames.unicast(BACnetAddress.ip(target()), false, new Apdu.UnconfirmedRequest(service, params)),
                target());
        return Map.of();
    }

    private Map<String, Object> listen(Duration window) throws Exception {
        List<Apdu> received = new ArrayList<>();
        long deadline = System.nanoTime() + window.toNanos();
        long left;
        while ((left = deadline - System.nanoTime()) > 0) {
            ServerWireTest.Received r = probe.receive(Duration.ofNanos(Math.max(left, 1_000_000)));
            if (r != null) {
                received.add(r.apdu());
            }
        }
        return Map.of("received", received);
    }

    // ------------------------------------------------------------------ checks

    private static String check(Map<String, Object> check, List<Map<String, Object>> results) {
        String path = (String) check.get("path");
        boolean withoutWhoIs = path.endsWith(WITHOUT_WHO_IS);
        Matcher m = PATH.matcher(withoutWhoIs ? path.substring(0, path.length() - WITHOUT_WHO_IS.length()) : path);
        if (!m.matches()) {
            throw new AssertionError("path not supported by this runner: " + check.get("path"));
        }
        int index = Integer.parseInt(m.group(1));
        Object actual = index < results.size() ? results.get(index).get(m.group(2)) : null;
        if (withoutWhoIs && actual instanceof List<?> datagrams) {
            actual = datagrams.stream()
                    .filter(a -> !(a instanceof Apdu.UnconfirmedRequest u && u.serviceChoice() == WHO_IS))
                    .toList();
        }
        boolean ok;
        if (check.containsKey("absent")) {
            ok = actual == null || actual instanceof List<?> l && l.isEmpty();
        } else if (actual == null) {
            ok = false;
        } else if (check.containsKey("eq")) {
            ok = actual.equals(check.get("eq"));
        } else if (check.containsKey("in")) {
            ok = MiniJson.array(check.get("in")).contains(actual);
        } else if (check.containsKey("len")) {
            ok = actual instanceof List<?> l && l.size() == MiniJson.asLong(check.get("len"));
        } else {
            throw new AssertionError("check not supported by this runner: " + check);
        }
        return (ok ? "pass(" : "no(") + (actual == null ? "<missing>" : actual) + ")";
    }
}
