package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.apdu.RangeCodec;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.ReadRangeResult;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.kb.Hex;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ServerLimits;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Trend Log objects and ReadRange against the library's server (REQ-RR-001). */
@Timeout(30)
class ServerTrendLogTest {

    static final ObjectIdentifier LOG1 = ObjectIdentifier.of(ObjectType.TREND_LOG, 1);
    static final ObjectIdentifier LOG2 = ObjectIdentifier.of(ObjectType.TREND_LOG, 2);
    private static final PropertyReference LOG_BUFFER = PropertyReference.of(PropertyIdentifier.LOG_BUFFER);
    private static final Instant T0 = Instant.parse("2026-12-05T10:00:00Z");

    private static void logs(BACnetServer s) {
        s.addObject(LocalObject.trendLog(1, "Outside air log").bufferSize(5).description("every minute").build());
        s.addObject(LocalObject.trendLog(2, "Event log").bufferSize(2).stopWhenFull().build());
    }

    private static LoopbackPair start(Consumer<BACnetServer.Builder> custom) throws Exception {
        return LoopbackPair.start(custom, ServerTrendLogTest::logs);
    }

    /** Seven records, one a minute from T0 (values 1..7): the five-record buffer keeps 3..7. */
    private static void fill(BACnetServer s) {
        for (int i = 1; i <= 7; i++) {
            assertThat(s.logRecord(LOG1, T0.plusSeconds(60L * (i - 1)), new BACnetValue.Real(i))).isTrue();
        }
    }

    private static ReadRangeResult readRange(LoopbackPair p, RangeSpec range) throws Exception {
        return await(p.client.readRange(ServerLoopbackTest.DEVICE, LOG1, LOG_BUFFER, range));
    }

    /** The log datum of each record of a ReadRange answer: [0] time stamp, [1] datum. */
    private static List<BACnetValue> datums(ReadRangeResult r) {
        List<BACnetValue> out = new ArrayList<>();
        for (int i = 1; i < r.itemData().size(); i += 2) {
            out.add(((BACnetValue.Constructed) r.itemData().get(i)).values().getFirst());
        }
        return out;
    }

    private static BACnetValue.Context real(float f) {
        return new BACnetValue.Context(2, Octets.real(f));
    }

    @Test
    @Requirement({"REQ-RR-001", "REQ-RR-002", "REQ-RR-004"})
    void theWholeBufferAndEachRangeForm() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            fill(p.server);
            ReadRangeResult all = readRange(p, RangeSpec.all());
            assertThat(all.itemCount()).isEqualTo(5);
            assertThat(all.firstItem()).isTrue();
            assertThat(all.lastItem()).isTrue();
            assertThat(all.moreItems()).isFalse();
            assertThat(all.firstSequenceNumber()).isEmpty();
            assertThat(datums(all)).containsExactly(real(3), real(4), real(5), real(6), real(7));
            BACnetValue.Constructed stamp = (BACnetValue.Constructed) all.itemData().getFirst();
            LocalDateTime third = LocalDateTime.ofInstant(T0.plusSeconds(120), ZoneId.systemDefault());
            assertThat(stamp.values()).containsExactly(ServerValues.date(third), ServerValues.time(third));

            ReadRangeResult byPosition = readRange(p, new RangeSpec.ByPosition(2, 2));
            assertThat(datums(byPosition)).containsExactly(real(4), real(5));
            assertThat(byPosition.firstItem()).isFalse();
            assertThat(byPosition.lastItem()).isFalse();
            ReadRangeResult backwards = readRange(p, new RangeSpec.ByPosition(5, -2));
            assertThat(datums(backwards)).containsExactly(real(6), real(7));
            assertThat(backwards.lastItem()).isTrue();
            assertThat(readRange(p, new RangeSpec.ByPosition(9, 2)).itemCount()).isZero();

            ReadRangeResult bySequence = readRange(p, new RangeSpec.BySequenceNumber(4, 10));
            assertThat(datums(bySequence)).containsExactly(real(4), real(5), real(6), real(7));
            assertThat(bySequence.firstSequenceNumber()).hasValue(4);
            ReadRangeResult bySequenceBack = readRange(p, new RangeSpec.BySequenceNumber(4, -5));
            assertThat(datums(bySequenceBack)).containsExactly(real(3), real(4));
            assertThat(bySequenceBack.firstSequenceNumber()).hasValue(3);
            assertThat(bySequenceBack.firstItem()).isTrue();
            assertThat(readRange(p, new RangeSpec.BySequenceNumber(1, 3)).itemCount()).as("dropped").isZero();

