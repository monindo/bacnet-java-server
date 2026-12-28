package com.monindo.protocol.bacnet.server.internal;

import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.await;
import static com.monindo.protocol.bacnet.server.internal.LoopbackPair.errorOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventInformation;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.WritePolicy;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The out-of-range event algorithm: the server sets Event_State from Present_Value (REQ-AE-007), with Time_Delay,
 * Deadband, Limit_Enable and Event_Detection_Enable, and refuses writes of its properties by default (SEC-SRV-001).
 */
@Timeout(30)
class ServerOutOfRangeTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 6, 10, 0, 0);
    static final ObjectIdentifier AV30 = ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 30);

    private static PointObject point(LocalObject.OutOfRange range) {
        return new PointObject(LocalObject.analogValue(30, "Supply temperature").writable().presentValue(50f)
                .eventReporting(LocalObject.EventReporting.alarm(5, EventType.OUT_OF_RANGE, 100))
                .outOfRange(range).build());
    }

    private static LocalObject.OutOfRange range(long delay) {
        return new LocalObject.OutOfRange(100f, 10f, 5f, true, true, delay);
    }

    private static void set(PointObject o, float value) {
        o.setPresentValue(new BACnetValue.Real(value));
    }

    @Test
    @Requirement("REQ-AE-007")
    void limitsMoveTheStateAndTheDeadbandHoldsIt() {
        PointObject o = point(range(0));
        assertThat(o.evaluate(T0)).isFalse();
        set(o, 100f);
        assertThat(o.evaluate(T0)).as("equal to the limit is not above it").isFalse();
        set(o, 100.5f);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.HIGH_LIMIT);
        assertThat(o.statusFlags().get(0)).as("in-alarm").isTrue();
        set(o, 96f);
        assertThat(o.evaluate(T0)).as("inside the deadband").isFalse();
        assertThat(o.eventState()).isEqualTo(EventState.HIGH_LIMIT);
        set(o, 94.9f);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        set(o, 9f);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.LOW_LIMIT);
        set(o, 14f);
        assertThat(o.evaluate(T0)).isFalse();
        set(o, 15.1f);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThat(o.read(PropertyIdentifier.EVENT_STATE)).isEqualTo(new BACnetValue.Enumerated(0));
    }

    @Test
    @Requirement("REQ-AE-007")
    void aTransitionIsStampedAndNeedsItsAcknowledgement() {
        PointObject o = point(range(0));
        set(o, 120f);
        o.evaluate(T0);
        assertThat(o.ackedTransitions().toOffnormal()).isFalse();
        assertThat(o.eventTimeStamps().get(EventStateMachine.TO_OFFNORMAL)).isEqualTo(ServerValues.stamp(T0));
    }

    @Test
    @Requirement("REQ-AE-007")
    void timeDelayHoldsTheTransitionAndIsCancelledWhenTheConditionClears() {
        PointObject o = point(range(30));
        set(o, 120f);
        assertThat(o.evaluate(T0)).as("armed, not fired").isFalse();
        assertThat(o.evaluate(T0.plusSeconds(29))).isFalse();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThat(o.evaluate(T0.plusSeconds(30))).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.HIGH_LIMIT);
        assertThat(o.eventTimeStamps().get(EventStateMachine.TO_OFFNORMAL))
                .as("stamped when the delay elapsed").isEqualTo(ServerValues.stamp(T0.plusSeconds(30)));

        PointObject cancelled = point(range(30));
        set(cancelled, 120f);
        cancelled.evaluate(T0);
        set(cancelled, 50f);
        assertThat(cancelled.evaluate(T0.plusSeconds(10))).isFalse();
        set(cancelled, 120f);
        cancelled.evaluate(T0.plusSeconds(20)); // a new condition starts a new delay
        assertThat(cancelled.evaluate(T0.plusSeconds(40))).isFalse();
        assertThat(cancelled.evaluate(T0.plusSeconds(50))).isTrue();
    }

    @Test
    @Requirement("REQ-AE-007")
    void aDisabledLimitNeverFiresAndDisablingItReturnsToNormal() throws Exception {
        PointObject o = point(new LocalObject.OutOfRange(100f, 10f, 5f, false, true, 0));
        set(o, 500f);
        assertThat(o.evaluate(T0)).as("high limit disabled").isFalse();
        set(o, 5f);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.LOW_LIMIT);
        assertThat(o.writeEventProperty(PropertyIdentifier.LIMIT_ENABLE, new BACnetValue.BitString(false, false),
                T0)).as("both limits off: back to normal").isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThat(o.read(PropertyIdentifier.LIMIT_ENABLE)).isEqualTo(new BACnetValue.BitString(false, false));
    }

    @Test
    @Requirement("REQ-AE-007")
    void eventDetectionEnableFalseStopsTheAlgorithmAndClearsTheState() throws Exception {
        PointObject o = point(range(0));
        set(o, 120f);
        o.evaluate(T0);
        assertThat(o.writeEventProperty(PropertyIdentifier.EVENT_DETECTION_ENABLE, new BACnetValue.Bool(false), T0))
                .isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThat(o.evaluate(T0)).as("detection is off").isFalse();
        assertThat(o.read(PropertyIdentifier.EVENT_DETECTION_ENABLE)).isEqualTo(new BACnetValue.Bool(false));
        o.writeEventProperty(PropertyIdentifier.EVENT_DETECTION_ENABLE, new BACnetValue.Bool(true), T0);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.HIGH_LIMIT);
    }

    @Test
    @Requirement("REQ-AE-007")
    void aStateTheApplicationSetIsNotTheAlgorithmsToChange() {
        PointObject o = point(range(0));
        o.setEventState(EventState.FAULT, T0);
        set(o, 500f);
        assertThat(o.evaluate(T0)).isFalse();
        assertThat(o.eventState()).isEqualTo(EventState.FAULT);
        o.setEventState(EventState.NORMAL, T0);
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.HIGH_LIMIT);
    }

    @Test
    @Requirement("REQ-AE-007")
    void writesAreCheckedForTypeAndRange() {
        PointObject o = point(range(0));
        assertThatThrownBy(() -> o.writeEventProperty(PropertyIdentifier.HIGH_LIMIT, new BACnetValue.Unsigned(5), T0))
                .isInstanceOf(PropertyException.class).extracting(e -> ((PropertyException) e).error().errorCode())
                .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
        for (Object[] bad : new Object[][] {
                {PropertyIdentifier.HIGH_LIMIT, new BACnetValue.Real(5f)},          // below Low_Limit
                {PropertyIdentifier.LOW_LIMIT, new BACnetValue.Real(101f)},         // above High_Limit
                {PropertyIdentifier.DEADBAND, new BACnetValue.Real(-1f)},
                {PropertyIdentifier.DEADBAND, new BACnetValue.Real(Float.NaN)},
                {PropertyIdentifier.TIME_DELAY, new BACnetValue.Unsigned(86_401)},
                {PropertyIdentifier.LIMIT_ENABLE, new BACnetValue.BitString(true)}}) {
            assertThatThrownBy(() -> o.writeEventProperty((PropertyIdentifier) bad[0], (BACnetValue) bad[1], T0))
                    .isInstanceOf(PropertyException.class)
                    .extracting(e -> ((PropertyException) e).error().errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
        }
        assertThat(o.read(PropertyIdentifier.HIGH_LIMIT)).isEqualTo(new BACnetValue.Real(100f));
    }

    @Test
    void theBuilderRejectsWhatTheAlgorithmCannotRun() {
        assertThatThrownBy(() -> new LocalObject.OutOfRange(1f, 2f, 0f, true, true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalObject.OutOfRange(2f, 1f, -1f, true, true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalObject.OutOfRange(2f, 1f, 0f, true, true, 86_401))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalObject.OutOfRange(Float.POSITIVE_INFINITY, 1f, 0f, true, true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.binaryValue(1, "b").outOfRange(range(0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogValue(1, "a").outOfRange(range(0)).build())
                .as("no event reporting").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @Requirement({"REQ-AE-007", "REQ-OBJ-EVT"})
    void theLimitPropertiesAreListedAndRead() {
        PointObject o = point(range(7));
        assertThat(o.properties()).contains(PropertyIdentifier.HIGH_LIMIT, PropertyIdentifier.LOW_LIMIT,
                PropertyIdentifier.DEADBAND, PropertyIdentifier.LIMIT_ENABLE, PropertyIdentifier.TIME_DELAY,
                PropertyIdentifier.EVENT_DETECTION_ENABLE);
        assertThat(o.read(PropertyIdentifier.LOW_LIMIT)).isEqualTo(new BACnetValue.Real(10f));
        assertThat(o.read(PropertyIdentifier.DEADBAND)).isEqualTo(new BACnetValue.Real(5f));
        assertThat(o.read(PropertyIdentifier.LIMIT_ENABLE)).isEqualTo(new BACnetValue.BitString(true, true));
        assertThat(o.read(PropertyIdentifier.TIME_DELAY)).isEqualTo(new BACnetValue.Unsigned(7));
        assertThat(new PointObject(LocalObject.analogValue(31, "plain").build()).properties())
                .doesNotContain(PropertyIdentifier.HIGH_LIMIT);
    }

    // ---- through the wire -------------------------------------------------------------------------------------

    private static void limited(com.monindo.protocol.bacnet.server.BACnetServer s) {
        s.addObject(LocalObject.analogValue(30, "Supply temperature").writable().presentValue(50f)
                .eventReporting(LocalObject.EventReporting.alarm(5, EventType.OUT_OF_RANGE, 100))
                .outOfRange(range(0)).build());
    }

    @Test
    @Requirement({"REQ-AE-007", "REQ-AE-006", "SEC-SRV-001"})
    void aWriteMovesTheStateAndShowsInTheSummaries() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> b.writePolicy(WritePolicy.allowAll()),
                ServerOutOfRangeTest::limited)) {
            PropertyReference pv = PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30, pv, new BACnetValue.Real(150f)));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.EVENT_STATE))))
                    .isEqualTo(new BACnetValue.Enumerated(EventState.HIGH_LIMIT.value()));
            EventInformation info = await(p.client.getEventInformation(ServerLoopbackTest.DEVICE, null));
            assertThat(info.summaries()).singleElement().satisfies(s -> {
                assertThat(s.object()).isEqualTo(AV30);
                assertThat(s.eventState()).isEqualTo(EventState.HIGH_LIMIT);
            });
            // The limits are properties the network can write.
            await(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.HIGH_LIMIT), new BACnetValue.Real(200f)));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.EVENT_STATE))))
                    .as("150 is back below the new limit by more than the deadband")
                    .isEqualTo(new BACnetValue.Enumerated(EventState.NORMAL.value()));
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.LOW_LIMIT), new BACnetValue.Real(500f))).errorCode())
                    .isEqualTo(ErrorCode.VALUE_OUT_OF_RANGE);
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.TIME_DELAY), new BACnetValue.Real(1f))).errorCode())
                    .isEqualTo(ErrorCode.INVALID_DATA_TYPE);
        }
    }

    @Test
    @Requirement({"REQ-AE-007", "SEC-SRV-001"})
    void theLimitsAreNotWritableUnderTheDefaultPolicy() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, ServerOutOfRangeTest::limited)) {
            BACnetValue before = await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.HIGH_LIMIT)));
            for (PropertyIdentifier id : List.of(PropertyIdentifier.HIGH_LIMIT, PropertyIdentifier.LOW_LIMIT,
                    PropertyIdentifier.DEADBAND)) {
                assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30,
                        PropertyReference.of(id), new BACnetValue.Real(1000f))).errorClass())
                        .isEqualTo(ErrorClass.SECURITY);
            }
            assertThat(errorOf(p.client.writeProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.EVENT_DETECTION_ENABLE), new BACnetValue.Bool(false)))
                    .errorClass()).isEqualTo(ErrorClass.SECURITY);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.HIGH_LIMIT)))).isEqualTo(before);
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, AV30,
                    PropertyReference.of(PropertyIdentifier.EVENT_DETECTION_ENABLE))))
                    .isEqualTo(new BACnetValue.Bool(true));
        }
    }

    @Test
    @Requirement({"REQ-AE-007", "REQ-AE-006"})
    void theApplicationsUpdatesAndTheTickDriveTheDelay() throws Exception {
        try (LoopbackPair p = LoopbackPair.start(b -> { }, s -> s.addObject(
                LocalObject.analogInput(30, "Sensor").presentValue(50f).covIncrement(0.5f)
                        .eventReporting(LocalObject.EventReporting.alarm(5, EventType.OUT_OF_RANGE, 100))
                        .outOfRange(range(20)).build()))) {
            ObjectIdentifier ai = ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 30);
            DefaultBACnetServer server = (DefaultBACnetServer) p.server;
            p.server.updatePresentValue(ai, new BACnetValue.Real(120f));
            LocalDateTime now = LocalDateTime.now();
            server.database().tick(now.plusSeconds(10));
            assertThat(p.server.presentValue(ai)).isEqualTo(new BACnetValue.Real(120f));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, ai,
                    PropertyReference.of(PropertyIdentifier.EVENT_STATE))))
                    .as("still inside the delay").isEqualTo(new BACnetValue.Enumerated(0));
            server.database().tick(now.plusSeconds(25));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, ai,
                    PropertyReference.of(PropertyIdentifier.EVENT_STATE))))
                    .isEqualTo(new BACnetValue.Enumerated(EventState.HIGH_LIMIT.value()));
            assertThat(await(p.client.readProperty(ServerLoopbackTest.DEVICE, ai,
                    PropertyReference.of(PropertyIdentifier.STATUS_FLAGS))))
                    .isEqualTo(new BACnetValue.BitString(true, false, false, false));
        }
    }
}
