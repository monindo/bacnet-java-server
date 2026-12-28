package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.client.BACnetClient;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.BACnetTimeoutException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.client.ClientLimits;
import com.monindo.protocol.bacnet.client.CovNotification;
import com.monindo.protocol.bacnet.client.CovOptions;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.client.DiscoveredDevice;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.client.ObjectLocation;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyResult;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.ReadAccessSpecification;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.WriteAccessSpecification;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.support.AnomalyReports;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The library's client against the library's server over UDP on 127.0.0.1. */
@Timeout(30)
class ServerLoopbackTest {

    static final int INSTANCE = 2001;
    static final DeviceIdentifier DEVICE = DeviceIdentifier.of(INSTANCE);
    static final ObjectIdentifier DEVICE_OID = DEVICE.objectIdentifier();
    static final ObjectIdentifier AI1 = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1);
    static final ObjectIdentifier AO1 = ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 1);
    static final ObjectIdentifier AV1 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1);
    static final ObjectIdentifier BI1 = ObjectIdentifier.of(ObjectType.BINARY_INPUT, 1);
    static final ObjectIdentifier BO1 = ObjectIdentifier.of(ObjectType.BINARY_OUTPUT, 1);
    static final ObjectIdentifier MSV1 = ObjectIdentifier.of(ObjectType.MULTI_STATE_VALUE, 1);

    private BACnetServer server;
    private BACnetClient client;
    private final List<DiagnosticEvent> serverEvents = new CopyOnWriteArrayList<>();
    private final List<RemoteWrite> writes = new CopyOnWriteArrayList<>();

    /** Standard object set. */
    static void populate(BACnetServer s) {
        s.addObject(LocalObject.analogInput(1, "Outside air").units(62).covIncrement(0.5f).presentValue(12.5f)
                .description("Outside air temperature").build());
        s.addObject(LocalObject.analogOutput(1, "Valve").units(98).range(0f, 100f).relinquishDefault(
                new BACnetValue.Real(0f)).build());
        s.addObject(LocalObject.analogValue(1, "Setpoint").writable().range(10f, 30f).presentValue(21f).build());
        s.addObject(LocalObject.binaryInput(1, "Alarm contact").texts("alarm", "normal").build());
        s.addObject(LocalObject.binaryOutput(1, "Pump").build());
        s.addObject(LocalObject.multiStateValue(1, "Mode", 3).commandable()
                .stateText(List.of("off", "auto", "manual")).presentValue(2).build());
    }

    private void start(Consumer<BACnetServer.Builder> serverCustom, Consumer<BACnetClient.Builder> clientCustom)
            throws Exception {
        int serverPort = TestPorts.udp();
        BACnetClient.Builder cb = BACnetClient.builder()
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(0)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(serverPort)
                .apduTimeout(Duration.ofMillis(500))
                .retries(1);
        clientCustom.accept(cb);
        client = cb.build();
        client.connect();
        int clientPort = ((com.monindo.protocol.bacnet.client.internal.DefaultBACnetClient) client).localAddress().getPort();
        BACnetServer.Builder sb = BACnetServer.builder()
                .device(INSTANCE, "Loopback server")
                .vendor(999, "bacnet-server tests")
                .bindAddress(InetAddress.getLoopbackAddress())
                .port(serverPort)
                .broadcastAddress(InetAddress.getLoopbackAddress())
                .broadcastPort(clientPort)
                .apduTimeout(Duration.ofMillis(500))
                .retries(1)
                .writeListener(writes::add)
                .diagnosticListener(serverEvents::add);
        serverCustom.accept(sb);
        server = sb.build();
        populate(server);
        server.start();
        client.registerDevice(DEVICE, BACnetAddress.ip(server.localAddress()));
    }

    private void start() throws Exception {
        start(b -> { }, b -> { });
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (Exception) e.getCause();
        }
    }

    private BACnetValue read(ObjectIdentifier object, PropertyReference ref) throws Exception {
        return await(client.readProperty(DEVICE, object, ref));
    }

    private BACnetValue read(ObjectIdentifier object, PropertyIdentifier p) throws Exception {
        return read(object, PropertyReference.of(p));
    }

    private BACnetError errorOf(CompletionStage<?> stage) {
        try {
            await(stage);
        } catch (BACnetErrorException e) {
            return e.error();
        } catch (Exception e) {
            throw new AssertionError("expected an Error PDU, got " + e, e);
        }
        throw new AssertionError("expected an Error PDU, got success");
    }

    private void awaitEvent(DiagnosticEvent.Kind kind) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (serverEvents.stream().anyMatch(e -> e.kind() == kind)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no diagnostic event " + kind);
    }

    private static BACnetError err(ErrorClass c, ErrorCode e) {
        return new BACnetError(c, e);
    }

    // ---- Device object and reads --------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-RP-001", "REQ-DEV-001", "REQ-DEV-CAP"})
    void deviceObjectAnnouncesIdentityAndOnlyExecutedServices() throws Exception {
        start();
        assertThat(read(DEVICE_OID, PropertyIdentifier.OBJECT_NAME)).isEqualTo(
                BACnetValue.CharacterString.of("Loopback server"));
        BACnetValue version = BACnetValue.CharacterString.of(AnomalyReports.version(BACnetServer.class));
        assertThat(read(DEVICE_OID, PropertyIdentifier.FIRMWARE_REVISION)).isEqualTo(version);
        assertThat(read(DEVICE_OID, PropertyIdentifier.APPLICATION_SOFTWARE_VERSION)).isEqualTo(version);
        assertThat(read(DEVICE_OID, PropertyIdentifier.PROTOCOL_VERSION)).isEqualTo(new BACnetValue.Unsigned(1));
        assertThat(read(DEVICE_OID, PropertyIdentifier.PROTOCOL_REVISION)).isEqualTo(new BACnetValue.Unsigned(14));
        assertThat(read(DEVICE_OID, PropertyIdentifier.VENDOR_IDENTIFIER)).isEqualTo(new BACnetValue.Unsigned(999));
        assertThat(read(DEVICE_OID, PropertyIdentifier.MAX_APDU_LENGTH_ACCEPTED))
                .isEqualTo(new BACnetValue.Unsigned(1476));
        assertThat(read(DEVICE_OID, PropertyIdentifier.SEGMENTATION_SUPPORTED))
                .isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(read(DEVICE_OID, PropertyIdentifier.MAX_SEGMENTS_ACCEPTED))
                .isEqualTo(new BACnetValue.Unsigned(64));
        assertThat(read(DEVICE_OID, PropertyIdentifier.APDU_TIMEOUT)).isEqualTo(new BACnetValue.Unsigned(500));
        assertThat(read(DEVICE_OID, PropertyIdentifier.NUMBER_OF_APDU_RETRIES)).isEqualTo(new BACnetValue.Unsigned(1));
        assertThat(read(DEVICE_OID, PropertyIdentifier.SYSTEM_STATUS)).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(read(DEVICE_OID, PropertyIdentifier.DATABASE_REVISION)).isInstanceOf(BACnetValue.Unsigned.class);

        BACnetValue.BitString services = (BACnetValue.BitString) read(DEVICE_OID,
                PropertyIdentifier.PROTOCOL_SERVICES_SUPPORTED);
        List<Integer> set = new ArrayList<>();
        for (int i = 0; i < services.length(); i++) {
            if (services.get(i)) {
                set.add(i);
            }
        }
        // acknowledge-alarm, get-alarm-summary, get-enrollment-summary, subscribe-cov, atomic-read-file,
        // atomic-write-file, create-object, delete-object, read-property, rpm, write-property, wpm,
        // device-communication-control, reinitialize-device, who-has, who-is, read-range, subscribe-cov-property,
        // get-event-information, add-list-element, remove-list-element, subscribe-cov-property-multiple; no time synchronisation without a listener
        assertThat(set).containsExactly(0, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 15, 16, 17, 20, 33, 34, 35, 38, 39, 41);

        BACnetValue.BitString types = (BACnetValue.BitString) read(DEVICE_OID,
                PropertyIdentifier.PROTOCOL_OBJECT_TYPES_SUPPORTED);
        for (ObjectType t : List.of(ObjectType.DEVICE, ObjectType.ANALOG_INPUT, ObjectType.MULTI_STATE_VALUE,
                ObjectType.FILE, ObjectType.TREND_LOG, ObjectType.NOTIFICATION_CLASS, ObjectType.SCHEDULE,
                ObjectType.CALENDAR)) {
            assertThat(types.get((int) t.value())).as(t.name()).isTrue();
        }
        assertThat(types.get((int) ObjectType.LOOP.value())).isFalse();

        BACnetValue.ValueList objects = (BACnetValue.ValueList) read(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        assertThat(objects.values()).hasSize(7).first().isEqualTo(new BACnetValue.ObjectId(DEVICE_OID));
    }

    @Test
    @Requirement("REQ-RP-010")
    void wildcardDeviceInstanceDesignatesTheLocalDevice() throws Exception {
        start();
        ObjectIdentifier wildcard = ObjectIdentifier.of(ObjectType.DEVICE, ObjectIdentifier.WILDCARD_INSTANCE);
        assertThat(read(wildcard, PropertyIdentifier.OBJECT_IDENTIFIER)).isEqualTo(new BACnetValue.ObjectId(DEVICE_OID));
        List<PropertyResult> rpm = await(client.readPropertyMultiple(DEVICE,
                List.of(ReadAccessSpecification.of(wildcard, PropertyIdentifier.OBJECT_NAME))));
        assertThat(rpm).singleElement().satisfies(r -> {
            assertThat(r.object()).isEqualTo(DEVICE_OID);
            assertThat(r.value()).contains(BACnetValue.CharacterString.of("Loopback server"));
        });
    }

    @Test
    @Requirement({"REQ-ARR-001", "REQ-ARR-002", "REQ-ARR-003", "REQ-ARR-004"})
    void arrayIndexes() throws Exception {
        start();
        BACnetValue.ValueList whole = (BACnetValue.ValueList) read(MSV1, PropertyIdentifier.STATE_TEXT);
        assertThat(read(MSV1, PropertyReference.of(PropertyIdentifier.STATE_TEXT, 0)))
                .isEqualTo(new BACnetValue.Unsigned(3));
        assertThat(read(MSV1, PropertyReference.of(PropertyIdentifier.STATE_TEXT, 2)))
                .isEqualTo(BACnetValue.CharacterString.of("auto")).isEqualTo(whole.values().get(1));
        assertThat(errorOf(client.readProperty(DEVICE, MSV1, PropertyReference.of(PropertyIdentifier.STATE_TEXT, 4))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.INVALID_ARRAY_INDEX));
        assertThat(errorOf(client.readProperty(DEVICE, MSV1,
                PropertyReference.of(PropertyIdentifier.PRESENT_VALUE, 1))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.PROPERTY_IS_NOT_AN_ARRAY));
        assertThat(read(AO1, PropertyReference.of(PropertyIdentifier.PRIORITY_ARRAY, 0)))
                .isEqualTo(new BACnetValue.Unsigned(16));
    }

    @Test
    @Requirement({"REQ-ERR-001", "REQ-ERR-002"})
    void unknownObjectAndProperty() throws Exception {
        start();
        assertThat(errorOf(client.readProperty(DEVICE, ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 99),
                PropertyIdentifier.PRESENT_VALUE))).isEqualTo(err(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
        assertThat(errorOf(client.readProperty(DEVICE, AI1, PropertyIdentifier.PRIORITY_ARRAY)))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY));
        // ALL is valid only in ReadPropertyMultiple (REQ-RPM-005).
        assertThat(errorOf(client.readProperty(DEVICE, AI1, PropertyIdentifier.ALL)))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY));
    }

    @Test
    @Requirement({"REQ-OBJ-PL", "REQ-OBJ-PL-002", "REQ-OBJ-PL-003", "REQ-RPM-005"})
    void propertyListMatchesTheReadableProperties() throws Exception {
        start();
        for (ObjectIdentifier oid : List.of(DEVICE_OID, AI1, AO1, AV1, BI1, BO1, MSV1)) {
            BACnetValue.ValueList pl = (BACnetValue.ValueList) read(oid, PropertyIdentifier.PROPERTY_LIST);
            List<Long> listed = pl.values().stream().map(v -> ((BACnetValue.Enumerated) v).value()).toList();
            assertThat(listed).as(oid + " Property_List").doesNotContain(
                    PropertyIdentifier.OBJECT_IDENTIFIER.value(), PropertyIdentifier.OBJECT_NAME.value(),
                    PropertyIdentifier.OBJECT_TYPE.value(), PropertyIdentifier.PROPERTY_LIST.value());
            List<PropertyResult> all = await(client.readPropertyMultiple(DEVICE,
                    List.of(ReadAccessSpecification.of(oid, PropertyIdentifier.ALL))));
            List<Long> returned = all.stream().map(r -> r.reference().property().value()).toList();
            assertThat(all).allMatch(PropertyResult::isSuccess);
            assertThat(returned).as(oid + " ALL").doesNotContain(PropertyIdentifier.PROPERTY_LIST.value())
                    .contains(PropertyIdentifier.OBJECT_IDENTIFIER.value(), PropertyIdentifier.OBJECT_NAME.value(),
                            PropertyIdentifier.OBJECT_TYPE.value());
            List<Long> allButIdentity = returned.stream().filter(p -> p != PropertyIdentifier.OBJECT_IDENTIFIER.value()
                    && p != PropertyIdentifier.OBJECT_NAME.value() && p != PropertyIdentifier.OBJECT_TYPE.value())
                    .toList();
            assertThat(listed).as(oid + " Property_List = ALL minus the identity properties")
                    .containsExactlyInAnyOrderElementsOf(allButIdentity);
        }
        List<PropertyResult> required = await(client.readPropertyMultiple(DEVICE,
                List.of(ReadAccessSpecification.of(AI1, PropertyIdentifier.REQUIRED))));
        List<PropertyResult> optional = await(client.readPropertyMultiple(DEVICE,
                List.of(ReadAccessSpecification.of(AI1, PropertyIdentifier.OPTIONAL))));
        assertThat(required).extracting(r -> r.reference().property())
                .contains(PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.UNITS)
                .doesNotContain(PropertyIdentifier.DESCRIPTION, PropertyIdentifier.PROPERTY_LIST);
        assertThat(optional).extracting(r -> r.reference().property())
                .contains(PropertyIdentifier.DESCRIPTION).doesNotContain(PropertyIdentifier.PRESENT_VALUE);
    }

    @Test
    @Requirement({"REQ-RPM-001", "REQ-RPM-002", "REQ-RPM-003", "REQ-RPM-004"})
    void readPropertyMultipleKeepsOrderAndReportsErrorsInline() throws Exception {
        start();
        ObjectIdentifier missing = ObjectIdentifier.of(ObjectType.BINARY_VALUE, 7);
        List<PropertyResult> results = await(client.readPropertyMultiple(DEVICE, List.of(
                ReadAccessSpecification.of(AV1, PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.POLARITY,
                        PropertyIdentifier.OBJECT_NAME),
                ReadAccessSpecification.of(missing, PropertyIdentifier.PRESENT_VALUE),
                ReadAccessSpecification.of(BI1, PropertyIdentifier.POLARITY))));
        assertThat(results).hasSize(5);
        assertThat(results.get(0).value()).contains(new BACnetValue.Real(21f));
        assertThat(results.get(1).error()).contains(err(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY));
        assertThat(results.get(2).value()).contains(BACnetValue.CharacterString.of("Setpoint"));
        assertThat(results.get(3).object()).isEqualTo(missing);
        assertThat(results.get(3).error()).contains(err(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
        assertThat(results.get(4).value()).contains(new BACnetValue.Enumerated(0));
        // Nothing readable: still a ComplexACK with inline errors (REQ-RPM-004 permits, not requires, an Error PDU).
        List<PropertyResult> none = await(client.readPropertyMultiple(DEVICE,
                List.of(ReadAccessSpecification.of(missing, PropertyIdentifier.PRESENT_VALUE))));
        assertThat(none).singleElement().satisfies(r -> assertThat(r.error()).isPresent());
    }

    @Test
    @Requirement({"REQ-OBJ-AI-PV", "REQ-OBJ-BI", "REQ-OBJ-MS", "REQ-OBJ-SF", "REQ-OBJ-UNITS", "REQ-OBJ-NAME"})
    void propertyDatatypesFollowTheModel() throws Exception {
        start();
        assertThat(read(AI1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(12.5f));
        assertThat(read(AO1, PropertyIdentifier.PRESENT_VALUE)).isInstanceOf(BACnetValue.Real.class);
        assertThat(read(AI1, PropertyIdentifier.UNITS)).isEqualTo(new BACnetValue.Enumerated(62));
        assertThat(read(AI1, PropertyIdentifier.STATUS_FLAGS))
                .isEqualTo(new BACnetValue.BitString(false, false, false, false));
        assertThat(read(BI1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(read(BI1, PropertyIdentifier.OUT_OF_SERVICE)).isEqualTo(new BACnetValue.Bool(false));
        assertThat(read(BI1, PropertyIdentifier.EVENT_STATE)).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(read(BI1, PropertyIdentifier.POLARITY)).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(read(BI1, PropertyIdentifier.ACTIVE_TEXT)).isEqualTo(BACnetValue.CharacterString.of("alarm"));
        assertThat(read(MSV1, PropertyIdentifier.NUMBER_OF_STATES)).isEqualTo(new BACnetValue.Unsigned(3));
        assertThat(read(MSV1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Unsigned(2));
        assertThat(read(AI1, PropertyIdentifier.OBJECT_NAME)).isEqualTo(BACnetValue.CharacterString.of("Outside air"));
        assertThatThrownBy(() -> server.addObject(LocalObject.analogValue(9, "Outside air").build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("name");

        server.setReliability(AI1, 7);
        server.setOverridden(AI1, true);
        assertThat(read(AI1, PropertyIdentifier.STATUS_FLAGS))
                .isEqualTo(new BACnetValue.BitString(false, true, true, false));
        assertThat(read(AI1, PropertyIdentifier.RELIABILITY)).isEqualTo(new BACnetValue.Enumerated(7));
    }

    // ---- writes -------------------------------------------------------------------------------------------------

    @Test
    @Requirement("SEC-SRV-001")
    void writesAreDeniedUntilAPolicyAllowsThem() throws Exception {
        start();
        assertThat(errorOf(client.writeProperty(DEVICE, AO1, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Real(50f), Priority.of(8))))
                .isEqualTo(err(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(0f));
        assertThat(server.statistics().writesDenied()).isEqualTo(1);
        awaitEvent(DiagnosticEvent.Kind.WRITE_DENIED);
        assertThat(DiagnosticEvent.Kind.WRITE_DENIED.securityRelevant()).isTrue();
        assertThat(writes).isEmpty();
    }

    @Test
    @Requirement("SEC-SRV-001")
    void addressPolicyAndWriteListener() throws Exception {
        start(b -> b.writePolicy(WritePolicy.fromAddresses(Set.of(InetAddress.getLoopbackAddress()))), b -> { });
        await(client.writeProperty(DEVICE, AV1, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Real(22.5f)));
        assertThat(server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(22.5f));
        awaitEvent(DiagnosticEvent.Kind.WRITE_ACCEPTED);
        for (int i = 0; i < 100 && writes.isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertThat(writes).singleElement().satisfies(w -> {
            assertThat(w.object()).isEqualTo(AV1);
            assertThat(w.value()).isEqualTo(new BACnetValue.Real(22.5f));
            assertThat(w.optionalPriority()).as("the request has no priority").isEmpty();
            assertThat(w.peer().socketAddress().getAddress()).isEqualTo(InetAddress.getLoopbackAddress());
        });
    }

    @Test
    @Requirement({"REQ-WP-001", "REQ-CMD-001", "REQ-CMD-002", "REQ-CMD-003", "REQ-CMD-005"})
    void commandPrioritiesAndRelinquish() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        await(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Real(40f), Priority.of(10)));
        assertThat(read(AO1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(40f));
        await(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Real(60f), Priority.of(8)));
        await(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Real(20f), Priority.of(12)));
        assertThat(read(AO1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(60f));
        assertThat(read(AO1, PropertyIdentifier.CURRENT_COMMAND_PRIORITY)).isEqualTo(new BACnetValue.Unsigned(8));
        BACnetValue.ValueList pa = (BACnetValue.ValueList) read(AO1, PropertyIdentifier.PRIORITY_ARRAY);
        assertThat(pa.values()).hasSize(16);
        assertThat(pa.values().get(7)).isEqualTo(new BACnetValue.Real(60f));
        assertThat(pa.values().get(9)).isEqualTo(new BACnetValue.Real(40f));
        assertThat(pa.values().get(0)).isEqualTo(BACnetValue.Null.INSTANCE);

        await(client.relinquish(DEVICE, AO1, PropertyIdentifier.PRESENT_VALUE, Priority.of(8)));
        assertThat(read(AO1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(40f));
        await(client.relinquish(DEVICE, AO1, PropertyIdentifier.PRESENT_VALUE, Priority.of(10)));
        await(client.relinquish(DEVICE, AO1, PropertyIdentifier.PRESENT_VALUE, Priority.of(12)));
        assertThat(read(AO1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(0f));
        assertThat(read(AO1, PropertyIdentifier.CURRENT_COMMAND_PRIORITY)).isEqualTo(BACnetValue.Null.INSTANCE);

        // A local command competes in the same priority array.
        server.command(BO1, new BACnetValue.Enumerated(1), Priority.of(5));
        await(client.writeProperty(DEVICE, BO1, pv, new BACnetValue.Enumerated(0), Priority.of(9)));
        assertThat(read(BO1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Enumerated(1));
    }

    @Test
    @Requirement({"REQ-WP-004", "SEC-SRV-002"})
    void readOnlyPropertiesAreNeverWritable() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        for (PropertyIdentifier p : List.of(PropertyIdentifier.OBJECT_IDENTIFIER, PropertyIdentifier.OBJECT_TYPE,
                PropertyIdentifier.OBJECT_NAME, PropertyIdentifier.PROPERTY_LIST, PropertyIdentifier.UNITS,
                PropertyIdentifier.PRIORITY_ARRAY, PropertyIdentifier.STATUS_FLAGS)) {
            BACnetValue v = p.equals(PropertyIdentifier.OBJECT_IDENTIFIER)
                    ? new BACnetValue.ObjectId(ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 77))
                    : new BACnetValue.Unsigned(1);
            assertThat(errorOf(client.writeProperty(DEVICE, AO1, PropertyReference.of(p), v)))
                    .as(p.name()).isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
        }
        assertThat(errorOf(client.writeProperty(DEVICE, DEVICE_OID,
                PropertyReference.of(PropertyIdentifier.OBJECT_NAME), BACnetValue.CharacterString.of("x"))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
        assertThat(errorOf(client.writeProperty(DEVICE, AI1, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Real(1f)))).isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
        assertThat(server.objects()).contains(AO1).doesNotContain(ObjectIdentifier.of(ObjectType.ANALOG_OUTPUT, 77));
    }

    @Test
    @Requirement({"REQ-WP-003", "REQ-WP-005", "SEC-SRV-002"})
    void datatypeAndRangeAreCheckedBeforeCommit() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        assertThat(errorOf(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Unsigned(5))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE));
        assertThat(errorOf(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Real(101f))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
        assertThat(errorOf(client.writeProperty(DEVICE, AO1, pv, new BACnetValue.Real(Float.NaN))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
        assertThat(errorOf(client.writeProperty(DEVICE, MSV1, pv, new BACnetValue.Unsigned(0))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
        assertThat(errorOf(client.writeProperty(DEVICE, MSV1, pv, new BACnetValue.Unsigned(99))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
        assertThat(errorOf(client.writeProperty(DEVICE, BO1, pv, new BACnetValue.Enumerated(2))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
        assertThat(errorOf(client.writeProperty(DEVICE, AV1, pv, BACnetValue.Null.INSTANCE)))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE));
        assertThat(errorOf(client.writeProperty(DEVICE, AV1, PropertyReference.of(PropertyIdentifier.OUT_OF_SERVICE),
                new BACnetValue.Real(1f)))).isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(0f));
        assertThat(server.presentValue(MSV1)).isEqualTo(new BACnetValue.Unsigned(2));
        assertThat(server.statistics().writesAccepted()).isZero();
    }

    @Test
    @Requirement("REQ-OBJ-OOS")
    void inputPresentValueIsWritableOnlyOutOfService() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        await(client.writeProperty(DEVICE, AI1, PropertyReference.of(PropertyIdentifier.OUT_OF_SERVICE),
                new BACnetValue.Bool(true)));
        assertThat(read(AI1, PropertyIdentifier.STATUS_FLAGS))
                .isEqualTo(new BACnetValue.BitString(false, false, false, true));
        await(client.writeProperty(DEVICE, AI1, pv, new BACnetValue.Real(99f)));
        server.updatePresentValue(AI1, new BACnetValue.Real(13f)); // measured, decoupled while out of service
        assertThat(read(AI1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(99f));
        server.setOutOfService(AI1, false);
        assertThat(read(AI1, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(13f));
        assertThat(errorOf(client.writeProperty(DEVICE, AI1, pv, new BACnetValue.Real(5f))))
                .isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.WRITE_ACCESS_DENIED));
    }

    @Test
    @Requirement({"REQ-WPM-001", "REQ-WPM-002", "REQ-WPM-003"})
    void writePropertyMultipleStopsAtTheFirstFailure() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        await(client.writePropertyMultiple(DEVICE, List.of(
                WriteAccessSpecification.of(AV1, PropertyValue.of(pv, new BACnetValue.Real(25f))),
                WriteAccessSpecification.of(MSV1, PropertyValue.of(pv, new BACnetValue.Unsigned(3))))));
        assertThat(server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(25f));
        assertThat(server.presentValue(MSV1)).isEqualTo(new BACnetValue.Unsigned(3));

        try {
            await(client.writePropertyMultiple(DEVICE, List.of(
                    WriteAccessSpecification.of(AV1, PropertyValue.of(pv, new BACnetValue.Real(26f))),
                    WriteAccessSpecification.of(MSV1, PropertyValue.of(pv, new BACnetValue.Unsigned(9))),
                    WriteAccessSpecification.of(AO1, PropertyValue.of(pv, new BACnetValue.Real(70f))))));
            throw new AssertionError("expected a WritePropertyMultiple-Error");
        } catch (BACnetErrorException e) {
            assertThat(e.error()).isEqualTo(err(ErrorClass.PROPERTY, ErrorCode.VALUE_OUT_OF_RANGE));
            assertThat(e.firstFailedWrite()).hasValueSatisfying(f -> {
                assertThat(f.object()).isEqualTo(MSV1);
                assertThat(f.property().property()).isEqualTo(PropertyIdentifier.PRESENT_VALUE);
            });
        }
        assertThat(server.presentValue(AV1)).isEqualTo(new BACnetValue.Real(26f)); // not rolled back
        assertThat(server.presentValue(MSV1)).isEqualTo(new BACnetValue.Unsigned(3));
        assertThat(server.presentValue(AO1)).isEqualTo(new BACnetValue.Real(0f)); // never attempted
    }

    // ---- COV ----------------------------------------------------------------------------------------------------

    private static final class Collector implements Flow.Subscriber<CovNotification> {
        final LinkedBlockingQueue<CovNotification> received = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        volatile Flow.Subscription subscription;

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(CovNotification item) {
            received.add(item);
        }

        @Override
        public void onError(Throwable t) {
            errors.add(t);
        }

        @Override
        public void onComplete() {
        }

        CovNotification next() throws InterruptedException {
            CovNotification n = received.poll(5, TimeUnit.SECONDS);
            assertThat(n).as("COV notification").isNotNull();
            return n;
        }
    }

    private static BACnetValue valueOf(CovNotification n, PropertyIdentifier p) {
        return n.values().stream().filter(v -> v.reference().property().equals(p)).findFirst().orElseThrow()
                .value();
    }

    @Test
    @Requirement({"REQ-COV-001", "REQ-COV-002", "REQ-COV-003", "REQ-COV-004"})
    void covNotificationsFollowTheIncrement() throws Exception {
        start();
        Collector c = new Collector();
        client.subscribeCov(DEVICE, AI1, CovOptions.defaults().lifetime(Duration.ofMinutes(10))).subscribe(c);
        CovNotification initial = c.next();
        assertThat(initial.object()).isEqualTo(AI1);
        assertThat(initial.values()).extracting(v -> v.reference().property())
                .containsExactly(PropertyIdentifier.PRESENT_VALUE, PropertyIdentifier.STATUS_FLAGS);
        assertThat(valueOf(initial, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(12.5f));
        assertThat(initial.timeRemaining()).isGreaterThan(Duration.ofMinutes(9));
        assertThat(server.statistics().activeSubscriptions()).isEqualTo(1);

        server.updatePresentValue(AI1, new BACnetValue.Real(12.7f)); // below the 0.5 increment
        server.updatePresentValue(AI1, new BACnetValue.Real(13.1f)); // 0.6 from the last notified value
        assertThat(valueOf(c.next(), PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(13.1f));
        server.setReliability(AI1, 1); // Status_Flags change
        assertThat(valueOf(c.next(), PropertyIdentifier.STATUS_FLAGS))
                .isEqualTo(new BACnetValue.BitString(false, true, false, false));
        assertThat(c.received.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void aValueThatStaysNanOrInfiniteIsNotifiedOnce() throws Exception {
        start();
        ObjectIdentifier object = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 77);
        PropertyIdentifier ratio = PropertyIdentifier.of(1000); // Present_Value is always finite, this one is not
        server.addObject(LocalObject.analogValue(77, "Ratio").property(ratio, new BACnetValue.Real(1f)).build());
        Collector c = new Collector();
        client.subscribeCov(DEVICE, object, CovOptions.defaults().property(PropertyReference.of(ratio))
                .covIncrement(0.5f)).subscribe(c);
        c.next();
        for (float v : new float[] {Float.NaN, Float.POSITIVE_INFINITY, 20f}) {
            for (int i = 0; i < 3; i++) {
                server.setProperty(object, ratio, new BACnetValue.Real(v));
            }
            assertThat(valueOf(c.next(), ratio)).isEqualTo(new BACnetValue.Real(v));
        }
        assertThat(c.received.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    @Requirement({"REQ-COV-001", "REQ-COV-003", "REQ-COV-005"})
    void confirmedNotificationsAndCancellation() throws Exception {
        start(b -> b.writePolicy(WritePolicy.allowAll()), b -> { });
        Collector c = new Collector();
        client.subscribeCov(DEVICE, BO1, CovOptions.defaults().confirmed(true)).subscribe(c);
        assertThat(c.next().confirmed()).isTrue();
        await(client.writeProperty(DEVICE, BO1, PropertyReference.of(PropertyIdentifier.PRESENT_VALUE),
                new BACnetValue.Enumerated(1), Priority.of(9)));
        CovNotification change = c.next();
        assertThat(change.confirmed()).isTrue();
        assertThat(valueOf(change, PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Enumerated(1));
        for (int i = 0; i < 100 && server.statistics().covNotificationsSent() < 2; i++) {
            Thread.sleep(20);
        }
        assertThat(server.statistics().covNotificationsFailed()).isZero();

        c.subscription.cancel();
        for (int i = 0; i < 100 && server.statistics().activeSubscriptions() > 0; i++) {
            Thread.sleep(20);
        }
        assertThat(server.statistics().activeSubscriptions()).isZero();
    }

    @Test
    @Requirement("REQ-COV-008")
    void subscribeCovPropertyWithItsOwnIncrement() throws Exception {
        start();
        Collector c = new Collector();
        client.subscribeCov(DEVICE, AI1, CovOptions.defaults()
                .property(PropertyReference.of(PropertyIdentifier.PRESENT_VALUE)).covIncrement(2f)).subscribe(c);
        assertThat(valueOf(c.next(), PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(12.5f));
        server.updatePresentValue(AI1, new BACnetValue.Real(13.5f)); // 1.0 < 2.0
        server.updatePresentValue(AI1, new BACnetValue.Real(15f));
        assertThat(valueOf(c.next(), PropertyIdentifier.PRESENT_VALUE)).isEqualTo(new BACnetValue.Real(15f));

        Collector bad = new Collector();
        client.subscribeCov(DEVICE, DEVICE_OID, CovOptions.defaults()).subscribe(bad);
        Throwable t = bad.errors.poll(5, TimeUnit.SECONDS);
        assertThat(t).isInstanceOf(BACnetErrorException.class);
        assertThat(((BACnetErrorException) t).error())
                .isEqualTo(err(ErrorClass.OBJECT, ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED));
    }

    @Test
    void removingAnObjectDropsItsSubscriptions() throws Exception {
        start();
        Collector c = new Collector();
        client.subscribeCov(DEVICE, AV1, CovOptions.defaults()).subscribe(c);
        c.next();
        assertThat(server.removeObject(AV1)).isTrue();
        assertThat(server.statistics().activeSubscriptions()).isZero();
        assertThat(server.objects()).doesNotContain(AV1);
        assertThat(server.removeObject(AV1)).isFalse();
    }

    // ---- discovery ----------------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-DISC-001", "REQ-DISC-003", "REQ-DISC-005"})
    void discoveredByWhoIs() throws Exception {
        start(b -> b.announceOnStart(false), b -> { });
        List<DiscoveredDevice> found = await(client.discover(Duration.ofMillis(500)));
        assertThat(found).singleElement().satisfies(d -> {
            assertThat(d.device()).isEqualTo(DEVICE);
            assertThat(d.maxApduLength()).isEqualTo(1476);
            assertThat(d.vendorId()).isEqualTo(999);
            assertThat(d.address().socketAddress()).isEqualTo(server.localAddress());
        });
        assertThat(await(client.discover(INSTANCE, INSTANCE, Duration.ofMillis(300)))).hasSize(1);
        assertThat(await(client.discover(0, INSTANCE - 1, Duration.ofMillis(300)))).isEmpty();
    }

    @Test
    @Requirement("REQ-DISC-005")
    void unicastIAm() throws Exception {
        start(b -> b.iAmReply(BACnetServer.IAmReply.UNICAST).announceOnStart(false), b -> { });
        assertThat(await(client.discover(Duration.ofMillis(500)))).extracting(DiscoveredDevice::device)
                .containsExactly(DEVICE);
    }

    @Test
    @Requirement("REQ-DISC-004")
    void whoHasByIdentifierAndName() throws Exception {
        start(b -> b.announceOnStart(false), b -> { });
        List<ObjectLocation> byId = await(client.whoHas(BI1, Duration.ofMillis(400)));
        assertThat(byId).singleElement().satisfies(l -> {
            assertThat(l.device()).isEqualTo(DEVICE);
            assertThat(l.objectName()).isEqualTo("Alarm contact");
        });
        List<ObjectLocation> byName = await(client.whoHas("Setpoint", Duration.ofMillis(400)));
        assertThat(byName).singleElement().satisfies(l -> assertThat(l.object()).isEqualTo(AV1));
        assertThat(await(client.whoHas("No such object", Duration.ofMillis(300)))).isEmpty();
    }

    // ---- segmentation -------------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-SEG-002", "REQ-SEG-004"})
    void largeAnswersAreSegmented() throws Exception {
        start(b -> { }, b -> b.limits(ClientLimits.builder().maxApduLengthAccepted(480).windowSize(3).build()));
        for (int i = 100; i < 500; i++) {
            server.addObject(LocalObject.binaryValue(i, "BV " + i).build());
        }
        BACnetValue.ValueList list = (BACnetValue.ValueList) read(DEVICE_OID, PropertyIdentifier.OBJECT_LIST);
        assertThat(list.values()).hasSize(407);
        assertThat(list.values().get(406)).isEqualTo(new BACnetValue.ObjectId(
                ObjectIdentifier.of(ObjectType.BINARY_VALUE, 499)));
        assertThat(server.statistics().segmentedResponses()).isEqualTo(1);
    }

    // ---- device management, client and server of this library ------------------------------------------------------

    @Test
    @Requirement({"REQ-DCC-003", "REQ-DCC-004", "REQ-DCC-005", "REQ-RD-001", "SEC-SRV-009", "SEC-SECRET-001"})
    void deviceManagementBetweenTheClientAndTheServer() throws Exception {
        String secret = "pässwörd"; // non-ASCII: UTF-8 on the wire
        List<RemoteDeviceControl.Reinitialize> restarts = new CopyOnWriteArrayList<>();
        start(s -> s.deviceControlPolicy(DeviceControlPolicy.allowAll())
                .deviceControlPassword(secret.toCharArray())
                .reinitializeHandler(restarts::add), c -> { });
        BACnetError passwordFailure = new BACnetError(ErrorClass.SECURITY, ErrorCode.PASSWORD_FAILURE);

        assertThatThrownBy(() -> await(client.deviceCommunicationControl(DEVICE, CommunicationState.DISABLED, null,
                "passwörd".toCharArray())))
                .isInstanceOfSatisfying(BACnetErrorException.class,
                        e -> assertThat(e.error()).isEqualTo(passwordFailure));
        assertThatThrownBy(() -> await(client.deviceCommunicationControl(DEVICE, CommunicationState.DISABLED)))
                .isInstanceOfSatisfying(BACnetErrorException.class,
                        e -> assertThat(e.error()).isEqualTo(passwordFailure));
        assertThat(server.communicationState()).isEqualTo(CommunicationState.ENABLED);

        char[] password = secret.toCharArray();
        await(client.deviceCommunicationControl(DEVICE, CommunicationState.DISABLED, Duration.ofMinutes(10),
                password));
        awaitCondition(() -> server.communicationState() == CommunicationState.DISABLED);
        assertThatThrownBy(() -> await(client.readProperty(DEVICE, AI1, PropertyIdentifier.PRESENT_VALUE)))
                .isInstanceOf(BACnetTimeoutException.class);

        await(client.deviceCommunicationControl(DEVICE, CommunicationState.ENABLED, null, password));
        awaitCondition(() -> server.communicationState() == CommunicationState.ENABLED);
        assertThat(await(client.readProperty(DEVICE, AI1, PropertyIdentifier.PRESENT_VALUE)))
                .isEqualTo(new BACnetValue.Real(12.5f));

        await(client.reinitializeDevice(DEVICE, ReinitializedState.WARMSTART, password));
        awaitCondition(() -> restarts.size() == 1);
        assertThat(restarts.get(0).state()).isEqualTo(ReinitializedState.WARMSTART);
        assertThatThrownBy(() -> await(client.reinitializeDevice(DEVICE, ReinitializedState.START_BACKUP, password)))
                .isInstanceOfSatisfying(BACnetErrorException.class, e -> assertThat(e.error()).isEqualTo(
                        new BACnetError(ErrorClass.SERVICES, ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED)));

        assertThat(password).as("the caller's array is left alone").containsExactly(secret.toCharArray());
        assertThat(server.statistics().deviceControlAccepted()).isEqualTo(3);
        assertThat(server.statistics().deviceControlDenied()).isEqualTo(3);
        assertThat(serverEvents).allSatisfy(e -> assertThat(e.toString()).doesNotContain(secret).doesNotContain(
                "passwörd"));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - end).as("condition reached in time").isNegative();
            TimeUnit.MILLISECONDS.sleep(5);
        }
    }
}
