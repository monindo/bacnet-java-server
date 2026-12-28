package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.AV;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.NC;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.add;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.listen;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.next;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.none;
import static com.monindo.protocol.bacnet.server.internal.ServerNotificationTest.toClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.RangeSpec;
import com.monindo.protocol.bacnet.client.EventNotification;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.BufferReadyParameter;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.OutOfRangeParameter;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Recipient lists and event states across a restart of a server with a state store. */
@Timeout(30)
class EventStateStoreTest {

    private static final ObjectIdentifier AI = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 40);
    private static final PropertyReference PV = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
    private static final LocalObject.OutOfRange LIMITS = new LocalObject.OutOfRange(80f, 20f, 5f, true, true, 0);

    private final FaultStore store = new FaultStore();

    private static void objects(BACnetServer s) {
        s.addObject(LocalObject.notificationClass(7, "Alarms").priorities(40, 100, 200)
                .ackRequired(EventTransitions.ALL).build());
        LocalObject.EventReporting alarm = LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1);
        s.addObject(LocalObject.analogValue(40, "Alarmed setpoint").writable().presentValue(50f).eventReporting(alarm)
                .outOfRange(LIMITS).build());
        s.addObject(LocalObject.analogInput(40, "Alarmed temperature").presentValue(50f).eventReporting(alarm)
                .outOfRange(LIMITS).build());
    }

    private LoopbackPair start(Consumer<BACnetServer> objects) throws Exception {
        return LoopbackPair.start(b -> b.stateStore(store).writePolicy(w -> true).listElementPolicy(c -> true)
                .alarmAcknowledgementPolicy(a -> true), objects);
    }

    private static BACnetValue read(LoopbackPair p, ObjectIdentifier o, PropertyIdentifier id) throws Exception {
        return await(p.client.readProperty(ServerLoopbackTest.DEVICE, o, id));
    }

    private static BACnetValue.Enumerated state(EventState s) {
        return new BACnetValue.Enumerated(s.value());
    }

    @Test
    @Requirement("REQ-OBJ-NC-003")
    void aRestartKeepsTheRecipientsAndTheAlarmAndAnnouncesNothingTwice() throws Exception {
        BACnetValue recipients;
        BACnetValue stamps;
        EventNotification alarm;
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            p.server.updatePresentValue(AI, new BACnetValue.Real(90f));
            alarm = next(q);
            await(p.client.acknowledgeAlarm(ServerLoopbackTest.DEVICE, 1, AI, EventState.HIGH_LIMIT,
                    alarm.timeStamp(), "operator", alarm.timeStamp()));
            assertThat(next(q).notifyType()).isEqualTo(NotifyType.ACK_NOTIFICATION);
            recipients = read(p, NC, PropertyIdentifier.RECIPIENT_LIST);
            stamps = read(p, AI, PropertyIdentifier.EVENT_TIME_STAMPS);
        }
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(read(p, NC, PropertyIdentifier.RECIPIENT_LIST)).isEqualTo(recipients);
            assertThat(((BACnetValue.ValueList) recipients).values()).isNotEmpty();
            // The client has another address now: it takes the place of the old one.
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, NC,
                    PropertyReference.of(PropertyIdentifier.RECIPIENT_LIST),
                    ServerValues.DESTINATIONS.encode(List.of(toClient(p, false)))));
            BlockingQueue<EventNotification> q = listen(p);
            Thread.sleep(1_200); // the periodic work ran: the placeholder value of the input ends no alarm
            none(q);
            assertThat(read(p, AI, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.HIGH_LIMIT));
            assertThat(read(p, AI, PropertyIdentifier.EVENT_TIME_STAMPS)).isEqualTo(stamps);
            assertThat(read(p, AI, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(EventTransitions.ALL.toBitString());

            p.server.updatePresentValue(AI, new BACnetValue.Real(91f));
            none(q); // still the same alarm
            p.server.updatePresentValue(AI, new BACnetValue.Real(50f));
            EventNotification normal = next(q);
            assertThat(normal.fromState()).isEqualTo(EventState.HIGH_LIMIT);
            assertThat(normal.toState()).isEqualTo(EventState.NORMAL);
        }
    }

    @Test
    void aTransitionIsStoredWithTheWriteThatCausesIt() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PV, new BACnetValue.Real(90f)));
            byte[] first = store.batches.stream().flatMap(b -> b.saves().stream())
                    .filter(s -> s.object().equals(AV)).findFirst().orElseThrow().state();
            synchronized (store) {
                store.states.clear();
                store.states.put(AV, first);
            }
            store.fail = true; // only the first batch stays
        }
        store.fail = false;
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            assertThat(read(p, AV, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.HIGH_LIMIT));
            assertThat(read(p, AV, PropertyIdentifier.ACKED_TRANSITIONS))
                    .isEqualTo(new EventTransitions(false, true, true).toBitString());
        }
    }

    @Test
    void aFailedCommitNotifiesNobody() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            store.fail = true;
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PV, new BACnetValue.Real(90f)))
                    .errorCode()).isEqualTo(ErrorCode.OPERATIONAL_PROBLEM);
            none(q);
            assertThat(read(p, AV, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.NORMAL));
            store.fail = false;
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PV, new BACnetValue.Real(90f)));
            assertThat(next(q).toState()).isEqualTo(EventState.HIGH_LIMIT);
        }
    }

    @Test
    void aFaultWaitsForTheApplicationAfterARestart() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            p.server.setReliability(AV, 1);
        }
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            Thread.sleep(1_200);
            assertThat(read(p, AV, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.FAULT));
            p.server.setReliability(AV, 0);
            assertThat(read(p, AV, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.NORMAL));
        }
    }

    @Test
    void aStateOfVersion020LoadsAndItsAlarmIsFoundOnce() throws Exception {
        // Analog Value 2 with Present_Value 60, as release 0.2.0 stored it: it kept no event state.
        ObjectIdentifier old = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 2);
        store.states.put(old, HexFormat.of().parseHex("0121002e9155210044427000002f"));
        try (LoopbackPair p = start(s -> {
            objects(s);
            s.addObject(LocalObject.analogValue(2, "Evented").writable().presentValue(20f)
                    .eventReporting(LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 100))
                    .outOfRange(new LocalObject.OutOfRange(50f, 10f, 1f, true, true, 0)).build());
        })) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            assertThat(p.server.presentValue(old)).isEqualTo(new BACnetValue.Real(60f));
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(next(q).eventObject()).isEqualTo(old);
            none(q);
        }
    }

    private static void enrollment(BACnetServer s) {
        objects(s);
        s.addObject(LocalObject.trendLog(41, "Log").build());
        LocalObject.EventReporting alarm = LocalObject.EventReporting.alarm(7, EventType.OUT_OF_RANGE, 1);
        s.addObject(LocalObject.eventEnrollment(41, "Second limit").eventReporting(alarm)
                .monitors(AI, PropertyIdentifier.PRESENT_VALUE).eventParameters(range(70f)).build());
        s.addObject(LocalObject.eventEnrollment(42, "Log ready").eventReporting(alarm)
                .monitors(ObjectIdentifier.of(ObjectType.TREND_LOG, 41), PropertyIdentifier.LOG_BUFFER)
                .eventParameters(new EventParameter.OfBufferReady(new BufferReadyParameter(3, 0))).build());
    }

    private static EventParameter range(float high) {
        return new EventParameter.OfOutOfRange(new OutOfRangeParameter(0, 0f, high, 0f));
    }

    @Test
    @Requirement("REQ-OBJ-EE-001")
    void anEnrollmentReportsToAClientAndKeepsItsStateAndParameters() throws Exception {
        ObjectIdentifier limit = ObjectIdentifier.of(ObjectType.EVENT_ENROLLMENT, 41);
        ObjectIdentifier ready = ObjectIdentifier.of(ObjectType.EVENT_ENROLLMENT, 42);
        ObjectIdentifier log = ObjectIdentifier.of(ObjectType.TREND_LOG, 41);
        BACnetValue counted;
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            BlockingQueue<EventNotification> q = listen(p);
            add(p, toClient(p, false));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, limit,
                    PropertyReference.of(PropertyIdentifier.EVENT_PARAMETERS), EventParameter.TYPE.encode(range(60f))));
            p.server.updatePresentValue(AI, new BACnetValue.Real(65f)); // below the limit of the input itself
            EventNotification n = next(q);
            assertThat(n.eventObject()).isEqualTo(limit);
            assertThat(n.toState()).isEqualTo(EventState.HIGH_LIMIT);
            while (q.isEmpty()) {
                p.server.logRecord(log, Instant.now(), new BACnetValue.Real(1f));
            }
            assertThat(next(q).eventObject()).isEqualTo(ready);
            q.clear();
            counted = read(p, ready, PropertyIdentifier.EVENT_PARAMETERS);
            assertThat(counted).isNotEqualTo(EventParameter.TYPE.encode(
                    new EventParameter.OfBufferReady(new BufferReadyParameter(3, 0))));
        }
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(read(p, ready, PropertyIdentifier.EVENT_PARAMETERS)).isEqualTo(counted);
            Thread.sleep(1_200);
            assertThat(read(p, limit, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.HIGH_LIMIT));
            p.server.updatePresentValue(AI, new BACnetValue.Real(61f));
            assertThat(read(p, limit, PropertyIdentifier.EVENT_STATE)).as("the limit that the client wrote")
                    .isEqualTo(state(EventState.HIGH_LIMIT));
            p.server.updatePresentValue(AI, new BACnetValue.Real(59f));
            assertThat(read(p, limit, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.NORMAL));
        }
    }

    @Test
    void theValueSurvivesWhenTheApplicationTakesTheEventReportingAway() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV, PV, new BACnetValue.Real(90f)));
        }
        try (LoopbackPair p = start(s -> s.addObject(LocalObject.analogValue(40, "Alarmed setpoint").writable().build()))) {
            assertThat(p.server.presentValue(AV)).isEqualTo(new BACnetValue.Real(90f));
        }
    }

    @Test
    void aValueGivenBeforeTheStartCountsAfterARestart() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            p.server.updatePresentValue(AI, new BACnetValue.Real(90f));
        }
        try (LoopbackPair p = start(s -> {
            objects(s);
            s.updatePresentValue(AI, new BACnetValue.Real(50f));
        })) {
            Thread.sleep(1_300);
            assertThat(read(p, AI, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.NORMAL));
        }
    }

    @Test
    void anEnrollmentFindsAnAlarmInAValueThatTheNetworkWritesAfterARestart() throws Exception {
        ObjectIdentifier limit = ObjectIdentifier.of(ObjectType.EVENT_ENROLLMENT, 41);
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            p.server.updatePresentValue(AI, new BACnetValue.Real(75f));
            assertThat(read(p, limit, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.HIGH_LIMIT));
        }
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AI,
                    PropertyReference.of(PropertyIdentifier.OUT_OF_SERVICE), new BACnetValue.Bool(true)));
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AI, PV, new BACnetValue.Real(40f)));
            Thread.sleep(1_300);
            assertThat(read(p, limit, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.NORMAL));
        }
    }

    @Test
    void aReliabilityAloneDoesNotEndAnAlarmAfterARestart() throws Exception {
        ObjectIdentifier limit = ObjectIdentifier.of(ObjectType.EVENT_ENROLLMENT, 41);
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            p.server.updatePresentValue(AI, new BACnetValue.Real(90f));
        }
        try (LoopbackPair p = start(EventStateStoreTest::enrollment)) {
            p.server.setReliability(AI, 0);
            Thread.sleep(1_300);
            for (ObjectIdentifier o : List.of(AI, limit)) {
                assertThat(read(p, o, PropertyIdentifier.EVENT_STATE)).as("" + o).isEqualTo(state(EventState.HIGH_LIMIT));
            }
            p.server.setReliability(AI, 5);
            for (ObjectIdentifier o : List.of(AI, limit)) {
                assertThat(read(p, o, PropertyIdentifier.EVENT_STATE)).as("" + o).isEqualTo(state(EventState.FAULT));
            }
            p.server.setReliability(AI, 0);
            p.server.updatePresentValue(AI, new BACnetValue.Real(50f));
            for (ObjectIdentifier o : List.of(AI, limit)) {
                assertThat(read(p, o, PropertyIdentifier.EVENT_STATE)).as("" + o).isEqualTo(state(EventState.NORMAL));
            }
        }
    }

    @Test
    void anAlarmThatIsFoundAgainBeforeTheStartIsNotSentTwice() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::objects)) {
            add(p, toClient(p, false));
            p.server.updatePresentValue(AI, new BACnetValue.Real(90f));
        }
        try (LoopbackPair p = start(s -> {
            objects(s);
            s.updatePresentValue(AI, new BACnetValue.Real(95f));
        })) {
            Thread.sleep(1_300);
            assertThat(read(p, AI, PropertyIdentifier.EVENT_STATE)).isEqualTo(state(EventState.HIGH_LIMIT));
            assertThat(p.server.statistics().eventNotificationsSent()).as("the alarm was told before").isZero();
        }
    }

    private static final ObjectIdentifier LOG = ObjectIdentifier.of(ObjectType.EVENT_LOG, 1);

    private static void withLog(BACnetServer s) {
        objects(s);
        s.addObject(LocalObject.eventLog(1, "Events").bufferSize(6).build());
    }

    private static long total(LoopbackPair p) throws Exception {
        return ((BACnetValue.Unsigned) read(p, LOG, PropertyIdentifier.TOTAL_RECORD_COUNT)).value();
    }

    @Test
    @Requirement("REQ-OBJ-EL-003")
    void theRecordsOfAnEventLogSurviveARestartWhichTheLogTells() throws Exception {
        try (LoopbackPair p = start(EventStateStoreTest::withLog)) {
            for (float v : new float[] {90f, 50f, 90f}) {
                p.server.updatePresentValue(AI, new BACnetValue.Real(v));
            }
            assertThat(ReceivedEventsTest.kinds(p)).containsExactly("event", "event", "event");
        }
        try (LoopbackPair p = start(EventStateStoreTest::withLog)) {
            assertThat(p.server.statistics().stateStoreFailures()).isZero();
            assertThat(ReceivedEventsTest.kinds(p)).hasSize(4).startsWith("event", "event", "event");
            assertThat(ReceivedEventsTest.kinds(p).getLast()).contains("logInterrupted=true");
            assertThat(total(p)).isEqualTo(4);
            // The network empties the log: the records do not come back.
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, LOG,
                    PropertyReference.of(PropertyIdentifier.RECORD_COUNT), new BACnetValue.Unsigned(0)));
            byte[] committed = store.batches.getLast().saves().stream().filter(s -> s.object().equals(LOG)).findFirst()
                    .orElseThrow().state();
            synchronized (store) {
                store.states.put(LOG, committed);
            }
            store.fail = true; // what the write itself stored is enough
        }
        store.fail = false;
        try (LoopbackPair p = start(EventStateStoreTest::withLog)) {
            assertThat(ReceivedEventsTest.kinds(p)).hasSize(2).noneMatch("event"::equals);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, LOG,
                    PropertyReference.of(PropertyIdentifier.ENABLE), new BACnetValue.Bool(false)));
        }
        try (LoopbackPair p = start(EventStateStoreTest::withLog)) {
            assertThat(ReceivedEventsTest.kinds(p)).as("a log that is off was not interrupted").hasSize(3);
        }
    }

    private static EventLogObject log(int size) {
        return new EventLogObject(LocalObject.eventLog(1, "Events").bufferSize(size).build(), 100_000);
    }

    private static EventMessage message(int sequence) throws Exception {
        return EventMessage.received(ReceivedEventsTest.alarm(ObjectIdentifier.of(ObjectType.DEVICE, 77), 5, sequence),
                DecodeLimits.DEFAULT);
    }

    @Test
    void theStoredRecordsAreBoundedAndTheNewestStay() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 10, 0);
        EventLogObject log = log(10_000);
        for (int i = 0; i < 10_000; i++) {
            log.add(message(i & 0x7FFF), now);
        }
        List<BACnetValue> stored = log.storedRecords();
        assertThat(stored.size()).isBetween(1_000, 9_000);
        DatabaseState.Field field = DatabaseState.RECORDS;
        List<BACnetValue> group = new ArrayList<>(List.of(
                new BACnetValue.Enumerated(field.property().value()), new BACnetValue.Unsigned(0)));
        group.addAll(stored);
        assertThat(StateCodec.encode(StateCodec.FIELDS, List.of(
                new BACnetValue.Constructed(StateCodec.FIELD_TAG, group))).length)
                .isLessThan(StateCodec.LOG_RECORDS + 1_000);

        EventLogObject again = log(100);
        again.restoreRecords(stored, now);
        assertThat(again.totalRecordCount()).isEqualTo(10_001);
        var kept = again.select(RangeSpec.all()).records();
        assertThat(kept).hasSize(100);
        assertThat(kept.getFirst().sequence()).isEqualTo(9_902);
    }

    @Test
    void aDamagedRecordIsRefusedAndTheLogStaysAsItWas() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 10, 0);
        EventLogObject log = log(10);
        log.add(message(1), now);
        BACnetValue.Constructed good = (BACnetValue.Constructed) log.storedRecords().getLast();
        List<BACnetValue> parts = good.values();
        BACnetValue one = new BACnetValue.Unsigned(1);
        for (List<BACnetValue> bad : List.<List<BACnetValue>>of(
                List.<BACnetValue>of(),
                List.of(new BACnetValue.Unsigned(7), good),
                List.of(one, one),
                List.of(one, new BACnetValue.Constructed(0, List.of(one, parts.get(1), parts.get(2),
                        new BACnetValue.OctetString(new byte[] {9, 1, 2})))),
                List.of(one, new BACnetValue.Constructed(0, List.of(one, parts.get(1), parts.get(2),
                        new BACnetValue.BitString(true)))))) {
            EventLogObject target = log(10);
            assertThatThrownBy(() -> target.restoreRecords(bad, now))
                    .isInstanceOf(DecodeException.class);
            assertThat(target.totalRecordCount()).isZero();
        }
    }
}
