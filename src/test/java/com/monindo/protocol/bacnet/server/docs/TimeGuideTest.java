package com.monindo.protocol.bacnet.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.TimeMaster;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.Recipient;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Compiles the examples of docs/how-to/send-the-time.md, and runs them on the loopback address. */
class TimeGuideTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static void options(BACnetServer.Builder builder, Set<InetAddress> operators, Set<BACnetAddress> trusted) {
        builder.clock(Clock.system(ZoneId.of("Europe/Paris")));
        Recipient controller = new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 5001));
        builder.timeMaster(TimeMaster.builder()
                .utcRecipients(List.of(controller))                  // UTC
                .recipients(List.of(TimeMaster.LOCAL_BROADCAST))     // the local time, to the local network
                .interval(Duration.ofHours(1))
                .alignIntervals(Duration.ofMinutes(5))               // at 00:05, 01:05, 02:05
                .build());
        builder.writePolicy(WritePolicy.fromAddresses(operators))                 // a set of InetAddress
                .listElementPolicy(change -> trusted.contains(change.peer()));     // a set of BACnetAddress
    }

    @Test
    void theExamplesOfTheGuideWork() throws Exception {
        BACnetServer.Builder builder = BACnetServer.builder().device(1234, "Gateway").vendor(999, "Example")
                .bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0).announceOnStart(false);
        options(builder, Set.of(LOOPBACK), Set.of());
        try (BACnetServer server = builder.build()) {
            server.start();
            server.sendTimeSynchronization();
            server.setProperty(ObjectIdentifier.of(ObjectType.DEVICE, 1234),
                    PropertyIdentifier.TIME_SYNCHRONIZATION_INTERVAL, new BACnetValue.Unsigned(30));
            assertThat(server.statistics().timeSynchronizationsSent()).as("the broadcast").isEqualTo(1);
        }
    }

    @Test
    void eachCodeLineOfTheGuideIsCompiled() throws Exception {
        String guide = Files.readString(Kb.basedir().resolve("docs/how-to/send-the-time.md"), StandardCharsets.UTF_8);
        Set<String> compiled = Files.readString(Kb.basedir().resolve(
                "src/test/java/com/monindo/protocol/bacnet/server/docs/TimeGuideTest.java"), StandardCharsets.UTF_8)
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
