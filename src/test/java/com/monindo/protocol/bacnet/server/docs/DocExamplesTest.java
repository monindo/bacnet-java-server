package com.monindo.protocol.bacnet.server.docs;

import com.monindo.protocol.bacnet.ReinitializedState;
import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdePoint;
import com.monindo.protocol.bacnet.ede.EdeReadOptions;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.VirtualNetwork;
import com.monindo.protocol.bacnet.server.EdeDevice;
import com.monindo.protocol.bacnet.server.EdeImport;
import com.monindo.protocol.bacnet.server.EdeImportException;
import com.monindo.protocol.bacnet.server.EdeImportIssue;
import com.monindo.protocol.bacnet.server.EdeImportOptions;
import java.nio.file.Path;
import java.util.Map;
import com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.ObjectManagementPolicy;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The example of docs/reference/api-overview.md, kept here so that the compiler checks it. The method is never run (it binds a
 * real interface); the test only checks that the example's key lines are still in the document.
 */
class DocExamplesTest {

    /** Stands for the application's process interface in the example. */
    interface Plc {
        void apply(ObjectIdentifier object, BACnetValue value);
    }

    @SuppressWarnings("unused")
    static void apiExample(InetAddress supervisor, Plc plc) throws Exception {
        BACnetServer server = BACnetServer.builder()
                .device(1234, "Gateway")
                .vendor(999, "Example")
                .bindAddress(InetAddress.getByName("192.0.2.5"))        // required: no default interface
                .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor))) // default: WritePolicy.denyAll()
                .writeListener(w -> plc.apply(w.object(), w.value()))      // runs on the callback executor
                .build();
        server.addObject(LocalObject.analogInput(1, "Outside air").units(62).covIncrement(0.5f).build());
        server.addObject(LocalObject.analogOutput(1, "Valve").range(0f, 100f).build());
        server.start();
        server.updatePresentValue(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1), new BACnetValue.Real(12.5f));
    }

    /** Stands for the application's restart logic. */
    interface Restarter {
        void request(ReinitializedState state);
    }

    /** Stands for the application's clock management. */
    interface Clock {
        void offer(BACnetValue.Date date, BACnetValue.Time time, boolean utc);
    }

    static char[] loadPassword() {
        return "example".toCharArray();
    }

    @SuppressWarnings("unused")
    static void deviceManagementExample(InetAddress supervisor, Restarter restarter, Clock clock) throws Exception {
        char[] password = loadPassword();                          // optional; 1..20 characters, clear text on the wire
        BACnetServer server = BACnetServer.builder()
                .device(1234, "Gateway").vendor(999, "Example").bindAddress(InetAddress.getByName("192.0.2.5"))
                .deviceControlPolicy(DeviceControlPolicy.fromAddresses(Set.of(supervisor))) // default: denyAll()
                .deviceControlPassword(password)                     // copied: clear your array afterwards
                .reinitializeHandler(r -> restarter.request(r.state())) // after the SimpleACK; the server restarts nothing
                .timeSyncListener(t -> clock.offer(t.date(), t.time(), t.utc())) // never answered, no clock set
                .build();
        java.util.Arrays.fill(password, '\0');
    }

    @SuppressWarnings("unused")
    static void servicesExample(InetAddress supervisor) throws Exception {
        BACnetServer server = BACnetServer.builder()
                .device(1234, "Gateway").vendor(999, "Example").bindAddress(InetAddress.getByName("192.0.2.5"))
                .objectManagementPolicy(ObjectManagementPolicy.fromAddresses(Set.of(supervisor))) // default: denyAll()
                .fileWritePolicy(FileWritePolicy.fromAddresses(Set.of(supervisor)))               // default: denyAll()
                .alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy.allowAll())               // default: denyAll()
                .build();
        ObjectIdentifier log = ObjectIdentifier.of(ObjectType.TREND_LOG, 1);
        ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 2);
        server.addObject(LocalObject.trendLog(1, "Outside air log").bufferSize(1440).build());
        server.addObject(LocalObject.file(1, "Config").fileType("text/plain").maxFileSize(4096).build());
        server.addObject(LocalObject.analogInput(2, "Supply temperature")
                .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100)).build());
        server.start();
        server.logRecord(log, Instant.now(), new BACnetValue.Real(12.5f));
        server.setEventState(supply, EventState.HIGH_LIMIT, Instant.now());
    }

    @Test
    void exampleIsStillInTheDocument() throws Exception {
        String api = Files.readString(Kb.basedir().resolve("docs/reference/api-overview.md"), StandardCharsets.UTF_8);
        assertThat(api).contains(".writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))")
                .contains(".writeListener(w -> plc.apply(w.object(), w.value()))")
                .contains("server.addObject(LocalObject.analogInput(1, \"Outside air\").units(62).covIncrement(0.5f).build());")
                .contains("server.updatePresentValue(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1), new BACnetValue.Real(12.5f));")
                .contains(".deviceControlPolicy(DeviceControlPolicy.fromAddresses(Set.of(supervisor)))")
                .contains(".deviceControlPassword(password)")
                .contains(".reinitializeHandler(r -> restarter.request(r.state()))")
                .contains(".timeSyncListener(t -> clock.offer(t.date(), t.time(), t.utc()))")
                .contains("java.util.Arrays.fill(password, '\\0');")
                .contains(".objectManagementPolicy(ObjectManagementPolicy.fromAddresses(Set.of(supervisor)))")
                .contains(".eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100)).build());")
                .contains("server.logRecord(log, Instant.now(), new BACnetValue.Real(12.5f));")
                .contains("server.setEventState(supply, EventState.HIGH_LIMIT, Instant.now());");
    }

    /** Stands for the application's process interface in the EDE guide. */
    interface Points {
        void bind(String address, ObjectIdentifier object);
    }

    /**
     * The examples of docs/how-to/load-objects-from-an-ede-file.md, in the order of the page. The method is never run
     * (it binds a documentation address); {@link #edeGuideIsCompiled()} checks that each code line of the page is here.
     */
    @SuppressWarnings({"unused", "resource"})
    static void edeGuide(VirtualNetwork virtual, InetAddress supervisor, System.Logger log, Points plc)
            throws Exception {
        EdeSet set = Ede.readSet(Path.of("/etc/plant/ede"), "Plant", EdeReadOptions.of(StandardCharsets.UTF_8));

        EdeDevice boiler = EdeImport.device(set, 6001, EdeImportOptions.DEFAULT);
        BACnetServer server = BACnetServer.builder()
                .bindAddress(InetAddress.getByName("192.0.2.30"))
                .device(boiler.instance(), boiler.name().orElse("Boiler"))
                .vendor(999, "Example")
                .build();
        boiler.objects().forEach(server::addObject);
        server.start();

        for (EdeDevice d : EdeImport.devices(set, EdeImportOptions.DEFAULT)) {
            BACnetNode node = BACnetNode.builder()
                    .virtualNetwork(virtual)
                    .device(d.instance(), d.name().orElse("device " + d.instance()))
                    .vendor(999, "Example")
                    .build();
            BACnetServer device = BACnetServer.builder()
                    .node(node)
                    .build();
            d.objects().forEach(device::addObject);
            device.start();
        }

        for (EdeImportIssue issue : boiler.issues()) {
            log.log(System.Logger.Level.WARNING, "EDE row not kept: " + issue);
        }

        try {
            EdeImport.device(set, 6001, EdeImportOptions.DEFAULT.withStrict(true));
        } catch (EdeImportException e) {
            log.log(System.Logger.Level.ERROR, "EDE set refused: " + e.getMessage());
        }

        EdeImportOptions bounded = EdeImportOptions.DEFAULT.withBounds(50, 2000);
        EdeImportOptions alarms = EdeImportOptions.DEFAULT.withEventPriority(100);

        BACnetServer guarded = BACnetServer.builder()
                .bindAddress(InetAddress.getByName("192.0.2.30"))
                .device(boiler.instance(), boiler.name().orElse("Boiler"))
                .vendor(999, "Example")
                .writePolicy(WritePolicy.fromAddresses(Set.of(supervisor)))
                .build();

        for (Map.Entry<ObjectIdentifier, EdePoint> row : boiler.points().entrySet()) {
            row.getValue().vendorAddress().ifPresent(address -> plc.bind(address, row.getKey()));
        }
    }

    /**
     * Each code line of the EDE guide is a line of {@link #edeGuide}: the guide shows only compiled code. A line may
     * differ in its variable name only where the guide reuses {@code server} for one server per section.
     */
    @Test
    void edeGuideIsCompiled() throws Exception {
        String guide = Files.readString(Kb.basedir().resolve("docs/how-to/load-objects-from-an-ede-file.md"),
                StandardCharsets.UTF_8);
        String source = Files.readString(Kb.basedir()
                .resolve("src/test/java/com/monindo/protocol/bacnet/server/docs/DocExamplesTest.java"),
                StandardCharsets.UTF_8);
        java.util.Set<String> compiled = source.lines().map(String::strip).collect(java.util.stream.Collectors.toSet());
        java.util.List<String> missing = new java.util.ArrayList<>();
        boolean inCode = false;
        for (String line : guide.lines().toList()) {
            if (line.startsWith("```")) {
                inCode = line.equals("```java");
                continue;
            }
            String code = line.strip();
            if (!inCode || code.isEmpty()) {
                continue;
            }
            String renamed = code.replace("BACnetServer server = BACnetServer.builder()",
                    "BACnetServer guarded = BACnetServer.builder()");
            String inLoop = code.replace("BACnetServer server", "BACnetServer device")
                    .replace("server::addObject", "device::addObject").replace("server.start()", "device.start()");
            if (!compiled.contains(code) && !compiled.contains(renamed) && !compiled.contains(inLoop)) {
                missing.add(code);
            }
        }
        assertThat(missing).as("code lines of the EDE guide that DocExamplesTest does not compile").isEmpty();
    }
}
