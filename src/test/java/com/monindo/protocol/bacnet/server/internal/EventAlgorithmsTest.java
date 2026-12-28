package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.PropertyStates;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The event and fault algorithms of points, without a network. */
class EventAlgorithmsTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 25, 10, 0);
    private static final LocalObject.EventReporting STATE =
            LocalObject.EventReporting.alarm(1, EventType.CHANGE_OF_STATE, 100);
    private static final LocalObject.EventReporting COMMAND =
            LocalObject.EventReporting.alarm(1, EventType.COMMAND_FAILURE, 100);

    private static PointObject point(LocalObject.Builder b) {
        PointObject o = new PointObject(b.build());
        return o;
    }

    private static BACnetValue state(long n) {
        return new BACnetValue.Unsigned(n);
    }

    @Test
    @Requirement("REQ-AE-010")
    void theReturnToNormalHasItsOwnDelay() {
        PointObject o = point(LocalObject.analogValue(1, "t").presentValue(50f).writable()
                .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 1))
                .outOfRange(new LocalObject.OutOfRange(80f, 20f, 0f, true, true, 10)).timeDelayNormal(3));
        assertThat(o.properties()).contains(PropertyIdentifier.TIME_DELAY_NORMAL);
        o.setPresentValue(new BACnetValue.Real(90f));
        assertThat(o.evaluate(T0)).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(9))).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(10))).isTrue();
        o.setPresentValue(new BACnetValue.Real(50f));
        assertThat(o.evaluate(T0.plusSeconds(20))).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(22))).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(23))).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
    }

    @Test
    @Requirement("REQ-AE-010")
    void withoutTimeDelayNormalTheTimeDelayAppliesToBothDirections() {
        PointObject o = point(LocalObject.binaryInput(1, "b").eventReporting(STATE)
                .changeOfState(new LocalObject.ChangeOfState(List.of(1), List.of(), 5)));
        assertThat(o.properties()).doesNotContain(PropertyIdentifier.TIME_DELAY_NORMAL);
        o.setPresentValue(new BACnetValue.Enumerated(1));
        o.evaluate(T0);
        assertThat(o.evaluate(T0.plusSeconds(5))).isTrue();
        o.setPresentValue(new BACnetValue.Enumerated(0));
        o.evaluate(T0.plusSeconds(10));
        assertThat(o.evaluate(T0.plusSeconds(14))).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(15))).isTrue();
    }

    @Test
    void aBinaryPointAlarmsOnItsAlarmValue() throws Exception {
        PointObject o = point(LocalObject.binaryInput(1, "b").eventReporting(STATE)
                .changeOfState(new LocalObject.ChangeOfState(List.of(1), List.of(), 0)));
        assertThat(o.evaluate(T0)).isFalse();
        o.setPresentValue(new BACnetValue.Enumerated(1));
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.OFFNORMAL);
        EventTransition t = o.events().take().getFirst();
        assertThat(t.eventType()).isEqualTo(EventType.CHANGE_OF_STATE);
        var values = ((NotificationParameters.OfChangeOfState) t.values()).value();
        assertThat(values.newState()).isEqualTo(new PropertyStates.OfBinaryValue(1));
        assertThat(values.statusFlags().inAlarm()).isTrue();
        // The alarm value is writable: the state follows.
        assertThat(o.writeEventProperty(PropertyIdentifier.ALARM_VALUE, new BACnetValue.Enumerated(0), T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThatThrownBy(() -> o.writeEventProperty(PropertyIdentifier.ALARM_VALUE, new BACnetValue.Enumerated(2),
                T0)).isInstanceOf(PropertyException.class);
    }

    @Test
    @Requirement("REQ-AE-008")
    void aFaultValueOfAMultiStatePointIsAFault() throws Exception {
        PointObject o = point(LocalObject.multiStateInput(1, "m", 4).eventReporting(STATE)
                .changeOfState(new LocalObject.ChangeOfState(List.of(2, 3), List.of(4), 0)));
        o.setPresentValue(state(3));
        assertThat(o.evaluate(T0)).isTrue();
        o.setPresentValue(state(2));
        assertThat(o.evaluate(T0)).as("another alarm value: the same alarm").isFalse();
        o.events().take();
        o.setPresentValue(state(4));
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.eventState()).isEqualTo(EventState.FAULT);
        assertThat(o.read(PropertyIdentifier.RELIABILITY))
                .isEqualTo(new BACnetValue.Enumerated(EventAlgorithms.MULTI_STATE_FAULT));
        assertThat(o.statusFlags().get(1)).as("fault").isTrue();
        o.setPresentValue(state(2));
        assertThat(o.evaluate(T0)).isTrue();
        assertThat(o.events().take()).extracting(EventTransition::to).as("through normal")
                .containsExactly(EventState.FAULT, EventState.NORMAL, EventState.OFFNORMAL);

        BACnetValue both = new BACnetValue.ValueList(List.of(state(1), state(4)));
        assertThatThrownBy(() -> o.writeEventProperty(PropertyIdentifier.ALARM_VALUES, both, T0))
                .as("a state is an alarm or a fault").isInstanceOf(PropertyException.class);
        o.writeEventProperty(PropertyIdentifier.ALARM_VALUES, new BACnetValue.ValueList(List.of(state(1))), T0);
        assertThat(o.eventState()).isEqualTo(EventState.NORMAL);
        assertThat(((PointObject) o.copy()).read(PropertyIdentifier.ALARM_VALUES))
                .isEqualTo(new BACnetValue.ValueList(List.of(state(1))));
    }

    @Test
    void anOutputAlarmsWhenTheFeedbackDiffers() {
        PointObject o = point(LocalObject.binaryOutput(1, "fan").eventReporting(COMMAND).commandFailure(5));
        o.command(new BACnetValue.Enumerated(1), 8);
        assertThat(o.evaluate(T0)).isFalse();
        assertThat(o.evaluate(T0.plusSeconds(60))).as("no feedback yet").isFalse();
        assertThat(o.read(PropertyIdentifier.FEEDBACK_VALUE)).isEqualTo(new BACnetValue.Enumerated(1));
        o.feedback(new BACnetValue.Enumerated(0));
        o.evaluate(T0.plusSeconds(60));
        assertThat(o.evaluate(T0.plusSeconds(65))).isTrue();
        EventTransition t = o.events().take().getFirst();
        assertThat(t.to()).isEqualTo(EventState.OFFNORMAL);
        var values = ((NotificationParameters.OfCommandFailure) t.values()).value();
        assertThat(values.commandValue()).isEqualTo(new BACnetValue.Enumerated(1));
        assertThat(values.feedbackValue()).isEqualTo(new BACnetValue.Enumerated(0));
        assertThat(NotificationParameters.TYPE.encode(t.values())).isNotNull();
        assertThat(o.isEventWritable(PropertyIdentifier.FEEDBACK_VALUE)).isFalse();
        assertThatThrownBy(() -> o.feedback(new BACnetValue.Real(1f))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> point(LocalObject.binaryInput(1, "b").eventReporting(STATE)).feedback(state(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theBuilderRefusesWhatDoesNotFit() {
        var one = new LocalObject.ChangeOfState(List.of(1), List.of(), 0);
        List<Runnable> wrong = List.of(
                () -> LocalObject.analogInput(1, "a").changeOfState(one),
                () -> LocalObject.binaryOutput(1, "a").changeOfState(one),
                () -> LocalObject.binaryInput(1, "a").commandFailure(1),
                () -> LocalObject.binaryOutput(1, "a").commandFailure(-1),
                () -> LocalObject.binaryInput(1, "a").changeOfState(one).build(),
                () -> LocalObject.binaryInput(1, "a").eventReporting(STATE).timeDelayNormal(1).build(),
                () -> LocalObject.binaryInput(1, "a").eventReporting(STATE)
                        .changeOfState(new LocalObject.ChangeOfState(List.of(0, 1), List.of(), 0)).build(),
                () -> LocalObject.multiStateInput(1, "a", 3).eventReporting(STATE)
                        .changeOfState(new LocalObject.ChangeOfState(List.of(4), List.of(), 0)).build(),
                () -> new LocalObject.ChangeOfState(List.of(1), List.of(1), 0));
        for (Runnable r : wrong) {
            assertThatThrownBy(r::run).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
