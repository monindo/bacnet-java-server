package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Trend Logs the server samples itself (Log_DeviceObjectProperty with a Log_Interval, or Trigger), the control
 * properties the network can write (REQ-OBJ-TL-002), and the records they leave (REQ-OBJ-TL-003, REQ-RR-005).
 */
@Timeout(30)
class ServerPolledLogTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 6, 10, 0, 0);
    private static final ObjectIdentifier AV1 = ServerLoopbackTest.AV1;
    private static final ObjectIdentifier POLLED = ObjectIdentifier.of(ObjectType.TREND_LOG, 10);
    private static final ObjectIdentifier TRIGGERED = ObjectIdentifier.of(ObjectType.TREND_LOG, 11);
    private static final PropertyReference LOG_BUFFER = PropertyReference.of(PropertyIdentifier.LOG_BUFFER);

    private static LocalObject.Builder polled(int instance) {
        return LocalObject.trendLog(instance, "polled-" + instance).bufferSize(4)
                .logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE).logInterval(Duration.ofSeconds(10));
    }

    private static TrendLogObject log(LocalObject.Builder b) {
        return new TrendLogObject(b.build(), 100, 100);
    }

    // ---- the object ---------------------------------------------------------------------------------------------

    @Test
    @Requirement("REQ-OBJ-TL-003")
    void aPolledLogIsDueOnceAnIntervalHasElapsed() {
        TrendLogObject t = log(polled(1));
        assertThat(t.due(T0)).as("the first sample is at once").isTrue();
        assertThat(t.due(T0.plusSeconds(9))).isFalse();
        assertThat(t.due(T0.plusSeconds(10))).isTrue();
        assertThat(t.due(T0.plusSeconds(11))).isFalse();
        assertThat(t.read(PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(t.read(PropertyIdentifier.LOG_INTERVAL)).isEqualTo(new BACnetValue.Unsigned(1_000));
        assertThat(log(LocalObject.trendLog(2, "plain")).due(T0)).isFalse();
    }

    @Test
    @Requirement("REQ-OBJ-TL-003")
    void alignedIntervalsFollowTheClockNotTheLastSample() {
        TrendLogObject t = log(polled(1).logInterval(Duration.ofMinutes(5)).alignIntervals(Duration.ofSeconds(30)));
        assertThat(t.due(T0.plusSeconds(100))).as("the first slot is no boundary").isFalse();
        assertThat(t.due(T0.plusSeconds(329))).as("before 10:05:30").isFalse();
        assertThat(t.due(T0.plusSeconds(331))).isTrue();
        assertThat(t.due(T0.plusSeconds(600))).as("still the 10:05:30 slot").isFalse();
        assertThat(t.due(T0.plusSeconds(631))).isTrue();
        assertThat(t.read(PropertyIdentifier.ALIGN_INTERVALS)).isEqualTo(new BACnetValue.Bool(true));
        assertThat(t.read(PropertyIdentifier.INTERVAL_OFFSET)).isEqualTo(new BACnetValue.Unsigned(3_000));
    }

    @Test
    @Requirement("REQ-OBJ-TL-003")
    void theWindowAndEnableGateTheSampling() throws Exception {
        TrendLogObject t = log(polled(1).logWindow(T0.plusMinutes(1), T0.plusMinutes(2)));
        assertThat(t.due(T0)).as("before Start_Time").isFalse();
        assertThat(t.due(T0.plusMinutes(1))).isTrue();
        assertThat(t.due(T0.plusMinutes(3))).as("after Stop_Time").isFalse();
        t.write(PropertyIdentifier.STOP_TIME, ServerValues.optionalDateTime(null), T0);
        assertThat(t.due(T0.plusMinutes(3))).as("no Stop_Time").isTrue();
        t.write(PropertyIdentifier.ENABLE, new BACnetValue.Bool(false), T0);
        assertThat(t.due(T0.plusMinutes(9))).as("disabled").isFalse();
        t.write(PropertyIdentifier.ENABLE, new BACnetValue.Bool(true), T0);
        assertThat(t.due(T0.plusMinutes(9))).as("enabled again, at once").isTrue();
        assertThat(t.read(PropertyIdentifier.START_TIME)).isEqualTo(ServerValues.dateTime(T0.plusMinutes(1)));
        assertThat(t.read(PropertyIdentifier.STOP_TIME)).isEqualTo(ServerValues.optionalDateTime(null));
    }

    @Test
    @Requirement("REQ-OBJ-TL-002")
    void theControlPropertiesAreWrittenAndCheckedForTypeAndRange() throws Exception {
        TrendLogObject t = log(polled(1));
        t.add(T0, new BACnetValue.Real(1));
        t.add(T0, new BACnetValue.Real(2));
        t.write(PropertyIdentifier.STOP_WHEN_FULL, new BACnetValue.Bool(true), T0);
        assertThat(t.read(PropertyIdentifier.STOP_WHEN_FULL)).isEqualTo(new BACnetValue.Bool(true));
        for (Object[] bad : new Object[][] {
                {PropertyIdentifier.ENABLE, new BACnetValue.Unsigned(1), ErrorCode.INVALID_DATA_TYPE},
                {PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Unsigned(0), ErrorCode.VALUE_OUT_OF_RANGE},
                {PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Unsigned(101), ErrorCode.VALUE_OUT_OF_RANGE},
                {PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Bool(true), ErrorCode.INVALID_DATA_TYPE},
                {PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(5), ErrorCode.VALUE_OUT_OF_RANGE},
                {PropertyIdentifier.LOG_INTERVAL, new BACnetValue.Unsigned(99), ErrorCode.VALUE_OUT_OF_RANGE},
                {PropertyIdentifier.LOG_INTERVAL, new BACnetValue.Unsigned(8_640_001), ErrorCode.VALUE_OUT_OF_RANGE},
                {PropertyIdentifier.START_TIME, new BACnetValue.Bool(true), ErrorCode.INVALID_DATA_TYPE},
                {PropertyIdentifier.START_TIME, new BACnetValue.ValueList(List.of(
                        new BACnetValue.Date(2026, 2, 31, BACnetValue.Date.UNSPECIFIED),
                        new BACnetValue.Time(0, 0, 0, 0))), ErrorCode.VALUE_OUT_OF_RANGE}}) {
            assertThatThrownBy(() -> t.write((PropertyIdentifier) bad[0], (BACnetValue) bad[1], T0))
                    .as(bad[0] + " " + bad[1]).isInstanceOf(PropertyException.class)
                    .extracting(e -> ((PropertyException) e).error().errorCode()).isEqualTo(bad[2]);
        }
        assertThat(t.recordCount()).as("a refused write changed nothing").isEqualTo(2);
        t.write(PropertyIdentifier.LOG_INTERVAL, new BACnetValue.Unsigned(200), T0);
        assertThat(t.read(PropertyIdentifier.LOG_INTERVAL)).isEqualTo(new BACnetValue.Unsigned(200));
        assertThat(t.isWritable(PropertyIdentifier.TOTAL_RECORD_COUNT)).isFalse();
        assertThat(t.isWritable(PropertyIdentifier.LOG_BUFFER)).isFalse();
        assertThat(t.isWritable(PropertyIdentifier.TRIGGER)).as("a polled log has no Trigger").isFalse();
    }

    @Test
    @Requirement({"REQ-OBJ-TL-002", "REQ-RR-005"})
    void purgingAndDisablingLeaveALogStatusRecord() throws Exception {
        TrendLogObject t = log(polled(1));
        t.add(T0, new BACnetValue.Real(1));
        t.add(T0, new BACnetValue.Real(2));
        t.write(PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(0), T0);
        assertThat(t.recordCount()).isEqualTo(1);
        assertThat(t.totalRecordCount()).as("the purge is a record").isEqualTo(3);
        TrendLogObject.LogRecord purged = t.select(RangeSpec.all()).records().getFirst();
        assertThat(purged.kind()).isEqualTo(TrendLogObject.Kind.STATUS);
        assertThat(purged.datum()).isEqualTo(new BACnetValue.BitString(false, true, false));
        assertThat(EventAndLogAnswers.logRecord(purged).get(1)).isEqualTo(new BACnetValue.Constructed(1,
                List.of(new BACnetValue.Context(0, Octets.bitString(
                        new BACnetValue.BitString(false, true, false))))));

        t.write(PropertyIdentifier.ENABLE, new BACnetValue.Bool(false), T0);
        assertThat(t.select(RangeSpec.all()).records().getLast().datum())
                .isEqualTo(new BACnetValue.BitString(true, false, false));
        assertThat(t.add(T0, new BACnetValue.Real(3))).as("a disabled log refuses records").isFalse();
        t.write(PropertyIdentifier.BUFFER_SIZE, new BACnetValue.Unsigned(2), T0);
        assertThat(t.read(PropertyIdentifier.BUFFER_SIZE)).isEqualTo(new BACnetValue.Unsigned(2));
        assertThat(t.recordCount()).as("a new size purges, leaving the status record").isEqualTo(1);
    }

    @Test
    @Requirement("REQ-RR-005")
    void aFailureIsRecordedOnceUntilASampleSucceeds() throws Exception {
        TrendLogObject t = log(polled(1));
        assertThat(t.addFailure(T0, ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT)).isTrue();
        assertThat(t.addFailure(T0, ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT)).isFalse();
        assertThat(t.add(T0, new BACnetValue.Real(1), new BACnetValue.BitString(true, false, false, false))).isTrue();
        assertThat(t.addFailure(T0, ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT)).isTrue();
        List<TrendLogObject.LogRecord> records = t.select(RangeSpec.all()).records();
        assertThat(records).extracting(TrendLogObject.LogRecord::kind).containsExactly(TrendLogObject.Kind.FAILURE,
                TrendLogObject.Kind.DATA, TrendLogObject.Kind.FAILURE);
        assertThat(EventAndLogAnswers.logRecord(records.get(0)).get(1)).isEqualTo(new BACnetValue.Constructed(1,
                List.of(new BACnetValue.Constructed(8, List.of(
                        new BACnetValue.Enumerated(ErrorClass.OBJECT.value()),
                        new BACnetValue.Enumerated(ErrorCode.UNKNOWN_OBJECT.value()))))));
        List<BACnetValue> data = EventAndLogAnswers.logRecord(records.get(1));
        assertThat(data).hasSize(3);
        assertThat(data.get(2)).isEqualTo(new BACnetValue.Context(2, Octets.bitString(
                new BACnetValue.BitString(true, false, false, false))));
    }

    @Test
    @Requirement("REQ-OBJ-TL-003")
    void thePropertyListFollowsTheConfiguration() {
        assertThat(log(polled(1)).properties()).contains(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY,
                PropertyIdentifier.START_TIME, PropertyIdentifier.STOP_TIME, PropertyIdentifier.LOG_INTERVAL,
                PropertyIdentifier.ALIGN_INTERVALS, PropertyIdentifier.INTERVAL_OFFSET)
                .doesNotContain(PropertyIdentifier.TRIGGER);
        TrendLogObject triggered = log(LocalObject.trendLog(2, "t")
                .logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE));
        assertThat(triggered.properties()).contains(PropertyIdentifier.TRIGGER, PropertyIdentifier.START_TIME)
                .doesNotContain(PropertyIdentifier.LOG_INTERVAL);
        assertThat(triggered.read(PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(2));
        assertThat(triggered.read(PropertyIdentifier.TRIGGER)).isEqualTo(new BACnetValue.Bool(false));
        assertThat(log(LocalObject.trendLog(3, "plain")).properties()).doesNotContain(
                PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY, PropertyIdentifier.START_TIME,
                PropertyIdentifier.TRIGGER, PropertyIdentifier.LOG_INTERVAL);
        assertThat(triggered.read(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY)).isEqualTo(
                new BACnetValue.ValueList(List.of(
                        new BACnetValue.Context(0, Octets.objectIdentifier(AV1)),
                        new BACnetValue.Context(1, Octets.unsigned(
                                PropertyIdentifier.PRESENT_VALUE.value())))));
    }

    @Test
    void theBuilderRejectsAnInconsistentLog() {
        assertThatThrownBy(() -> LocalObject.trendLog(1, "a").logInterval(Duration.ofSeconds(5)).build())
                .as("an interval without a source").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.trendLog(1, "a").logWindow(T0, T0.plusDays(1)).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).logInterval(Duration.ofMillis(999)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).logInterval(Duration.ofSeconds(1).plusMillis(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).logInterval(Duration.ofDays(1).plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).alignIntervals(Duration.ofSeconds(10)).build())
                .as("offset not shorter than the interval").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).alignIntervals(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> polled(1).logWindow(T0.plusSeconds(1), T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").logInterval(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the server ---------------------------------------------------------------------------------------------

    private static void objects(BACnetServer s) {
        s.addObject(polled(10).build());
        s.addObject(LocalObject.trendLog(11, "triggered").bufferSize(4)
                .logDeviceObjectProperty(AV1, PropertyIdentifier.PRESENT_VALUE).build());
        s.addObject(LocalObject.trendLog(12, "broken").bufferSize(4)
                .logDeviceObjectProperty(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 999),
                        PropertyIdentifier.PRESENT_VALUE).logInterval(Duration.ofSeconds(2)).build());
        s.addObject(LocalObject.trendLog(13, "text").bufferSize(4)
                .logDeviceObjectProperty(AV1, PropertyIdentifier.OBJECT_NAME).logInterval(Duration.ofSeconds(2))
                .build());
    }

    private static ReadRangeResult buffer(LoopbackPair p, ObjectIdentifier log) throws Exception {
        return await(p.client.readRange(ServerLoopbackTest.DEVICE, log, LOG_BUFFER, RangeSpec.all()));
    }

    @Test
    @Requirement({"REQ-OBJ-TL-003", "REQ-RR-005"})
    void theServerSamplesTheSourceOnItsTick() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerPolledLogTest::objects)) {
            ObjectDatabase db = ((DefaultBACnetServer) p.server).database();
            p.server.updatePresentValue(AV1, new BACnetValue.Real(21.5f));
            LocalDateTime now = LocalDateTime.now();
            db.tick(now);
            p.server.updatePresentValue(AV1, new BACnetValue.Real(23f));
            db.tick(now.plusSeconds(5));
            db.tick(now.plusSeconds(10));
            ReadRangeResult r = buffer(p, POLLED);
            assertThat(r.itemCount()).isEqualTo(2);
            List<BACnetValue> items = r.itemData();
            assertThat(((BACnetValue.Constructed) items.get(1)).values()).containsExactly(
                    new BACnetValue.Context(2, Octets.real(21.5f)));
            assertThat(((BACnetValue.Constructed) items.get(4)).values()).containsExactly(
                    new BACnetValue.Context(2, Octets.real(23f)));
            assertThat(items.get(2)).as("the source's Status_Flags travel with the record")
                    .isInstanceOf(BACnetValue.Context.class);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.TOTAL_RECORD_COUNT)))).isEqualTo(new BACnetValue.Unsigned(2));
        }
    }

    @Test
    @Requirement("REQ-RR-005")
    void aSourceThatCannotBeReadLeavesOneFailureRecord() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerPolledLogTest::objects)) {
            ObjectDatabase db = ((DefaultBACnetServer) p.server).database();
            LocalDateTime now = LocalDateTime.now();
            for (int i = 0; i < 5; i++) {
                db.tick(now.plusSeconds(2L * i));
            }
            ObjectIdentifier broken = ObjectIdentifier.of(ObjectType.TREND_LOG, 12);
            ObjectIdentifier text = ObjectIdentifier.of(ObjectType.TREND_LOG, 13);
            assertThat(buffer(p, broken).itemCount()).as("one failure for five polls").isEqualTo(1);
            assertThat(((BACnetValue.Constructed) buffer(p, broken).itemData().get(1)).values().getFirst())
                    .isInstanceOf(BACnetValue.Constructed.class);
            assertThat(buffer(p, text).itemCount()).as("a character string is not loggable").isEqualTo(1);
        }
    }

    @Test
    @Requirement({"REQ-OBJ-TL-002", "REQ-OBJ-TL-003", "SEC-SRV-001"})
    void writesAndTriggerThroughTheWireFollowThePolicy() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerPolledLogTest::objects)) {
            PropertyReference trigger = PropertyReference.of(PropertyIdentifier.TRIGGER);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, TRIGGERED, trigger,
                    new BACnetValue.Bool(true))).errorClass()).isEqualTo(ErrorClass.SECURITY);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.ENABLE), new BACnetValue.Bool(false))).errorClass())
                    .isEqualTo(ErrorClass.SECURITY);
            assertThat(buffer(p, TRIGGERED).itemCount()).isZero();
        }
        try (LoopbackPair p = LoopbackPair.start(b -> b.writePolicy(WritePolicy.allowAll()),
                ServerPolledLogTest::objects)) {
            PropertyReference trigger = PropertyReference.of(PropertyIdentifier.TRIGGER);
            p.server.updatePresentValue(AV1, new BACnetValue.Real(17f));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, TRIGGERED, trigger, new BACnetValue.Bool(true)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, TRIGGERED, trigger, new BACnetValue.Bool(false)));
            assertThat(buffer(p, TRIGGERED).itemCount()).as("only TRUE samples").isEqualTo(1);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, TRIGGERED, trigger)))
                    .isEqualTo(new BACnetValue.Bool(false));

            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, TRIGGERED,
                    PropertyReference.of(PropertyIdentifier.ENABLE), new BACnetValue.Bool(false)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, TRIGGERED, trigger, new BACnetValue.Bool(true)));
            assertThat(buffer(p, TRIGGERED).itemCount()).as("a disabled log does not sample (+ its status record)")
                    .isEqualTo(2);

            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.RECORD_COUNT), new BACnetValue.Unsigned(0)));
            assertThat(buffer(p, POLLED).itemCount()).as("the purge record").isEqualTo(1);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.RECORD_COUNT), new BACnetValue.Unsigned(3))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.TOTAL_RECORD_COUNT), new BACnetValue.Unsigned(0)))
                    .errorCode()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.LOG_BUFFER), new BACnetValue.Unsigned(0)))
                    .errorCode()).isEqualTo(ErrorCode.WRITE_ACCESS_DENIED);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED, trigger,
                    new BACnetValue.Bool(true))).errorCode()).as("a polled log has no Trigger")
                    .isEqualTo(ErrorCode.UNKNOWN_PROPERTY);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, POLLED,
                    PropertyReference.of(PropertyIdentifier.ENABLE, 1), new BACnetValue.Bool(true))).errorCode())
                    .isEqualTo(ErrorCode.PROPERTY_IS_NOT_AN_ARRAY);
        }
    }

    @Test
    @Requirement({"REQ-OBJ-TL-003", "SEC-SRV-004"})
    void theMinimumIntervalIsAnEnforcedLimit() throws Exception {
        ServerLimits limits = ServerLimits.builder().minLogIntervalSeconds(30).build();
        assertThat(limits.minLogIntervalSeconds()).isEqualTo(30);
        assertThat(ServerLimits.defaults().minLogIntervalSeconds()).isEqualTo(1);
        assertThatThrownBy(() -> ServerLimits.builder().minLogIntervalSeconds(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerLimits.builder().minLogIntervalSeconds(86_401))
                .isInstanceOf(IllegalArgumentException.class);
        try (LoopbackPair p = LoopbackPair.start(b -> b.limits(limits).writePolicy(WritePolicy.allowAll()),
                s -> s.addObject(polled(20).logInterval(Duration.ofSeconds(60)).build()))) {
            assertThatThrownBy(() -> p.server.addObject(polled(21).logInterval(Duration.ofSeconds(29)).build()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("below the server's limit");
            ObjectIdentifier ok = ObjectIdentifier.of(ObjectType.TREND_LOG, 20);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, ok,
                    PropertyReference.of(PropertyIdentifier.LOG_INTERVAL), new BACnetValue.Unsigned(2_999))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, ok,
                    PropertyReference.of(PropertyIdentifier.LOG_INTERVAL), new BACnetValue.Unsigned(3_000)));
        }
    }

    @Test
    @Requirement("REQ-RR-005")
    void applicationRecordsCanCarryTheStatusFlags() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerPolledLogTest::objects)) {
            assertThat(p.server.logRecord(TRIGGERED, Instant.parse("2026-12-06T10:00:00Z"), new BACnetValue.Real(1),
                    true, false, false, true)).isTrue();
            List<BACnetValue> item = buffer(p, TRIGGERED).itemData();
            assertThat(item).hasSize(3);
            assertThat(item.get(2)).isEqualTo(new BACnetValue.Context(2, Octets.bitString(
                    new BACnetValue.BitString(true, false, false, true))));
        }
    }
}
