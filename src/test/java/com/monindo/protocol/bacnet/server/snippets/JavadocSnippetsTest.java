package com.monindo.protocol.bacnet.server.snippets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.type.DailySchedule;
import com.monindo.protocol.bacnet.type.SpecialEvent;
import com.monindo.protocol.bacnet.type.SpecialEventPeriod;
import com.monindo.protocol.bacnet.type.TimeValue;
import java.time.Clock;
import java.time.ZoneOffset;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.client.Blocking;
import com.monindo.protocol.bacnet.ede.Ede;
import com.monindo.protocol.bacnet.ede.EdeFormatException;
import com.monindo.protocol.bacnet.ede.EdeReadOptions;
import com.monindo.protocol.bacnet.ede.EdeSet;
import com.monindo.protocol.bacnet.link.InMemoryNetwork;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.EdeDevice;
import com.monindo.protocol.bacnet.server.EdeImport;
import com.monindo.protocol.bacnet.server.EdeImportException;
import com.monindo.protocol.bacnet.server.EdeImportOptions;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WriteHandler;
import com.monindo.protocol.bacnet.server.TimeMaster;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.type.Recipient;
import java.io.IOException;
import com.monindo.protocol.bacnet.type.ExtendedNotificationParameter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * The code examples of the Javadoc. The Javadoc shows the regions between {@code @start} and {@code @end}. The tests
 * run the regions; the examples that serve a documentation address only have to compile. DocsConsistencyTest checks
 * that each example of the Javadoc names a region of this class, and that an inline copy in module-info.java is the
 * same as its region.
 */
class JavadocSnippetsTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    static BACnetServer quickStart() throws BACnetException, UnknownHostException {
        // @start region=quick-start
        BACnetServer server = BACnetServer.builder()
                .bindAddress(InetAddress.getByName("192.0.2.30"))   // the interface on the BACnet network
                .device(260001, "Boiler room")
                .vendor(999, "Example vendor")                      // your Vendor_Identifier
                .build();
        ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
        server.addObject(LocalObject.analogInput(1, "Supply temperature").units(62).build());   // 62: degrees Celsius
        server.start();

