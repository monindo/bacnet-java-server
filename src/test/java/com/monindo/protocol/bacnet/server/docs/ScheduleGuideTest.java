package com.monindo.protocol.bacnet.server.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.kb.Kb;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.CalendarEntry;
import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.Datatypes;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import com.monindo.protocol.bacnet.type.TimeValue;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Compiles the examples of docs/how-to/run-schedules.md, and runs them on the loopback address. */
class ScheduleGuideTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static void options(BACnetServer.Builder builder, Set<InetAddress> operators, Set<BACnetAddress> trusted,
                                DocExamplesTest.Plc plc) {
        builder.scheduledWriteListener(w -> plc.apply(w.target().objectIdentifier(), w.value()));
        builder.writePolicy(WritePolicy.fromAddresses(operators))                 // a set of InetAddress
                .listElementPolicy(change -> trusted.contains(change.peer()));     // a set of BACnetAddress
        builder.allowRemoteScheduleTargets(true);
        builder.clock(Clock.system(ZoneId.of("Europe/Paris")));
    }

    private static void objects(BACnetServer server) {
        server.addObject(LocalObject.analogValue(1, "Setpoint").commandable()
                .relinquishDefault(new BACnetValue.Real(18f)).build());
        BACnetValue.Date christmas = new BACnetValue.Date(BACnetValue.Date.UNSPECIFIED, 12, 25,
                BACnetValue.Date.UNSPECIFIED);                            // each year
        server.addObject(LocalObject.calendar(1, "Holidays")
                .dateList(List.of(new CalendarEntry.OfDate(christmas))).build());
        DailySchedule work = new DailySchedule(List.of(
                new TimeValue(new BACnetValue.Time(7, 0, 0, 0), new BACnetValue.Real(21f)),
                new TimeValue(new BACnetValue.Time(19, 0, 0, 0), BACnetValue.Null.INSTANCE)));
        DailySchedule closed = new DailySchedule(List.of());
        SpecialEvent holiday = new SpecialEvent(
                new SpecialEventPeriod.OfCalendarReference(ObjectIdentifier.of(ObjectType.CALENDAR, 1)),
                List.of(new TimeValue(new BACnetValue.Time(0, 0, 0, 0), new BACnetValue.Real(16f))),
                10);                                                      // 1 (first) to 16
        server.addObject(LocalObject.schedule(1, "Office hours")
                .weeklySchedule(List.of(work, work, work, work, work, closed, closed))   // Monday first
                .exceptionSchedule(List.of(holiday))
                .scheduleTarget(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1))
                .priorityForWriting(Priority.of(14))
                .build());
        server.setProperty(ObjectIdentifier.of(ObjectType.CALENDAR, 1), PropertyIdentifier.DATE_LIST,
                Datatypes.listOf(CalendarEntry.TYPE).encode(List.of(new CalendarEntry.OfDate(christmas))));
    }

    @Test
    void theExamplesOfTheGuideWork() throws Exception {
        BACnetServer.Builder builder = BACnetServer.builder().device(1234, "Gateway").vendor(999, "Example")
                .bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0).announceOnStart(false);
        options(builder, Set.of(LOOPBACK), Set.of(), (object, value) -> { });
        try (BACnetServer server = builder.build()) {
            objects(server);
            server.start();
            assertThat(server.presentValue(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1)))
                    .isIn(new BACnetValue.Real(16f), new BACnetValue.Real(18f), new BACnetValue.Real(21f));
            assertThat(server.statistics().scheduledWritesFailed()).isZero();
        }
    }

    private static void relay(BACnetServer.Builder builder, BACnetClient client, DeviceIdentifier boiler,
                              ObjectIdentifier relay, ObjectIdentifier setpoint, Consumer<String> log) {
        builder.scheduledWriteListener(w -> {
            if (w.target().objectIdentifier().equals(relay) && w.failure().isEmpty()) {
                client.writeProperty(boiler, setpoint, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), w.value())
                        .whenComplete((ok, failure) -> {
                            if (failure != null) {
                                log.accept("the boiler does not have " + w.value() + ": " + failure.getMessage());
                            }
                        });
            }
        });
    }

    private static void relayObjects(BACnetServer server, DailySchedule week) {
        ObjectIdentifier relay = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 10);
        server.addObject(LocalObject.analogValue(10, "Boiler setpoint relay").commandable().build());
        server.addObject(LocalObject.schedule(2, "Boiler hours")
                .weeklySchedule(List.of(week, week, week, week, week, week, week))
                .scheduleDefault(new BACnetValue.Real(16f))      // never Null: the boiler cannot take it
                .scheduleTarget(relay)
                .build());
    }

    @Test
    void theRelayWritesTheOtherDeviceWithoutAPriority() throws Exception {
        ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 2);
        DeviceIdentifier boiler = DeviceIdentifier.of(1235);
        List<RemoteWrite> writes = new CopyOnWriteArrayList<>();
        List<String> log = new CopyOnWriteArrayList<>();
        BACnetServer.Builder builder = BACnetServer.builder().device(1234, "Gateway").vendor(999, "Example")
                .bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0).announceOnStart(false);
        try (BACnetServer device = BACnetServer.builder().device(1235, "Boiler").vendor(999, "Example")
                .bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0).announceOnStart(false)
                .writePolicy(WritePolicy.allowAll()).writeListener(writes::add).build();
                BACnetClient client = BACnetClient.builder().bindAddress(LOOPBACK).broadcastAddress(LOOPBACK).port(0)
                        .build()) {
            device.addObject(LocalObject.analogValue(2, "Setpoint").writable().build());
            device.start();
            client.connect();
            client.registerDevice(boiler, BACnetAddress.ip(device.localAddress()));
            relay(builder, client, boiler, ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 10), setpoint, log::add);
            try (BACnetServer server = builder.build()) {
                relayObjects(server, new DailySchedule(List.of()));
                server.start();
                for (int i = 0; i < 250 && writes.isEmpty(); i++) {
                    Thread.sleep(20);
                }
            }
            assertThat(log).isEmpty();
            assertThat(writes).isNotEmpty().allSatisfy(w -> assertThat(w.optionalPriority()).isEmpty());
            assertThat(device.presentValue(setpoint)).isEqualTo(new BACnetValue.Real(16f));
        }
    }

    @Test
    void eachCodeLineOfTheGuideIsCompiled() throws Exception {
        String guide = Files.readString(Kb.basedir().resolve("docs/how-to/run-schedules.md"), StandardCharsets.UTF_8);
        Set<String> compiled = Files.readString(Kb.basedir().resolve(
                "src/test/java/com/monindo/protocol/bacnet/server/docs/ScheduleGuideTest.java"), StandardCharsets.UTF_8)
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
