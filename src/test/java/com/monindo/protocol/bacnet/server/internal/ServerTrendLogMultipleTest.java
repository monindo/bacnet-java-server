package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.ReadRangeResult;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.nettest.TestPorts;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.LogData;
import com.monindo.protocol.bacnet.type.LogMultipleDatum;
import com.monindo.protocol.bacnet.type.LogMultipleRecord;
import com.monindo.protocol.bacnet.type.LogStatus;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Trend Log Multiple objects, and Trend Logs with a property of another device or with change-of-value logging. */
@Timeout(60)
class ServerTrendLogMultipleTest {

    private static final DeviceIdentifier DEVICE = ServerLoopbackTest.DEVICE;
    private static final ObjectIdentifier TLM = ObjectIdentifier.of(ObjectType.TREND_LOG_MULTIPLE, 1);
    private static final ObjectIdentifier LOG = ObjectIdentifier.of(ObjectType.TREND_LOG, 20);
    private static final ObjectIdentifier AV1 = ServerLoopbackTest.AV1;
    private static final ObjectIdentifier MISSING = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 999);
    private static final ObjectIdentifier POINT = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 70);
    private static final PropertyIdentifier PV = PropertyIdentifier.PRESENT_VALUE;
    private static final PropertyIdentifier MEMBERS = PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY;
    private static final LocalDateTime T0 = LocalDateTime.of(2027, 1, 15, 9, 0);
    private static final LogMultipleDatum UNKNOWN = failure(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT);

    private final TestClock clock = new TestClock("Europe/Paris", T0);

    private static LogMultipleDatum failure(ErrorClass c, ErrorCode e) {
        return new LogMultipleDatum.OfFailure(new BACnetError(c, e));
    }

    private static LogMultipleDatum real(float v) {
        return new LogMultipleDatum.OfRealValue(v);
    }

    private static DeviceObjectPropertyReference member(ObjectIdentifier object, int device) {
        return new DeviceObjectPropertyReference(object, PV, Optional.empty(),
                Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, device)));
    }

    private static DeviceObjectPropertyReference member(ObjectIdentifier object) {
        return new DeviceObjectPropertyReference(object, PV, Optional.empty(), Optional.empty());
    }

    private static BACnetValue members(DeviceObjectPropertyReference... members) {
        return ServerValues.flat(new BACnetValue.ValueList(
                List.of(members).stream().map(DeviceObjectPropertyReference.TYPE::encode).toList()));
    }

    private static LocalObject.Builder polled() {
        return LocalObject.trendLogMultiple(1, "Room").logMember(AV1, PV).logMember(MISSING, PV)
                .logInterval(Duration.ofSeconds(10)).bufferSize(5);
    }

    private LoopbackPair start(Consumer<BACnetServer.Builder> custom, LocalObject... objects) throws Exception {
        return LoopbackPair.start(b -> {
            b.clock(clock).writePolicy(WritePolicy.allowAll());
            custom.accept(b);
        }, s -> List.of(objects).forEach(s::addObject));
    }

    private LoopbackPair start(LocalObject... objects) throws Exception {
        return start(b -> { }, objects);
    }

    private static ObjectDatabase database(LoopbackPair p) {
        return ((DefaultBACnetServer) p.server).database();
    }

    private void to(LoopbackPair p, LocalDateTime now) {
        clock.set(now);
        database(p).tick();
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(DEVICE, o, id));
    }

    private static void write(LoopbackPair p, PropertyIdentifier id, BACnetValue value) throws Exception {
        await(p.client.writeProperty(DEVICE, TLM, PropertyReference.of(id), value));
    }

    private static ErrorCode refused(LoopbackPair p, PropertyReference ref, BACnetValue value) {
        return errorOf(p.client.writeProperty(DEVICE, TLM, ref, value)).errorCode();
    }

    /** The records, read with ReadRange over the wire. */
    private static List<LogMultipleRecord> records(LoopbackPair p) throws Exception {
        ReadRangeResult r = await(p.client.readRange(DEVICE, TLM, PropertyReference.of(PropertyIdentifier.LOG_BUFFER),
                RangeSpec.all()));
        List<LogMultipleRecord> out = new ArrayList<>();
        for (int i = 0; i < r.itemData().size(); i += 2) {
            out.add(LogMultipleRecord.TYPE.decode(new BACnetValue.ValueList(r.itemData().subList(i, i + 2))));
        }
        assertThat(out).hasSize((int) r.itemCount());
        return out;
    }

    private static List<LogData> data(LoopbackPair p) throws Exception {
        return records(p).stream().map(LogMultipleRecord::logData).toList();
    }

    private static LogData entries(LogMultipleDatum... entries) {
        return new LogData.OfLogData(List.of(entries));
    }

    private static LogData status(boolean disabled, boolean purged, boolean interrupted) {
        return new LogData.OfLogStatus(new LogStatus(disabled, purged, interrupted));
    }

    private static void until(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 1_000 && !done.getAsBoolean(); i++) {
            Thread.sleep(20);
        }
        assertThat(done.getAsBoolean()).isTrue();
    }

    private static int count(LoopbackPair p, ObjectIdentifier log) {
        return database(p).locked(() -> ((TrendLogObject) database(p).objects.get(log)).recordCount());
    }

    // ---- polled and triggered -----------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-OBJ-TL-004", "REQ-OBJ-TL-005", "REQ-OBJ-TL-006"})
    void aPolledRecordHasOneEntryForEachMember() throws Exception {
        try (LoopbackPair p = start(polled().build())) {
            p.server.updatePresentValue(AV1, new BACnetValue.Real(11f));
            to(p, T0);
            p.server.updatePresentValue(AV1, new BACnetValue.Real(12f));
            to(p, T0.plusSeconds(9));
            to(p, T0.plusSeconds(10));
            to(p, T0.plusSeconds(20));
            List<LogMultipleRecord> records = records(p);
            assertThat(records).extracting(LogMultipleRecord::logData).containsExactly(entries(real(11f), UNKNOWN),
                    entries(real(12f), UNKNOWN), entries(real(12f), UNKNOWN));
            assertThat(records.get(1).timestamp()).isEqualTo(ServerValues.dateTimeOf(T0.plusSeconds(10)));
            assertThat(read(p, TLM, PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, TLM, PropertyIdentifier.TOTAL_RECORD_COUNT)).isEqualTo(new BACnetValue.Unsigned(3));
            assertThat(errorOf(p.client.readProperty(DEVICE, TLM, PropertyIdentifier.LOG_BUFFER)).errorCode())
                    .isEqualTo(ErrorCode.READ_ACCESS_DENIED);
            assertThat(ServerValues.flat(read(p, TLM, MEMBERS))).isEqualTo(members(member(AV1), member(MISSING)));
            assertThat(await(p.client.readProperty(DEVICE, TLM, PropertyReference.of(MEMBERS, 0))))
                    .isEqualTo(new BACnetValue.Unsigned(2));
        }
    }

    @Test
    @Requirement("REQ-OBJ-TL-006")
    void aTriggeredLogSamplesWhenTriggerIsWritten() throws Exception {
        try (LoopbackPair p = start(polled().build())) {
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.TRIGGER), new BACnetValue.Bool(true)))
                    .isEqualTo(ErrorCode.NOT_CONFIGURED_FOR_TRIGGERED_LOGGING);
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.LOGGING_TYPE),
                    new BACnetValue.Enumerated(1))).as("no change-of-value logging")
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            write(p, PropertyIdentifier.LOGGING_TYPE, new BACnetValue.Enumerated(2));
            assertThat(read(p, TLM, PropertyIdentifier.LOG_INTERVAL)).isEqualTo(new BACnetValue.Unsigned(0));
            assertThat(refused(p, PropertyReference.of(PropertyIdentifier.LOG_INTERVAL),
                    new BACnetValue.Unsigned(500))).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            int before = count(p, TLM);
            to(p, T0.plusMinutes(1));
            assertThat(count(p, TLM)).isEqualTo(before);
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            assertThat(count(p, TLM)).isEqualTo(before + 1);
            assertThat(read(p, TLM, PropertyIdentifier.TRIGGER)).isEqualTo(new BACnetValue.Bool(false));
            write(p, PropertyIdentifier.LOGGING_TYPE, new BACnetValue.Enumerated(0));
            assertThat(read(p, TLM, PropertyIdentifier.LOG_INTERVAL)).as("the interval that it had")
                    .isEqualTo(new BACnetValue.Unsigned(1_000));
        }
        TrendLogObject never = new TrendLogObject(LocalObject.trendLogMultiple(1, "t").build());
        assertThat(never.read(PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(2));
        never.write(PropertyIdentifier.LOGGING_TYPE, new BACnetValue.Enumerated(0), T0);
        assertThat(never.read(PropertyIdentifier.LOG_INTERVAL)).as("one minute").isEqualTo(
                new BACnetValue.Unsigned(6_000));
    }

    @Test
    @Requirement({"REQ-OBJ-TL-004", "SEC-SRV-004"})
    void otherMembersPurgeTheBuffer() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxLogMembers(3).build()),
                polled().build())) {
            to(p, T0);
            write(p, MEMBERS, members(member(AV1), member(MISSING)));
            assertThat(data(p)).as("the same members").containsExactly(entries(real(read(p)), UNKNOWN));
            await(p.client.writeProperty(DEVICE, TLM, PropertyReference.of(MEMBERS, 2), members(member(AV1))));
            assertThat(data(p)).containsExactly(status(false, true, false));
            to(p, T0.plusSeconds(10));
            assertThat(data(p)).last().isEqualTo(entries(real(read(p)), real(read(p))));

            assertThat(refused(p, PropertyReference.of(MEMBERS, 0), new BACnetValue.Unsigned(1)))
                    .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
            assertThat(refused(p, PropertyReference.of(MEMBERS, 3), members(member(AV1))))
                    .isEqualTo(ErrorCode.INVALID_ARRAY_INDEX);
            assertThat(refused(p, PropertyReference.of(MEMBERS), new BACnetValue.Real(1)))
                    .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
            assertThat(refused(p, PropertyReference.of(MEMBERS),
                    members(member(AV1), member(AV1), member(AV1), member(AV1))))
                    .isEqualTo(ErrorCode.NO_SPACE_TO_WRITE_PROPERTY);
            assertThat(refused(p, PropertyReference.of(MEMBERS), members(member(AV1, 99))))
                    .as("another device, by default").isEqualTo(ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED);
            write(p, MEMBERS, members(member(AV1, ServerLoopbackTest.INSTANCE)));
            to(p, T0.plusSeconds(20));
            assertThat(data(p)).as("this device by its number").last().isEqualTo(entries(real(read(p))));
            write(p, MEMBERS, members(member(AV1, ObjectIdentifier.WILDCARD_INSTANCE)));
            to(p, T0.plusSeconds(30));
            assertThat(data(p)).as("a member that is not set").last().isEqualTo(entries(UNKNOWN));
            write(p, MEMBERS, members());
            to(p, T0.plusSeconds(40));
            assertThat(data(p)).as("nothing to log").containsExactly(status(false, true, false));
        }
    }

    private static float read(LoopbackPair p) {
        return ((BACnetValue.Real) p.server.presentValue(AV1)).value();
    }

    @Test
    @Requirement("REQ-OBJ-TL-006")
    void theBufferSizeEnableAndTheWindowApply() throws Exception {
        try (LoopbackPair p = start(polled().stopWhenFull().build())) {
            for (int i = 0; i < 8; i++) {
                to(p, T0.plusSeconds(10L * i));
            }
            assertThat(count(p, TLM)).as("full, and it stops").isEqualTo(5);
            write(p, PropertyIdentifier.STOP_WHEN_FULL, new BACnetValue.Bool(false));
            write(p, PropertyIdentifier.ENABLE, new BACnetValue.Bool(false));
            assertThat(data(p)).hasSize(5).last().isEqualTo(status(true, false, false));
            to(p, T0.plusMinutes(5));
            assertThat(data(p)).last().isEqualTo(status(true, false, false));
            write(p, PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(0));
            assertThat(data(p)).containsExactly(status(false, true, false));
            write(p, PropertyIdentifier.STOP_TIME, ServerValues.dateTime(T0));
            write(p, PropertyIdentifier.ENABLE, new BACnetValue.Bool(true));
            to(p, T0.plusMinutes(6));
            assertThat(count(p, TLM)).as("after Stop_Time").isEqualTo(1);
        }
    }

    @Test
    @Requirement("REQ-OBJ-TL-003")
    void aClockThatGoesBackDoesNotStopTheLog() {
        TrendLogObject t = new TrendLogObject(polled().build());
        assertThat(t.due(T0)).isTrue();
        assertThat(t.due(T0.minusYears(1))).isTrue();
        assertThat(t.due(T0.minusYears(1).plusSeconds(9))).isFalse();
        assertThat(t.due(T0.minusYears(1).plusSeconds(10))).isTrue();
    }

    @Test
    void theApplicationAddsRecordsWithOneValueForEachMember() throws Exception {
        Instant time = T0.atZone(ZoneId.of("Europe/Paris")).toInstant();
        try (LoopbackPair p = start(LocalObject.trendLogMultiple(1, "t").logMember(AV1, PV).logMember(POINT, PV)
                .build(), LocalObject.trendLog(20, "one").build())) {
            assertThat(p.server.logRecord(TLM, time, List.of(new BACnetValue.Real(1f), BACnetValue.Null.INSTANCE)))
                    .isTrue();
            assertThat(p.server.logRecord(TLM, time, List.of(new BACnetValue.Bool(true),
                    new BACnetValue.Unsigned(3)))).isTrue();
            assertThat(p.server.logRecord(TLM, time, List.of(new BACnetValue.Signed(-3),
                    new BACnetValue.BitString(true)))).isTrue();
            assertThat(p.server.logRecord(TLM, time, List.of(new BACnetValue.Enumerated(3),
                    new BACnetValue.Real(1f)))).isTrue();
            assertThat(data(p)).containsExactly(entries(real(1f), new LogMultipleDatum.OfNullValue()),
                    entries(new LogMultipleDatum.OfBooleanValue(true), new LogMultipleDatum.OfUnsignedValue(3)),
                    entries(new LogMultipleDatum.OfIntegerValue(-3),
                            new LogMultipleDatum.OfBitstringValue(new BACnetValue.BitString(true))),
                    entries(new LogMultipleDatum.OfEnumeratedValue(3), real(1f)));
            for (List<BACnetValue> bad : List.<List<BACnetValue>>of(List.of(), List.of(new BACnetValue.Real(1f)),
                    List.of(new BACnetValue.Real(1f), BACnetValue.CharacterString.of("x")))) {
                assertThatThrownBy(() -> p.server.logRecord(TLM, time, bad))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> p.server.logRecord(TLM, time, new BACnetValue.Real(1f)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.logRecord(LOG, time, List.of(new BACnetValue.Real(1f))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ---- the state store ----------------------------------------------------------------------------------------

    @Test
    @Requirement({"REQ-OBJ-TL-004", "SEC-SRV-011"})
    void theRecordsAndTheConfigurationSurviveARestart() throws Exception {
        FaultStore store = new FaultStore();
        List<LogData> before;
        try (LoopbackPair p = start(b -> b.stateStore(store), polled().build())) {
            write(p, MEMBERS, members(member(MISSING), member(AV1)));
            write(p, PropertyIdentifier.LOG_INTERVAL, new BACnetValue.Unsigned(2_000));
            write(p, PropertyIdentifier.LOGGING_TYPE, new BACnetValue.Enumerated(2));
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            before = data(p);
            assertThat(before).last().isEqualTo(entries(UNKNOWN, real(read(p))));
        }
        try (LoopbackPair p = start(b -> b.stateStore(store), polled().build())) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            List<LogData> expected = new ArrayList<>(before);
            expected.add(status(false, false, true));
            assertThat(data(p)).isEqualTo(expected);
            assertThat(read(p, TLM, PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(2));
            write(p, PropertyIdentifier.LOGGING_TYPE, new BACnetValue.Enumerated(0));
            write(p, PropertyIdentifier.LOG_INTERVAL, new BACnetValue.Unsigned(3_000));
        }
        try (LoopbackPair p = start(b -> b.stateStore(store), LocalObject.trendLogMultiple(1, "Room").build())) {
            assertThat(read(p, TLM, PropertyIdentifier.LOG_INTERVAL))
                    .as("polled by a client, triggered by the application").isEqualTo(new BACnetValue.Unsigned(3_000));
            assertThat(ServerValues.flat(read(p, TLM, MEMBERS))).isEqualTo(members(member(MISSING), member(AV1)));
        }
    }

    @Test
    @Requirement({"REQ-OBJ-TL-004", "SEC-SRV-011"})
    void recordsOfOtherMembersAreNotRestored() throws Exception {
        TrendLogObject log = new TrendLogObject(polled().build());
        log.addMembers(T0, List.of(new BACnetValue.Real(1f),
                TrendLogObject.error(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT)));
        List<BACnetValue> stored = log.storedRecords();
        TrendLogObject same = new TrendLogObject(polled().build());
        same.restoreRecords(stored, T0);
        assertThat(same.recordCount()).isEqualTo(2);
        assertThat(same.select(RangeSpec.all()).records().getFirst())
                .isEqualTo(log.select(RangeSpec.all()).records().getFirst());

        TrendLogObject other = new TrendLogObject(LocalObject.trendLogMultiple(1, "Room").logMember(MISSING, PV)
                .logMember(AV1, PV).build());
        other.restoreRecords(stored, T0);
        assertThat(other.totalRecordCount()).isEqualTo(2);
        assertThat(other.select(RangeSpec.all()).records()).singleElement()
                .satisfies(r -> assertThat(r.datum()).isEqualTo(new BACnetValue.BitString(false, true, true)));

        List<BACnetValue> record = ((BACnetValue.Constructed) stored.getLast()).values();
        for (List<BACnetValue> bad : List.of(record.subList(0, 5), record.subList(0, 3),
                List.of(record.get(0), record.get(1), record.get(2), record.get(3), record.get(4),
                        BACnetValue.CharacterString.of("x")),
                List.of(record.get(0), record.get(1), record.get(2), new BACnetValue.Unsigned(0), record.get(4)))) {
            assertThatThrownBy(() -> new TrendLogObject(polled().build()).restoreRecords(
                    List.of(stored.get(0), stored.get(1), new BACnetValue.Constructed(0, bad)), T0))
                    .isInstanceOf(com.monindo.protocol.bacnet.codec.DecodeException.class);
        }
    }

    // ---- change of value ----------------------------------------------------------------------------------------

    private static LocalObject point() {
        return LocalObject.analogValue(70, "Point").covIncrement(2f).build();
    }

    private static void value(LoopbackPair p, float... values) {
        for (float v : values) {
            p.server.updatePresentValue(POINT, new BACnetValue.Real(v));
        }
    }

    private static List<Float> logged(LoopbackPair p) throws Exception {
        List<Float> out = new ArrayList<>();
        database(p).locked(() -> {
            for (TrendLogObject.LogRecord r : ((TrendLogObject) database(p).objects.get(LOG)).select(RangeSpec.all())
                    .records()) {
                out.add(r.datum() instanceof BACnetValue.Real f ? f.value() : null);
            }
            return null;
        });
        return out;
    }

    @Test
    @Requirement("REQ-OBJ-TL-007")
    void aChangeOfValueLogRecordsEachChange() throws Exception {
        try (LoopbackPair p = start(point(), LocalObject.trendLog(20, "changes").logDeviceObjectProperty(POINT, PV)
                .logChanges().build())) {
            to(p, T0);
            value(p, 1f, 2f, 3.5f, 4f);
            assertThat(logged(p)).as("the increment of the object is 2").containsExactly(0f, 2f, 4f);
            p.server.setOutOfService(POINT, true);
            assertThat(logged(p)).as("the flags changed").containsExactly(0f, 2f, 4f, 4f);
            assertThat(read(p, LOG, PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(1));
            assertThat(read(p, LOG, PropertyIdentifier.CLIENT_COV_INCREMENT)).isEqualTo(BACnetValue.Null.INSTANCE);
            PropertyReference increment = PropertyReference.of(PropertyIdentifier.CLIENT_COV_INCREMENT);
            await(p.client.writeProperty(DEVICE, LOG, increment, new BACnetValue.Real(0f)));
            value(p, 4.25f, 4.25f, 4.5f);
            assertThat(logged(p)).containsExactly(0f, 2f, 4f, 4f, 4.25f, 4.5f);
            assertThat(errorOf(p.client.writeProperty(DEVICE, LOG, increment, new BACnetValue.Real(-1f))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            assertThat(errorOf(p.client.writeProperty(DEVICE, LOG, increment, new BACnetValue.Unsigned(1)))
                    .errorCode()).isEqualTo(ErrorCode.INVALID_DATA_TYPE);
            await(p.client.writeProperty(DEVICE, LOG, increment, BACnetValue.Null.INSTANCE));
            value(p, 5f);
            assertThat(logged(p)).hasSize(6);

            p.server.removeObject(POINT);
            to(p, T0.plusSeconds(1));
            assertThat(logged(p)).as("one failure").hasSize(7).last().isNull();
            p.server.addObject(point());
            to(p, T0.plusSeconds(2));
            assertThat(logged(p)).hasSize(8).last().isEqualTo(0f);
            await(p.client.writeProperty(DEVICE, LOG, PropertyReference.of(PropertyIdentifier.ENABLE),
                    new BACnetValue.Bool(false)));
            value(p, 50f);
            assertThat(logged(p)).as("the record that it is disabled").hasSize(9).last().isNull();
        }
    }

    @Test
    @Requirement({"REQ-OBJ-TL-007", "SEC-SRV-004"})
    void logsThatLogEachOtherAddOneRecordInEachTick() throws Exception {
        ObjectIdentifier second = ObjectIdentifier.of(ObjectType.TREND_LOG, 21);
        try (LoopbackPair p = start(LocalObject.trendLog(20, "a").logDeviceObjectProperty(second,
                PropertyIdentifier.TOTAL_RECORD_COUNT).logChanges(0f).build(), LocalObject.trendLog(21, "b")
                .logDeviceObjectProperty(LOG, PropertyIdentifier.TOTAL_RECORD_COUNT).logChanges().build())) {
            for (int i = 1; i <= 5; i++) {
                int before = count(p, LOG) + count(p, second);
                to(p, T0.plusSeconds(i));
                assertThat(count(p, LOG) + count(p, second) - before).isLessThanOrEqualTo(8);
            }
        }
    }

    // ---- members on other devices -------------------------------------------------------------------------------

    private static BACnetServer other(int port, int peer) throws Exception {
        BACnetServer other = BACnetServer.builder().device(99, "Other").vendor(999, "tests")
                .bindAddress(InetAddress.getLoopbackAddress()).port(port)
                .broadcastAddress(InetAddress.getLoopbackAddress()).broadcastPort(peer).announceOnStart(false).build();
        other.addObject(LocalObject.analogValue(70, "Remote point").presentValue(33f).build());
        other.start();
        return other;
    }

    private static DeviceObjectPropertyReference name(int device) {
        return new DeviceObjectPropertyReference(POINT, PropertyIdentifier.OBJECT_NAME, Optional.empty(),
                Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, device)));
    }

    @Test
    @Requirement({"REQ-OBJ-TL-005", "REQ-OBJ-TL-008"})
    void theValuesOfAnotherDeviceComeWithReadProperty() throws Exception {
        int port = TestPorts.udp();
        try (LoopbackPair p = start(b -> b.allowRemoteLogMembers(true).broadcastPort(port), point(),
                LocalObject.trendLogMultiple(1, "t").logMembers(List.of(member(POINT, 99), member(POINT),
                        member(MISSING, 99), name(99))).build(),
                LocalObject.trendLog(20, "one").logDeviceObjectProperty(member(POINT, 99))
                        .logInterval(Duration.ofHours(1)).build());
             BACnetServer other = other(port, p.server.localAddress().getPort())) {
            value(p, 5f);
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            until(() -> count(p, TLM) == 1);
            assertThat(data(p)).containsExactly(entries(real(33f), real(5f), UNKNOWN,
                    failure(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE)));
            assertThat(records(p).getFirst().timestamp()).isEqualTo(ServerValues.dateTimeOf(T0));
            assertThat(read(p, TLM, PropertyIdentifier.TRIGGER)).isEqualTo(new BACnetValue.Bool(false));
            to(p, T0);
            until(() -> count(p, LOG) == 1);
            assertThat(logged(p)).containsExactly(33f);
            assertThat(other.presentValue(POINT)).isEqualTo(new BACnetValue.Real(33f));
        }
    }

    @Test
    @Requirement({"REQ-OBJ-TL-005", "REQ-OBJ-TL-008", "SEC-SRV-004"})
    void aDeviceThatIsGoneGivesAnErrorAndTheLogGoesOn() throws Exception {
        int port = TestPorts.udp();
        try (LoopbackPair p = start(b -> b.allowRemoteLogMembers(true).broadcastPort(port), point(),
                LocalObject.trendLogMultiple(1, "t").logMembers(List.of(member(POINT, 99), member(POINT))).build())) {
            value(p, 5f);
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            assertThat(read(p, TLM, PropertyIdentifier.TRIGGER)).as("the sample is under way")
                    .isEqualTo(new BACnetValue.Bool(true));
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true)); // no second sample
            until(() -> count(p, TLM) == 1);
            assertThat(data(p)).containsExactly(entries(failure(ErrorClass.COMMUNICATION, ErrorCode.UNKNOWN_DEVICE),
                    real(5f)));
            assertThat(read(p, TLM, PropertyIdentifier.TRIGGER)).isEqualTo(new BACnetValue.Bool(false));

            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            write(p, MEMBERS, members(member(POINT)));
            assertThat(read(p, TLM, PropertyIdentifier.TRIGGER)).as("other members end the sample")
                    .isEqualTo(new BACnetValue.Bool(false));
            write(p, PropertyIdentifier.TRIGGER, new BACnetValue.Bool(true));
            assertThat(data(p)).containsExactly(status(false, true, false), entries(real(5f)));
        }
    }

    // ---- the application ----------------------------------------------------------------------------------------

    @Test
    @Requirement("SEC-SRV-004")
    void theApplicationIsToldAboutWhatIsNotValid() throws Exception {
        for (Runnable bad : List.<Runnable>of(
                () -> LocalObject.trendLog(1, "a").logMember(AV1, PV),
                () -> LocalObject.trendLogMultiple(1, "a").logDeviceObjectProperty(AV1, PV),
                () -> LocalObject.trendLogMultiple(1, "a").logChanges(),
                () -> LocalObject.trendLog(1, "a").logChanges().build(),
                () -> LocalObject.trendLog(1, "a").logChanges(-1f),
                () -> LocalObject.trendLog(1, "a").logChanges(Float.NaN),
                () -> LocalObject.trendLog(1, "a").logDeviceObjectProperty(AV1, PV).logChanges()
                        .logInterval(Duration.ofSeconds(1)).build(),
                () -> LocalObject.trendLogMultiple(1, "a").alignIntervals(Duration.ZERO).build(),
                () -> ServerLimits.builder().maxLogMembers(0))) {
            assertThatThrownBy(bad::run).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(ServerLimits.defaults().maxLogMembers()).isEqualTo(32);
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxLogMembers(1).build()))) {
            for (LocalObject bad : List.of(polled().build(),
                    LocalObject.trendLogMultiple(2, "b").logMembers(List.of(member(AV1, 99))).build(),
                    LocalObject.trendLog(2, "b").logDeviceObjectProperty(member(AV1, 99)).build())) {
                assertThatThrownBy(() -> p.server.addObject(bad)).isInstanceOf(IllegalArgumentException.class);
            }
        }
        try (LoopbackPair p = start(b -> b.allowRemoteLogMembers(true))) {
            assertThatThrownBy(() -> p.server.addObject(LocalObject.trendLog(2, "b")
                    .logDeviceObjectProperty(member(AV1, 99)).logChanges().build()))
                    .as("changes of another device").isInstanceOf(IllegalArgumentException.class);
        }
    }
}