        server.updatePresentValue(supply, new BACnetValue.Real(21.5f));   // each time the process changes
        // @end
        return server;
    }

    static void addObjects(BACnetServer server) {
        // @start region=add-objects
        server.addObject(LocalObject.analogInput(1, "Supply temperature")
                .units(62)              // degrees Celsius
                .covIncrement(0.5f)     // a COV notification for each change of 0.5 or more
                .build());
        server.addObject(LocalObject.binaryOutput(1, "Pump").build());   // an output is commandable
        server.addObject(LocalObject.analogValue(1, "Setpoint").presentValue(21f).commandable().build());
        // @end
    }

    @Test
    void servesTheObjects() throws Exception {
        try (InMemoryNetwork network = new InMemoryNetwork();
             BACnetNode serverNode = BACnetNode.builder().dataLink(network.link(new byte[] {1}))
                     .device(260001, "Boiler room").vendor(999, "Example vendor").build();
             BACnetNode clientNode = BACnetNode.builder().dataLink(network.link(new byte[] {2})).build();
             BACnetServer server = BACnetServer.builder().node(serverNode)
                     .writePolicy(WritePolicy.allowAll()).build();
             BACnetClient client = BACnetClient.builder().node(clientNode).build()) {
            addObjects(server);
            server.start();
            client.connect();
            DeviceIdentifier device = DeviceIdentifier.of(260001);
            ObjectIdentifier supply = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
            ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);

            server.updatePresentValue(supply, new BACnetValue.Real(21.5f));
            assertThat(Blocking.await(client.readProperty(device, supply, PropertyIdentifier.PRESENT_VALUE), WAIT))
                    .isEqualTo(new BACnetValue.Real(21.5f));

            Blocking.await(client.writeProperty(device, setpoint, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                    new BACnetValue.Real(19f), Priority.of(8)), WAIT);
            assertThat(server.presentValue(setpoint)).isEqualTo(new BACnetValue.Real(19f));
        }
    }

    static WritePolicy writePolicy() throws UnknownHostException {
        // @start region=write-policy
        WritePolicy policy = WritePolicy.fromAddresses(List.of(InetAddress.getByName("192.0.2.10")))  // the supervisor
                .and(write -> write.object().type().equals(ObjectType.ANALOG_VALUE));                   // setpoints only
        // @end
        return policy;
    }

    @Test
    void thePolicyPermitsTheSupervisorOnSetpoints() throws UnknownHostException {
        WritePolicy policy = writePolicy();
        assertThat(policy.permits(write("192.0.2.10", ObjectType.ANALOG_VALUE))).isTrue();
        assertThat(policy.permits(write("192.0.2.10", ObjectType.BINARY_OUTPUT))).isFalse();
        assertThat(policy.permits(write("192.0.2.66", ObjectType.ANALOG_VALUE))).isFalse();
    }

    /** The application's own action on the plant, for the write-handler example. */
    interface Plant {
        /** {@code true} when the plant carried out the command. */
        boolean command(ObjectIdentifier object, BACnetValue value);
    }

    static WriteHandler writeHandler(Plant plant, Executor executor) {
        // @start region=write-handler
        WriteHandler handler = write -> CompletableFuture.supplyAsync(() ->
                plant.command(write.object(), write.value())                  // the application's own action
                        ? Optional.<BACnetError>empty()                       // done: the server applies the write
                        : Optional.of(new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM)),
                executor);                                                    // never on the request worker
        // @end
        return handler;
    }

    @Test
    void theHandlerRefusesWhatThePlantCannotDo() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (InMemoryNetwork network = new InMemoryNetwork();
             BACnetNode serverNode = BACnetNode.builder().dataLink(network.link(new byte[] {1}))
                     .device(260001, "Boiler room").vendor(999, "Example vendor").build();
             BACnetNode clientNode = BACnetNode.builder().dataLink(network.link(new byte[] {2})).build();
             BACnetServer server = BACnetServer.builder().node(serverNode).writePolicy(WritePolicy.allowAll())
                     .writeHandler(writeHandler((object, value) -> value.equals(new BACnetValue.Enumerated(1)),
                             executor)).build();
             BACnetClient client = BACnetClient.builder().node(clientNode).build()) {
            addObjects(server);
            server.start();
            client.connect();
            DeviceIdentifier device = DeviceIdentifier.of(260001);
            ObjectIdentifier pump = ObjectIdentifier.of(ObjectType.BINARY_OUTPUT, 1);
            PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);

            Blocking.await(client.writeProperty(device, pump, pv, new BACnetValue.Enumerated(1), Priority.of(8)), WAIT);
            assertThat(server.presentValue(pump)).isEqualTo(new BACnetValue.Enumerated(1));
            assertThatThrownBy(() -> Blocking.await(client.writeProperty(device, pump, pv,
                    new BACnetValue.Enumerated(0), Priority.of(8)), WAIT))
                    .isInstanceOfSatisfying(BACnetErrorException.class, e -> assertThat(e.error())
                            .isEqualTo(new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM)));
            assertThat(server.presentValue(pump)).isEqualTo(new BACnetValue.Enumerated(1));
        } finally {
            executor.shutdownNow();
        }
    }

    private static RemoteWrite write(String from, ObjectType type) throws UnknownHostException {
        BACnetAddress peer = BACnetAddress.ip(InetAddress.getByName(from), BACnetAddress.DEFAULT_PORT);
        return new RemoteWrite(Instant.now(), peer, ObjectIdentifier.of(type, 1),
                PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), new BACnetValue.Real(1f), Priority.of(8));
    }

    static BACnetServer edeImport(System.Logger log) throws IOException, EdeFormatException, EdeImportException,
            BACnetException {
        // @start region=ede-import
        EdeSet set = Ede.readSet(Path.of("site"), "Plant", EdeReadOptions.of(StandardCharsets.UTF_8));
        EdeDevice boiler = EdeImport.device(set, 6001, EdeImportOptions.DEFAULT);
        boiler.issues().forEach(issue -> log.log(System.Logger.Level.WARNING, "not kept: " + issue));
        BACnetServer server = BACnetServer.builder()
                .bindAddress(InetAddress.getByName("192.0.2.30"))
                .device(boiler.instance(), boiler.name().orElse("Boiler"))
                .vendor(999, "Example vendor")
                .build();                                      // writes stay refused: no policy is set
        boiler.objects().forEach(server::addObject);
        server.start();
        // @end
        return server;
    }

    @Test
    void issueAlert() {
        try (BACnetServer server = BACnetServer.builder().device(6001, "Boiler").vendor(999, "Example vendor")
                .bindAddress(InetAddress.getLoopbackAddress()).build()) {
            // @start region=issue-alert
            server.addObject(LocalObject.notificationClass(1, "Maintenance").build());
            server.addObject(LocalObject.alertEnrollment(1, "Maintenance messages")
                    .eventReporting(LocalObject.EventReporting.alerts(1, 200)).build());

            server.issueAlert(ObjectIdentifier.of(ObjectType.ALERT_ENROLLMENT, 1),
                    ObjectIdentifier.of(ObjectType.DEVICE, 6001),            // the alert is about the device
                    12,                                                      // your number for "filter changed"
                    List.of(new ExtendedNotificationParameter.OfUnsigned(3))); // filter 3
            // @end
            assertThat(server.objects()).hasSize(3);
        }
    }

    static LocalObject schedule() {
        // @start region=schedule
        // Monday to Friday, 07:00 to 19:00: 21 degrees. Else the schedule releases its priority.
        DailySchedule work = new DailySchedule(List.of(
                new TimeValue(new BACnetValue.Time(7, 0, 0, 0), new BACnetValue.Real(21f)),
                new TimeValue(new BACnetValue.Time(19, 0, 0, 0), BACnetValue.Null.INSTANCE)));
        DailySchedule closed = new DailySchedule(List.of());

        // On the dates of calendar 1: 16 degrees, whatever the day of the week.
        SpecialEvent holiday = new SpecialEvent(
                new SpecialEventPeriod.OfCalendarReference(ObjectIdentifier.of(ObjectType.CALENDAR, 1)),
                List.of(new TimeValue(new BACnetValue.Time(0, 0, 0, 0), new BACnetValue.Real(16f))),
                10);   // the event priority: 1 (first) to 16

        LocalObject schedule = LocalObject.schedule(1, "Office hours")
                .weeklySchedule(List.of(work, work, work, work, work, closed, closed))   // Monday first
                .exceptionSchedule(List.of(holiday))
                .scheduleTarget(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1))         // a commandable setpoint
                .priorityForWriting(Priority.of(14))
                .build();
        // @end
        return schedule;
    }

    @Test
    void theScheduleCommandsTheSetpoint() throws Exception {
        ObjectIdentifier setpoint = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
        // A Friday at noon.
        Clock noon = Clock.fixed(Instant.parse("2027-01-15T12:00:00Z"), ZoneOffset.UTC);
        try (InMemoryNetwork network = new InMemoryNetwork();
             BACnetNode node = BACnetNode.builder().dataLink(network.link(new byte[] {1}))
                     .device(260001, "Boiler room").vendor(999, "Example vendor").build();
             BACnetServer server = BACnetServer.builder().node(node).clock(noon).build()) {
            server.addObject(LocalObject.analogValue(1, "Setpoint").presentValue(18f).commandable().build());
            server.addObject(LocalObject.calendar(1, "Holidays").build());
            server.addObject(schedule());
            server.start();
            assertThat(server.presentValue(setpoint)).isEqualTo(new BACnetValue.Real(21f));
        }
    }

    static LocalObject trendLogMultiple() {
        // @start region=trend-log-multiple
        // Every 15 minutes, on the quarter of an hour: the temperature and the setpoint of a room in one record.
        LocalObject log = LocalObject.trendLogMultiple(1, "Room 101 history")
                .logMember(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1), PropertyIdentifier.PRESENT_VALUE)
                .logMember(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1), PropertyIdentifier.PRESENT_VALUE)
                .logInterval(Duration.ofMinutes(15))
                .alignIntervals(Duration.ZERO)
                .bufferSize(2_880)   // 30 days
                .build();
        // @end
        return log;
    }

    static TimeMaster timeMaster() {
        // @start region=time-master
        // Each hour, on the hour: UTC to device 5001, and the local time to every device of the local network.
        TimeMaster master = TimeMaster.builder()
                .utcRecipients(List.of(new Recipient.OfDevice(ObjectIdentifier.of(ObjectType.DEVICE, 5001))))
                .recipients(List.of(TimeMaster.LOCAL_BROADCAST))
                .interval(Duration.ofHours(1))
                .alignIntervals(Duration.ZERO)
                .build();
        // @end
        return master;
    }

    @Test
    void theTimeMasterSendsEachHour() {
        assertThat(timeMaster().interval()).isEqualTo(Duration.ofHours(1));
        assertThat(timeMaster().alignedOffset()).contains(Duration.ZERO);
        assertThat(timeMaster().utcRecipients()).hasSize(1);
    }

    @Test
    void theLogHasTwoMembers() {
        LocalObject log = trendLogMultiple();
        assertThat(log.logMembers()).hasSize(2);
        assertThat(log.isTrendLogMultiple()).isTrue();
        assertThat(log.logObject()).isEmpty();
        assertThat(log.logProperty()).isEmpty();
        assertThat(log.logInterval()).contains(Duration.ofMinutes(15));
    }

    @Test
    void serverLimits() {
        // @start region=server-limits
        ServerLimits limits = ServerLimits.builder()
                .maxObjects(50_000)            // a large gateway
                .maxCovSubscriptions(2_000)
                .maxConcurrentRequests(8)
                .build();
        // @end
        assertThat(limits.maxObjects()).isEqualTo(50_000);
        assertThat(limits.maxCovSubscriptions()).isEqualTo(2_000);
        assertThat(limits.maxConcurrentRequests()).isEqualTo(8);
        assertThat(limits.maxQueuedRequests()).isEqualTo(ServerLimits.defaults().maxQueuedRequests());
    }

    @Test
    void theRequesterOfALocalPeerIsItsEndpoint() throws UnknownHostException {
        assertThat(write("192.0.2.10", ObjectType.ANALOG_VALUE).requester())
                .isEqualTo(new InetSocketAddress(InetAddress.getByName("192.0.2.10"), BACnetAddress.DEFAULT_PORT));
    }
}
