package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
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
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.server.internal.TrendLogObject.Kind;
import com.monindo.protocol.bacnet.server.internal.TrendLogObject.LogRecord;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The records of a Trend Log across a restart of a server with a state store (SEC-SRV-011). */
@Timeout(30)
class TrendLogStoreTest {

    private static final ObjectIdentifier LOG = ObjectIdentifier.of(ObjectType.TREND_LOG, 9);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 10, 0);
    private static final Instant TIME = Instant.parse("2026-12-25T09:00:00.123Z");

    private final FaultStore store = new FaultStore();

    private LoopbackPair start(Consumer<BACnetServer> objects) throws Exception {
        return LoopbackPair.start(b -> b.stateStore(store).writePolicy(WritePolicy.allowAll()), objects);
    }

    private static void withLog(BACnetServer s) {
        s.addObject(LocalObject.trendLog(9, "History").bufferSize(10).build());
    }

    private static ObjectDatabase database(LoopbackPair p) {
        return ((DefaultBACnetServer) p.server).database();
    }

    /** What the log holds: the kind and the value of each record. */
    private static List<String> kinds(LoopbackPair p) throws Exception {
        List<String> out = new ArrayList<>();
        for (RecordBuffer.Entry e : database(p).logs().readRange(LOG,
                PropertyReference.of(PropertyIdentifier.LOG_BUFFER), RangeSpec.all()).records()) {
            LogRecord r = (LogRecord) e;
            out.add(switch (r.kind()) {
                case DATA -> Float.toString(((BACnetValue.Real) r.datum()).value());
                case STATUS -> ((BACnetValue.BitString) r.datum()).get(2) ? "interrupted"
                        : ((BACnetValue.BitString) r.datum()).get(1) ? "purged" : "disabled";
                case FAILURE -> "failure";
                case MEMBERS -> "members";
            });
        }
        return out;
    }

    private static void write(LoopbackPair p, PropertyIdentifier property, BACnetValue value) throws Exception {
        await(p.client.writeProperty(ServerLoopbackTest.DEVICE, LOG, PropertyReference.of(property), value));
    }

    @Test
    @Requirement({"REQ-OBJ-TL-002", "SEC-SRV-011"})
    void theRecordsSurviveARestartWhichTheLogTells() throws Exception {
        try (LoopbackPair p = start(TrendLogStoreTest::withLog)) {
            p.server.logRecord(LOG, TIME, new BACnetValue.Real(1f));
            p.server.logRecord(LOG, TIME.plusSeconds(1), new BACnetValue.Real(2f));
        }
        try (LoopbackPair p = start(TrendLogStoreTest::withLog)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(kinds(p)).containsExactly("1.0", "2.0", "interrupted");
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, LOG,
                    PropertyIdentifier.TOTAL_RECORD_COUNT))).isEqualTo(new BACnetValue.Unsigned(3));
            // The network empties the log: the write itself stores that, and the records do not come back.
            write(p, PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(0));
            store.fail = true;
        }
        store.fail = false;
        try (LoopbackPair p = start(TrendLogStoreTest::withLog)) {
            assertThat(kinds(p)).containsExactly("purged", "interrupted");
            write(p, PropertyIdentifier.ENABLE, new BACnetValue.Bool(false));
        }
        try (LoopbackPair p = start(TrendLogStoreTest::withLog)) {
            assertThat(kinds(p)).as("a log that is off was not interrupted")
                    .containsExactly("purged", "interrupted", "disabled");
        }
    }

    @Test
    void aRecordThatTheApplicationGivesAgainIsNotAddedTwice() throws Exception {
        Consumer<BACnetServer> history = s -> {
            withLog(s);
            s.logRecord(LOG, TIME, new BACnetValue.Real(1f));
            s.logRecord(LOG, TIME.plusSeconds(1), new BACnetValue.Real(2f));
        };
        start(history).close();
        try (LoopbackPair p = start(s -> {
            history.accept(s);
            s.logRecord(LOG, TIME.plusSeconds(2), new BACnetValue.Real(3f));
        })) {
            assertThat(kinds(p)).containsExactly("1.0", "2.0", "interrupted", "3.0");
        }
    }

    @Test
    @Requirement("SEC-SRV-004")
    void theRecordsAreWrittenOnceAMinuteAndAtTheStop() throws Exception {
        AtomicLong nanos = new AtomicLong();
        try (LoopbackPair p = start(s -> {
            withLog(s);
            ((DefaultBACnetServer) s).database().setNanoClock(nanos::get);
        })) {
            p.server.logRecord(LOG, TIME, new BACnetValue.Real(1f));
            nanos.addAndGet(DatabaseState.TREND_INTERVAL_NANOS - 1);
            p.server.logRecord(LOG, TIME.plusSeconds(1), new BACnetValue.Real(2f));
            TimeUnit.MILLISECONDS.sleep(1_500); // longer than the interval of the other local changes
            assertThat(store.holds(LOG)).isFalse();
            nanos.incrementAndGet();
            for (int i = 0; i < 200 && !store.holds(LOG); i++) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertThat(store.holds(LOG)).isTrue();
            p.server.logRecord(LOG, TIME.plusSeconds(2), new BACnetValue.Real(3f));
        }
        try (LoopbackPair p = start(TrendLogStoreTest::withLog)) {
            assertThat(kinds(p)).containsExactly("1.0", "2.0", "3.0", "interrupted");
        }
    }

    private static TrendLogObject log(int size) {
        return new TrendLogObject(LocalObject.trendLog(1, "Log").bufferSize(size).build(), 100, 100_000);
    }

    @Test
    void everyKindOfRecordIsRestoredAsItWas() throws Exception {
        TrendLogObject log = log(100);
        BACnetValue.BitString flags = new BACnetValue.BitString(true, false, false, true);
        for (BACnetValue v : List.of(new BACnetValue.Bool(true), new BACnetValue.Real(1.5f),
                new BACnetValue.Enumerated(3), new BACnetValue.Unsigned(4), new BACnetValue.Signed(-5),
                new BACnetValue.BitString(true, false, true), BACnetValue.Null.INSTANCE)) {
            log.add(NOW, v, flags);
            log.add(NOW, v);
        }
        log.addFailure(NOW, ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT);
        log.write(PropertyIdentifier.ENABLE, new BACnetValue.Bool(false), NOW);
        TrendLogObject again = log(100);
        again.write(PropertyIdentifier.ENABLE, new BACnetValue.Bool(false), NOW);
        again.write(PropertyIdentifier.RECORD_COUNT, new BACnetValue.Unsigned(0), NOW);
        TrendLogObject off = log(100);
        off.restore(PropertyIdentifier.ENABLE, new BACnetValue.Bool(false));
        off.restoreRecords(log.storedRecords(), NOW);
        assertThat(off.select(RangeSpec.all()).records()).isEqualTo(log.select(RangeSpec.all()).records());
    }

    @Test
    @Requirement("SEC-SRV-004")
    void theStoredRecordsAreBoundedAndTheNewestStay() throws Exception {
        TrendLogObject log = log(20_000);
        boolean[] bits = new boolean[800];
        for (int i = 0; i < 20_000; i++) {
            log.add(NOW, i % 2 == 0 ? new BACnetValue.Real(i) : new BACnetValue.BitString(bits));
        }
        List<BACnetValue> stored = log.storedRecords();
        assertThat(stored.size()).isBetween(1_000, 9_000);
        assertThat(StateCodec.encode(StateCodec.FIELDS, List.of(new BACnetValue.Constructed(StateCodec.FIELD_TAG,
                stored))).length).isLessThan(StateCodec.LOG_RECORDS + 1_000);
        TrendLogObject again = log(100);
        again.restoreRecords(stored, NOW);
        assertThat(again.totalRecordCount()).isEqualTo(20_001);
        assertThat(again.recordCount()).isEqualTo(100);
        assertThat(again.select(RangeSpec.all()).records().getLast().kind()).isEqualTo(Kind.STATUS);
    }

    @Test
    @Requirement("SEC-SRV-011")
    void aDamagedRecordIsRefusedAndTheLogStaysAsItWas() {
        TrendLogObject log = log(10);
        log.add(NOW, new BACnetValue.Real(1f));
        List<BACnetValue> good = ((BACnetValue.Constructed) log.storedRecords().getLast()).values();
        BACnetValue one = new BACnetValue.Unsigned(1);
        for (List<BACnetValue> bad : List.<List<BACnetValue>>of(
                with(good, 0, new BACnetValue.Unsigned(0)),
                with(good, 0, new BACnetValue.Unsigned(2)),
                with(good, 3, new BACnetValue.Unsigned(3)),
                with(good, 3, one),
                with(good, 3, new BACnetValue.Unsigned(2)),
                with(good, 4, BACnetValue.CharacterString.of("text")),
                good.subList(0, 4),
                List.of(good.get(0), good.get(1), good.get(2), good.get(3), good.get(4), one),
                List.of(good.get(0), good.get(1), good.get(2), good.get(3), good.get(4),
                        new BACnetValue.BitString(true)))) {
            TrendLogObject target = log(10);
            assertThatThrownBy(() -> target.restoreRecords(List.of(one, new BACnetValue.Constructed(0, bad)), NOW))
                    .as("%s", bad).isInstanceOf(DecodeException.class);
            assertThat(target.totalRecordCount()).isZero();
        }
        assertThatThrownBy(() -> log(10).restoreRecords(List.of(), NOW)).isInstanceOf(DecodeException.class);
    }

    private static List<BACnetValue> with(List<BACnetValue> record, int index, BACnetValue value) {
        List<BACnetValue> out = new ArrayList<>(record);
        out.set(index, value);
        return out;
    }
}