            LocalDateTime ref = LocalDateTime.ofInstant(T0.plusSeconds(150), ZoneId.systemDefault());
            ReadRangeResult after = readRange(p, new RangeSpec.ByTime(ServerValues.date(ref),
                    ServerValues.time(ref), 2));
            assertThat(datums(after)).containsExactly(real(4), real(5));
            assertThat(after.firstSequenceNumber()).hasValue(4);
            ReadRangeResult before = readRange(p, new RangeSpec.ByTime(ServerValues.date(ref),
                    ServerValues.time(ref), -2));
            assertThat(datums(before)).containsExactly(real(3));
            LocalDateTime late = ref.plusDays(1);
            assertThat(readRange(p, new RangeSpec.ByTime(ServerValues.date(late), ServerValues.time(late), 3))
                    .itemCount()).isZero();
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE, LOG1, LOG_BUFFER,
                    new RangeSpec.ByTime(new BACnetValue.Date(BACnetValue.Date.UNSPECIFIED, 12, 5,
                            BACnetValue.Date.UNSPECIFIED), ServerValues.time(ref), 2))))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE));
        }
    }

    @Test
    @Requirement("REQ-RR-001")
    void everyDatumTypeIsLoggedAndTheEmptyLogAnswers() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            assertThat(readRange(p, RangeSpec.all()).itemCount()).isZero();
            List<BACnetValue> values = List.of(new BACnetValue.Bool(true), new BACnetValue.Enumerated(3),
                    new BACnetValue.Unsigned(300), new BACnetValue.Signed(-2),
                    new BACnetValue.BitString(true, false, true), BACnetValue.Null.INSTANCE);
            for (int i = 0; i < values.size() - 1; i++) {
                p.server.logRecord(LOG1, T0.plusSeconds(i), values.get(i));
            }
            ReadRangeResult r = readRange(p, RangeSpec.all());
            assertThat(datums(r)).containsExactly(new BACnetValue.Context(1, new byte[] {1}),
                    new BACnetValue.Context(3, new byte[] {3}), new BACnetValue.Context(4, new byte[] {1, 44}),
                    new BACnetValue.Context(5, new byte[] {(byte) 0xFE}),
                    new BACnetValue.Context(6, new byte[] {5, (byte) 0xA0}));
            p.server.logRecord(LOG1, T0.plusSeconds(9), values.getLast());
            assertThat(datums(readRange(p, new RangeSpec.ByPosition(5, -1))))
                    .containsExactly(new BACnetValue.Context(7, new byte[0]));
        }
    }

    @Test
    @Requirement({"REQ-RR-001", "REQ-OBJ-TL", "SEC-SRV-004"})
    void theBufferIsBoundedAndStopWhenFullRefusesRecords() throws Exception {
        try (LoopbackPair p = start(b -> b.limits(ServerLimits.builder().maxLogBufferSize(100).build()))) {
            fill(p.server);
            assertThat(read(p, LOG1, PropertyIdentifier.RECORD_COUNT)).isEqualTo(new BACnetValue.Unsigned(5));
            assertThat(read(p, LOG1, PropertyIdentifier.TOTAL_RECORD_COUNT)).isEqualTo(new BACnetValue.Unsigned(7));
            assertThat(read(p, LOG1, PropertyIdentifier.BUFFER_SIZE)).isEqualTo(new BACnetValue.Unsigned(5));
            assertThat(read(p, LOG1, PropertyIdentifier.LOGGING_TYPE)).isEqualTo(new BACnetValue.Enumerated(2));
            assertThat(read(p, LOG1, PropertyIdentifier.STOP_WHEN_FULL)).isEqualTo(new BACnetValue.Bool(false));
            assertThat(read(p, LOG1, PropertyIdentifier.ENABLE)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, LOG1, PropertyIdentifier.EVENT_STATE)).isEqualTo(new BACnetValue.Enumerated(0));
            assertThat(read(p, LOG1, PropertyIdentifier.STATUS_FLAGS)).isInstanceOf(BACnetValue.BitString.class);
            assertThat(read(p, LOG1, PropertyIdentifier.DESCRIPTION))
                    .isEqualTo(BACnetValue.CharacterString.of("every minute"));

            assertThat(p.server.logRecord(LOG2, T0, new BACnetValue.Real(1))).isTrue();
            assertThat(p.server.logRecord(LOG2, T0, new BACnetValue.Real(2))).isTrue();
            assertThat(p.server.logRecord(LOG2, T0, new BACnetValue.Real(3))).as("stop when full").isFalse();
            assertThat(read(p, LOG2, PropertyIdentifier.STOP_WHEN_FULL)).isEqualTo(new BACnetValue.Bool(true));
            assertThat(read(p, LOG2, PropertyIdentifier.TOTAL_RECORD_COUNT)).isEqualTo(new BACnetValue.Unsigned(2));

            assertThatThrownBy(() -> p.server.addObject(LocalObject.trendLog(3, "Too big").bufferSize(101).build()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.logRecord(LOG1, T0, BACnetValue.CharacterString.of("text")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.logRecord(ServerLoopbackTest.AI1, T0, new BACnetValue.Real(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> p.server.logRecord(LOG1, Instant.parse("2200-01-01T00:00:00Z"),
                    new BACnetValue.Real(1))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void sequenceNumbersWrapToOneAfterTheLargestUnsigned32() throws Exception {
        TrendLogObject log = new TrendLogObject(LocalObject.trendLog(9, "wrap").bufferSize(3).build());
        java.lang.reflect.Field buffer = TrendLogObject.class.getDeclaredField("buffer");
        buffer.setAccessible(true);
        java.lang.reflect.Field total = RecordBuffer.class.getDeclaredField("total");
        total.setAccessible(true);
        total.setLong(buffer.get(log), 0xFFFF_FFFEL);
        LocalDateTime now = LocalDateTime.of(2026, 12, 5, 10, 0);
        log.add(now, new BACnetValue.Real(1));
        log.add(now, new BACnetValue.Real(2));
        assertThat(log.select(RangeSpec.all()).records()).extracting(TrendLogObject.LogRecord::sequence)
                .containsExactly(0xFFFF_FFFFL, 1L);
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, o, PropertyReference.of(id)));
    }

    @Test
    @Requirement({"REQ-RR-001", "REQ-RR-003"})
    void logBufferIsReadWithReadRangeOnly() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            assertThat(errorOf(p.client.readProperty(ServerLoopbackTest.DEVICE, LOG1, LOG_BUFFER)))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.READ_ACCESS_DENIED));
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE, ServerLoopbackTest.AI1,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), RangeSpec.all())))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.PROPERTY_IS_NOT_A_LIST));
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE, LOG1,
                    PropertyReference.of(PropertyIdentifier.RECORD_COUNT), RangeSpec.all())))
                    .isEqualTo(new BACnetError(ErrorClass.SERVICES, ErrorCode.PROPERTY_IS_NOT_A_LIST));
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE, LOG1,
                    PropertyReference.of(PropertyIdentifier.PRESENT_VALUE), RangeSpec.all())))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY));
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE, LOG1,
                    PropertyReference.of(PropertyIdentifier.LOG_BUFFER, 1), RangeSpec.all())))
                    .isEqualTo(new BACnetError(ErrorClass.PROPERTY, ErrorCode.PROPERTY_IS_NOT_AN_ARRAY));
            assertThat(errorOf(p.client.readRange(ServerLoopbackTest.DEVICE,
                    ObjectIdentifier.of(ObjectType.TREND_LOG, 77), LOG_BUFFER, RangeSpec.all())))
                    .isEqualTo(new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
            // RPM with ALL: Log_Buffer is reported as a per-property failure, the rest is read.
            BACnetValue list = read(p, LOG1, PropertyIdentifier.PROPERTY_LIST);
            assertThat(((BACnetValue.ValueList) list).values())
                    .contains(new BACnetValue.Enumerated(PropertyIdentifier.LOG_BUFFER.value()));
        }
    }

    @Test
    @Requirement({"REQ-RR-001", "REQ-SEG-005"})
    void aLongAnswerIsCutAndSaysMoreItems() throws Exception {
        try (LoopbackPair p = start(b -> { })) {
            fill(p.server);
            // Max-APDU 50 octets, no segmentation: the oldest records that fit, more-items set.
            Apdu a = p.raw(1, ServiceChoice.READ_RANGE, RangeCodec.encodeReadRange(LOG1, LOG_BUFFER,
                    RangeSpec.all(), 64), false, 0, 0);
            assertThat(a).isInstanceOf(Apdu.ComplexAck.class);
            byte[] params = ((Apdu.ComplexAck) a).parameters();
            assertThat(params.length).isLessThanOrEqualTo(50 - 3);
            ReadRangeResult r = RangeCodec.decodeReadRangeAck(params, DecodeLimits.DEFAULT);
            assertThat(r.moreItems()).isTrue();
            assertThat(r.firstItem()).isTrue();
            assertThat(r.lastItem()).isFalse();
            assertThat(r.itemCount()).isBetween(1L, 4L);
            assertThat(datums(r).getFirst()).isEqualTo(real(3));

            // Backwards: the newest records, those next to the reference, are kept.
            Apdu back = p.raw(2, ServiceChoice.READ_RANGE, RangeCodec.encodeReadRange(LOG1, LOG_BUFFER,
                    new RangeSpec.BySequenceNumber(7, -5), 64), false, 0, 0);
            ReadRangeResult rb = RangeCodec.decodeReadRangeAck(((Apdu.ComplexAck) back).parameters(),
                    DecodeLimits.DEFAULT);
            assertThat(rb.moreItems()).isTrue();
            assertThat(rb.lastItem()).isTrue();
            assertThat(datums(rb).getLast()).isEqualTo(real(7));
            assertThat(rb.firstSequenceNumber()).hasValue(8 - rb.itemCount());

            // Corpus OM-003 (trend-log 0, by position 1, count 2): trend-log 0 is not served here.
            Apdu om003 = p.raw(3, ServiceChoice.READ_RANGE, Hex.bytes("0c0500000019833e210131023f"));
            assertThat(om003).isInstanceOf(Apdu.Error.class);
            assertThat(ErrorCodec.decodeError(ServiceChoice.READ_RANGE, ((Apdu.Error) om003).parameters(),
                    DecodeLimits.DEFAULT).error()).isEqualTo(new BACnetError(ErrorClass.OBJECT,
                    ErrorCode.UNKNOWN_OBJECT));
            assertThat(p.raw(4, ServiceChoice.READ_RANGE, new byte[] {0x0c}))
                    .isInstanceOf(Apdu.Reject.class);
        }
    }
}
