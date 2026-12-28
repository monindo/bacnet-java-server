package com.monindo.protocol.bacnet.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Compiles the examples of docs/how-to/record-trends.md, and runs them on the loopback address. */
class TrendGuideTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static void options(BACnetServer.Builder builder, Set<InetAddress> operators) {
        builder.writePolicy(WritePolicy.fromAddresses(operators));                    // a set of InetAddress
        builder.allowRemoteLogMembers(true);
    }

    private static void objects(BACnetServer server) {
        ObjectIdentifier temperature = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
        server.addObject(LocalObject.analogInput(1, "Room temperature").units(62).build());   // 62: degrees Celsius
        server.addObject(LocalObject.trendLog(1, "Temperature history")
                .logDeviceObjectProperty(temperature, PropertyIdentifier.PRESENT_VALUE)
                .logInterval(Duration.ofMinutes(5))
                .alignIntervals(Duration.ZERO)     // at 10:00, 10:05, 10:10
                .bufferSize(2_016)                 // 7 days
                .build());
        server.addObject(LocalObject.trendLog(2, "Temperature changes")
                .logDeviceObjectProperty(temperature, PropertyIdentifier.PRESENT_VALUE)
                .logChanges(0.5f)                  // each 0.5 degrees
                .build());
        ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
        server.addObject(LocalObject.analogValue(1, "Setpoint").writable().build());
        server.addObject(LocalObject.trendLogMultiple(1, "Room history")
                .logMember(temperature, PropertyIdentifier.PRESENT_VALUE)
                .logMember(setpoint, PropertyIdentifier.PRESENT_VALUE)
                .logInterval(Duration.ofMinutes(15))
                .bufferSize(2_880)                 // 30 days
                .build());
        server.addObject(LocalObject.trendLog(3, "Outside air")
                .logDeviceObjectProperty(new DeviceObjectPropertyReference(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 7),
                        PropertyIdentifier.PRESENT_VALUE, Optional.empty(),
                        Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 5001))))
                .logInterval(Duration.ofMinutes(10))
                .build());
    }

    @Test
    void theExamplesOfTheGuideWork() throws Exception {
        BACnetServer.Builder builder = BACnetServer.builder().device(1234, "Gateway").vendor(999, "Example")
                .bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0).announceOnStart(false);
        options(builder, Set.of(LOOPBACK));
        try (BACnetServer server = builder.build()) {
            objects(server);
            server.start();
            server.logRecord(ObjectIdentifier.of(ObjectType.TREND_LOG_MULTIPLE, 1), Instant.now(),
                    List.of(new BACnetValue.Real(20.5f), new BACnetValue.Real(21f)));     // one value for each member
            assertThat(server.logRecord(ObjectIdentifier.of(ObjectType.TREND_LOG_MULTIPLE, 1), Instant.now(),
                    List.of(BACnetValue.Null.INSTANCE, BACnetValue.Null.INSTANCE))).isTrue();
        }
    }

    @Test
    void eachCodeLineOfTheGuideIsCompiled() throws Exception {
        String guide = Files.readString(Kb.basedir().resolve("docs/how-to/record-trends.md"), StandardCharsets.UTF_8);
        Set<String> compiled = Files.readString(Kb.basedir().resolve(
                "src/test/java/com/monindo/protocol/bacnet/server/docs/TrendGuideTest.java"), StandardCharsets.UTF_8)
                .lines().map(String::strip).collect(Collectors.toSet());
        List<String> missing = new ArrayList<>();
        boolean inCode = false;
        for (String line : guide.lines().toList()) {
            if (line.startsWith("```")) {
                inCode = line.equals("```java");
            } else if (inCode && !line.isBlank() && !compiled.contains(line.strip())) {
                missing.add(line.strip());
            }
        }
        assertThat(missing).as("code lines of the guide that this test does not compile").isEmpty();
    }
}
