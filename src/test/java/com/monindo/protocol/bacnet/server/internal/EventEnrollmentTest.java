package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.kb.Requirement;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.BufferReadyParameter;
import com.monindo.protocol.bacnet.type.ChangeOfBitstringParameter;
import com.monindo.protocol.bacnet.type.ChangeOfCharacterStringParameter;
import com.monindo.protocol.bacnet.type.ChangeOfStateParameter;
import com.monindo.protocol.bacnet.type.ChangeOfStatusFlagsParameter;
import com.monindo.protocol.bacnet.type.ChangeOfValueParameter;
import com.monindo.protocol.bacnet.type.CommandFailureParameter;
import com.monindo.protocol.bacnet.type.CovCriteria;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.EventParameter;
import com.monindo.protocol.bacnet.type.FaultCharacterStringParameter;
import com.monindo.protocol.bacnet.type.FaultNormalValue;
import com.monindo.protocol.bacnet.type.FaultOutOfRangeParameter;
import com.monindo.protocol.bacnet.type.FaultParameter;
import com.monindo.protocol.bacnet.type.FaultStateParameter;
import com.monindo.protocol.bacnet.type.FaultStatusFlagsParameter;
import com.monindo.protocol.bacnet.type.FloatingLimitParameter;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.OutOfRangeParameter;
import com.monindo.protocol.bacnet.type.PropertyStates;
import com.monindo.protocol.bacnet.type.StatusFlags;
import com.monindo.protocol.bacnet.type.UnsignedRangeParameter;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The Event Enrollment object with each of its event and fault algorithms, without a network. */
class EventEnrollmentTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 25, 10, 0);
    private static final ObjectIdentifier DEVICE = ObjectIdentifier.of(ObjectType.DEVICE, 1);
    private static final PropertyIdentifier PV = PropertyIdentifier.PRESENT_VALUE;

    private final Map<ObjectIdentifier, ServedObject> objects = new HashMap<>();

    private <T extends ServedObject> T put(T o) {
        objects.put(o.identifier(), o);
        return o;
    }

    private ServedObject find(ObjectIdentifier id) throws PropertyException {
        ServedObject o = objects.get(id);
        if (o == null) {
            throw PropertyException.unknownProperty();
        }
        return o;
    }

    private static LocalObject.Builder builder(ServedObject watched, PropertyIdentifier p, EventParameter e) {
        return LocalObject.eventEnrollment(1, "enrollment")
                .eventReporting(LocalObject.EventReporting.alarm(1, EventType.OUT_OF_RANGE, 100))
                .monitors(watched.identifier(), p).eventParameters(e);
    }

    private EventEnrollmentObject enroll(LocalObject.Builder b) {
        return new EventEnrollmentObject(b.build(), DEVICE, this::find, n -> null);
    }

    private EventEnrollmentObject enroll(ServedObject watched, PropertyIdentifier p, EventParameter e) {
        return enroll(builder(watched, p, e));
    }

    private static DeviceObjectPropertyReference ref(ServedObject o, PropertyIdentifier p) {
        return new DeviceObjectPropertyReference(o.identifier(), p, Optional.empty(), Optional.empty());
    }

    private static PointObject analog(int instance, float v) {
        return new PointObject(LocalObject.analogValue(instance, "av" + instance).presentValue(v).writable().build());
    }

    private static void set(PointObject o, float v) {
        o.setPresentValue(new BACnetValue.Real(v));
    }

    private static ProprietaryObject holding(BACnetValue v) {
        return new ProprietaryObject(LocalObject.proprietary(ObjectType.of(200), 1, "p").property(PropertyIdentifier.of(600), v)
                .build());
    }

    private static NotificationParameters only(EventEnrollmentObject e) {
        List<EventTransition> all = e.events().take();
        assertThat(all).hasSize(1);
        assertThat(NotificationParameters.TYPE.encode(all.getFirst().values())).isNotNull();
        return all.getFirst().values();
    }

    private static EventParameter range(float low, float high, float deadband, long delay) {
        return new EventParameter.OfOutOfRange(new OutOfRangeParameter(delay, low, high, deadband));
    }

    @Test
    @Requirement("REQ-OBJ-EE-001")
    void outOfRangeHasItsOwnStateAndDelays() {
        PointObject av = put(analog(1, 50f));
        EventEnrollmentObject e = enroll(builder(av, PV, range(20f, 80f, 5f, 10)).timeDelayNormal(2));
        assertThat(e.read(PropertyIdentifier.EVENT_TYPE))
                .isEqualTo(new BACnetValue.Enumerated(EventType.OUT_OF_RANGE.value()));
        set(av, 81f);
        assertThat(e.evaluate(T0)).isFalse();
        assertThat(e.evaluate(T0.plusSeconds(10))).isTrue();
        assertThat(e.events().state()).isEqualTo(EventState.HIGH_LIMIT);
        assertThat(av.events()).as("the point has no event state").isNull();
        var values = ((NotificationParameters.OfOutOfRange) only(e)).value();
        assertThat(values.exceedingValue()).isEqualTo(81f);
        assertThat(values.exceededLimit()).isEqualTo(80f);
        set(av, 76f);
        e.evaluate(T0.plusSeconds(20));
        assertThat(e.evaluate(T0.plusSeconds(40))).as("in the deadband").isFalse();
        set(av, 75f);
        e.evaluate(T0.plusSeconds(41));
        assertThat(e.evaluate(T0.plusSeconds(49))).as("still at the end of the deadband").isFalse();
        set(av, 74f);
        e.evaluate(T0.plusSeconds(50));
        assertThat(e.evaluate(T0.plusSeconds(52))).isTrue();
        assertThat(e.events().state()).isEqualTo(EventState.NORMAL);
    }

    @Test
    void floatingLimitFollowsItsSetpoint() {
        PointObject av = put(analog(1, 50f));
        PointObject setpoint = put(analog(2, 50f));
        EventEnrollmentObject e = enroll(av, PV, new EventParameter.OfFloatingLimit(
                new FloatingLimitParameter(0, ref(setpoint, PV), 5f, 10f, 1f)));
        assertThat(e.evaluate(T0)).isFalse();
        assertThat(e.watches(setpoint.identifier())).isTrue();
        set(setpoint, 60f);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(e.events().state()).isEqualTo(EventState.LOW_LIMIT);
        var values = ((NotificationParameters.OfFloatingLimit) only(e)).value();
        assertThat(values.setpointValue()).isEqualTo(60f);
        assertThat(values.errorLimit()).isEqualTo(5f);
        set(setpoint, 39f);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(e.events().state()).isEqualTo(EventState.HIGH_LIMIT);
    }

    @Test
    void unsignedRangeAndChangeOfStateWatchAMultiStatePoint() {
        PointObject m = put(new PointObject(LocalObject.multiStateInput(1, "m", 5).build()));
        EventEnrollmentObject range = enroll(m, PV,
                new EventParameter.OfUnsignedRange(new UnsignedRangeParameter(0, 1, 3)));
        EventEnrollmentObject state = enroll(m, PV, new EventParameter.OfChangeOfState(
                new ChangeOfStateParameter(0, List.of(new PropertyStates.OfUnsignedValue(4)))));
        m.setPresentValue(new BACnetValue.Unsigned(4));
        assertThat(range.evaluate(T0)).isTrue();
        assertThat(range.events().state()).isEqualTo(EventState.HIGH_LIMIT);
        assertThat(((NotificationParameters.OfUnsignedRange) only(range)).value().exceededLimit()).isEqualTo(3);
        assertThat(state.evaluate(T0)).isTrue();
        assertThat(((NotificationParameters.OfChangeOfState) only(state)).value().newState())
                .isEqualTo(new PropertyStates.OfUnsignedValue(4));
        m.setPresentValue(new BACnetValue.Unsigned(1));
        assertThat(range.evaluate(T0)).isTrue();
        assertThat(state.evaluate(T0)).isTrue();
        assertThat(state.events().state()).isEqualTo(EventState.NORMAL);
    }

    @Test
    void changeOfStateReadsEachKindOfState() throws Exception {
        assertThat(EnrollmentAlgorithm.stateLike(new PropertyStates.OfBooleanValue(false), new BACnetValue.Bool(true)))
                .isEqualTo(new PropertyStates.OfBooleanValue(true));
        assertThat(EnrollmentAlgorithm.stateLike(new PropertyStates.OfUnits(1), new BACnetValue.Enumerated(300)))
                .isEqualTo(new PropertyStates.OfUnits(300));
        for (long n : new long[] {-129, -128, -1, 0, 127, 128, 40_000}) {
            assertThat(EnrollmentAlgorithm.stateLike(new PropertyStates.OfIntegerValue(0), new BACnetValue.Signed((int) n)))
                    .isEqualTo(new PropertyStates.OfIntegerValue(n));
        }
        assertThatThrownBy(() -> EnrollmentAlgorithm.stateLike(new PropertyStates.OfUnsignedValue(1),
                new BACnetValue.Enumerated(1))).isInstanceOf(PropertyException.class);
    }

    @Test
    void commandFailureComparesTwoProperties() {
        PointObject out = put(new PointObject(LocalObject.binaryOutput(1, "bo").build()));
        PointObject in = put(new PointObject(LocalObject.binaryInput(1, "bi").build()));
        EventEnrollmentObject e = enroll(out, PV, new EventParameter.OfCommandFailure(
                new CommandFailureParameter(0, ref(in, PV))));
        assertThat(e.evaluate(T0)).isFalse();
        out.command(new BACnetValue.Enumerated(1), 8);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(((NotificationParameters.OfCommandFailure) only(e)).value().feedbackValue())
                .isEqualTo(new BACnetValue.Enumerated(0));
    }

    @Test
    @Requirement("REQ-AE-009")
    void changeOfValueReportsNormalToNormal() {
        PointObject av = put(analog(1, 50f));
        EventEnrollmentObject e = enroll(av, PV, new EventParameter.OfChangeOfValue(
                new ChangeOfValueParameter(0, new CovCriteria.OfReferencedPropertyIncrement(2f))));
        assertThat(e.evaluate(T0)).isFalse();
        set(av, 51f);
        assertThat(e.evaluate(T0)).isFalse();
        EventEnrollmentObject copy = (EventEnrollmentObject) e.copy();
        set(av, 52f);
        assertThat(copy.evaluate(T0)).as("a copy compares with the same value").isTrue();
        assertThat(e.evaluate(T0)).isTrue();
        EventTransition t = e.events().take().getFirst();
        assertThat(t.from()).isEqualTo(EventState.NORMAL);
        assertThat(t.to()).isEqualTo(EventState.NORMAL);
        assertThat(e.evaluate(T0)).as("reported once").isFalse();
    }

    @Test
    void changeOfValueAndChangeOfBitstringUseTheirMask() throws Exception {
        PropertyIdentifier flags = PropertyIdentifier.STATUS_FLAGS;
        PointObject av = put(analog(1, 50f));
        BACnetValue.BitString overridden = new BACnetValue.BitString(false, false, true, false);
        EventEnrollmentObject cov = enroll(av, flags, new EventParameter.OfChangeOfValue(
                new ChangeOfValueParameter(0, new CovCriteria.OfBitmask(overridden))));
        EventEnrollmentObject bits = enroll(av, flags, new EventParameter.OfChangeOfBitstring(
                new ChangeOfBitstringParameter(0, overridden, List.of(overridden))));
        cov.evaluate(T0);
        av.setOutOfService(true);
        assertThat(cov.evaluate(T0)).as("the mask hides this bit").isFalse();
        assertThat(bits.evaluate(T0)).isFalse();
        av.setOverridden(true);
        assertThat(cov.evaluate(T0)).isTrue();
        only(cov);
        assertThat(bits.evaluate(T0)).isTrue();
        assertThat(bits.events().state()).isEqualTo(EventState.OFFNORMAL);
        only(bits);
    }

    @Test
    void aStringThatContainsAnAlarmTextIsAnAlarm() {
        ProprietaryObject p = put(holding(BACnetValue.CharacterString.of("pump: leak found")));
        EventEnrollmentObject e = enroll(p, PropertyIdentifier.of(600), new EventParameter.OfChangeOfCharacterstring(
                new ChangeOfCharacterStringParameter(0, List.of(BACnetValue.CharacterString.of(""),
                        BACnetValue.CharacterString.of("leak")))));
        assertThat(e.evaluate(T0)).isTrue();
        var values = ((NotificationParameters.OfChangeOfCharacterstring) only(e)).value();
        assertThat(values.alarmValue()).isEqualTo(BACnetValue.CharacterString.of("leak"));
    }

    @Test
    @Requirement("REQ-AE-009")
    void changeOfStatusFlagsReportsEachNewSetOfFlags() {
        PointObject av = put(analog(1, 50f));
        EventEnrollmentObject e = enroll(av, PropertyIdentifier.STATUS_FLAGS, new EventParameter.OfChangeOfStatusFlags(
                new ChangeOfStatusFlagsParameter(0, new StatusFlags(false, false, true, true))));
        av.setOverridden(true);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(((NotificationParameters.OfChangeOfStatusFlags) only(e)).value().presentValue())
                .contains(new BACnetValue.Real(50f));
        av.setOutOfService(true);
        assertThat(e.evaluate(T0)).as("offnormal to offnormal").isTrue();
        EventTransition t = e.events().take().getFirst();
        assertThat(t.from()).isEqualTo(EventState.OFFNORMAL);
        assertThat(t.to()).isEqualTo(EventState.OFFNORMAL);
        assertThat(e.evaluate(T0)).isFalse();
    }

    @Test
    @Requirement("REQ-AE-009")
    void bufferReadyCountsTheRecordsOfATrendLog() {
        TrendLogObject log = put(new TrendLogObject(LocalObject.trendLog(1, "log").build()));
        EventEnrollmentObject e = enroll(log, PropertyIdentifier.LOG_BUFFER,
                new EventParameter.OfBufferReady(new BufferReadyParameter(3, 0)));
        long start = log.totalRecordCount();
        while (log.totalRecordCount() < 3) {
            assertThat(e.evaluate(T0)).isFalse();
            log.add(T0, new BACnetValue.Real(1f), null);
        }
        assertThat(e.evaluate(T0)).isTrue();
        var values = ((NotificationParameters.OfBufferReady) only(e)).value();
        assertThat(start).isLessThan(3);
        assertThat(values.previousNotification()).isZero();
        assertThat(values.currentNotification()).isEqualTo(3);
        assertThat(e.read(PropertyIdentifier.EVENT_PARAMETERS)).isEqualTo(EventParameter.TYPE.encode(
                new EventParameter.OfBufferReady(new BufferReadyParameter(3, 3))));
        assertThat(e.takeParametersChanged()).isTrue();
        assertThat(e.takeParametersChanged()).isFalse();
        assertThat(e.evaluate(T0)).isFalse();
    }

    @Test
    @Requirement("REQ-AE-009")
    void bufferReadyCountsTheRecordsOfATrendLogMultiple() {
        TrendLogObject log = put(new TrendLogObject(LocalObject.trendLogMultiple(1, "log")
                .logMember(ObjectIdentifier.of(ObjectType.ANALOG_VALUE, 1), PV).build()));
        long before = log.totalRecordCount();
        EventEnrollmentObject e = enroll(log, PropertyIdentifier.LOG_BUFFER,
                new EventParameter.OfBufferReady(new BufferReadyParameter(2, before)));
        assertThat(e.evaluate(T0)).isFalse();
        log.addMembers(T0, List.of(new BACnetValue.Real(1f)));
        assertThat(e.evaluate(T0)).isFalse();
        log.addMembers(T0, List.of(new BACnetValue.Real(2f)));
        assertThat(e.evaluate(T0)).isTrue();
        var values = ((NotificationParameters.OfBufferReady) only(e)).value();
        assertThat(values.currentNotification()).isEqualTo(before + 2);
    }

    @Test
    @Requirement("REQ-AE-008")
    void aFaultOfTheMonitoredObjectIsAFaultOfTheEnrollment() {
        PointObject av = put(analog(1, 90f));
        EventEnrollmentObject e = enroll(av, PV, range(20f, 80f, 0f, 0));
        av.setReliability(7);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(e.events().state()).isEqualTo(EventState.FAULT);
        assertThat(e.read(PropertyIdentifier.RELIABILITY))
                .isEqualTo(new BACnetValue.Enumerated(EventAlgorithms.MONITORED_OBJECT_FAULT));
        var values = ((NotificationParameters.OfChangeOfReliability) only(e)).value();
        assertThat(values.propertyValues()).extracting(v -> v.reference().property()).containsExactly(
                PropertyIdentifier.OBJECT_PROPERTY_REFERENCE, PV, PropertyIdentifier.RELIABILITY,
                PropertyIdentifier.STATUS_FLAGS);
        av.setReliability(0);
        assertThat(e.evaluate(T0)).isTrue();
        assertThat(e.events().take()).extracting(EventTransition::to)
                .containsExactly(EventState.NORMAL, EventState.HIGH_LIMIT);
    }

    @Test
    void whatCannotBeReadIsAConfigurationError() {
        PointObject av = put(analog(1, 50f));
        PointObject bi = put(new PointObject(LocalObject.binaryInput(1, "bi").build()));
        PointObject missing = analog(9, 0f);
        for (EventEnrollmentObject e : List.of(enroll(bi, PV, range(1f, 2f, 0f, 0)),
                enroll(missing, PV, range(1f, 2f, 0f, 0)),
                enroll(av, PropertyIdentifier.FEEDBACK_VALUE, range(1f, 2f, 0f, 0)),
                enroll(av, PropertyIdentifier.LOG_BUFFER,
                        new EventParameter.OfBufferReady(new BufferReadyParameter(1, 0))))) {
            assertThat(e.evaluate(T0)).isTrue();
            assertThat(e.events().state()).isEqualTo(EventState.FAULT);
            assertThat(e.read(PropertyIdentifier.RELIABILITY))
                    .isEqualTo(new BACnetValue.Enumerated(EventAlgorithms.CONFIGURATION_ERROR));
            only(e);
        }
    }

    @Test
    void eachFaultAlgorithmFindsItsFault() {
        PointObject av = put(analog(1, 50f));
        PointObject m = put(new PointObject(LocalObject.multiStateInput(1, "m", 5).build()));
        PointObject other = put(analog(2, 0f));
        ProprietaryObject text = put(holding(BACnetValue.CharacterString.of("sensor broken")));
        EventParameter wide = range(-1000f, 1000f, 0f, 0);

        EventEnrollmentObject limits = enroll(builder(av, PV, wide).faultParameters(
                new FaultParameter.OfFaultOutOfRange(new FaultOutOfRangeParameter(new FaultNormalValue.OfReal(0f),
                        new FaultNormalValue.OfReal(100f)))));
        assertThat(limits.reliabilityValue()).isZero();
        set(av, 101f);
        assertThat(limits.reliabilityValue()).isEqualTo(EventAlgorithms.OVER_RANGE);
        set(av, -1f);
        assertThat(limits.reliabilityValue()).isEqualTo(EventAlgorithms.UNDER_RANGE);
        assertThat(limits.read(PropertyIdentifier.FAULT_TYPE)).isEqualTo(new BACnetValue.Enumerated(6));

        EventEnrollmentObject state = enroll(builder(m, PV,
                new EventParameter.OfUnsignedRange(new UnsignedRangeParameter(0, 0, 9))).faultParameters(
                new FaultParameter.OfFaultState(new FaultStateParameter(
                        List.of(new PropertyStates.OfUnsignedValue(5))))));
        assertThat(state.reliabilityValue()).isZero();
        m.setPresentValue(new BACnetValue.Unsigned(5));
        assertThat(state.reliabilityValue()).isEqualTo(EventAlgorithms.MULTI_STATE_FAULT);

        EventEnrollmentObject member = enroll(builder(av, PV, wide).faultParameters(
                new FaultParameter.OfFaultStatusFlags(new FaultStatusFlagsParameter(
                        ref(other, PropertyIdentifier.STATUS_FLAGS)))));
        assertThat(member.reliabilityValue()).isZero();
        assertThat(member.watches(other.identifier())).isTrue();
        other.setReliability(1);
        assertThat(member.reliabilityValue()).isEqualTo(EventAlgorithms.MEMBER_FAULT);

        EventEnrollmentObject string = enroll(builder(text, PropertyIdentifier.of(600),
                new EventParameter.OfChangeOfCharacterstring(new ChangeOfCharacterStringParameter(0, List.of())))
                .faultParameters(new FaultParameter.OfFaultCharacterstring(new FaultCharacterStringParameter(
                        List.of(BACnetValue.CharacterString.of("broken"))))));
        assertThat(string.reliabilityValue()).isEqualTo(EventAlgorithms.MULTI_STATE_FAULT);
    }

    @Test
    void aWriteChangesTheAlgorithmOrIsRefused() throws Exception {
        PointObject av = put(analog(1, 50f));
        EventEnrollmentObject e = enroll(av, PV, range(20f, 80f, 0f, 0));
        PropertyReference parameters = PropertyReference.of(PropertyIdentifier.EVENT_PARAMETERS);
        e.write(parameters, EventParameter.TYPE.encode(range(20f, 40f, 0f, 0)), T0);
        assertThat(e.events().state()).isEqualTo(EventState.HIGH_LIMIT);

        for (EventParameter wrong : List.of(range(5f, 1f, 0f, 0), new EventParameter.OfNone(),
                new EventParameter.OfChangeOfState(new ChangeOfStateParameter(0, List.of())),
                new EventParameter.OfFloatingLimit(new FloatingLimitParameter(0, new DeviceObjectPropertyReference(
                        av.identifier(), PV, Optional.empty(), Optional.of(ObjectIdentifier.of(ObjectType.DEVICE, 2))), 1f, 1f, 0f)))) {
            assertThatThrownBy(() -> e.write(parameters, EventParameter.TYPE.encode(wrong), T0))
                    .as(wrong.toString()).isInstanceOf(PropertyException.class);
        }
        // Two enrollments that watch each other would read each other without end.
        ObjectIdentifier enrollment = ObjectIdentifier.of(ObjectType.EVENT_ENROLLMENT, 2);
        assertThatThrownBy(() -> e.write(PropertyReference.of(PropertyIdentifier.OBJECT_PROPERTY_REFERENCE),
                DeviceObjectPropertyReference.TYPE.encode(new DeviceObjectPropertyReference(enrollment,
                        PropertyIdentifier.RELIABILITY, Optional.empty(), Optional.empty())), T0))
                .isInstanceOf(PropertyException.class);
        assertThatThrownBy(() -> e.write(PropertyReference.of(PropertyIdentifier.EVENT_STATE),
                new BACnetValue.Enumerated(0), T0)).isInstanceOf(PropertyException.class);
        assertThat(e.read(PropertyIdentifier.EVENT_PARAMETERS))
                .isEqualTo(EventParameter.TYPE.encode(range(20f, 40f, 0f, 0)));
        for (PropertyIdentifier p : e.properties()) {
            assertThat(e.read(p)).as(p.toString()).isNotNull();
        }
    }

    @Test
    void theBuilderNeedsWhatItWatchesAndHow() {
        PointObject av = analog(1, 0f);
        assertThatThrownBy(() -> LocalObject.eventEnrollment(1, "e").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogInput(1, "a").monitors(av.identifier(), PV))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogInput(1, "a").eventParameters(range(0, 1, 0, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LocalObject.analogInput(1, "a").faultParameters(new FaultParameter.OfNone()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
