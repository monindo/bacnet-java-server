package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.type.FaultNormalValue;
import com.monindo.protocol.bacnet.type.FaultParameter;
import com.monindo.protocol.bacnet.type.PropertyStates;
import java.util.List;
import java.util.Optional;

/** The comparisons that several event and fault algorithms share. Pure functions. */
final class EventAlgorithms {

    /** Values of BACnetReliability. */
    static final int OVER_RANGE = 2;
    static final int UNDER_RANGE = 3;
    static final int MULTI_STATE_FAULT = 9;
    static final int CONFIGURATION_ERROR = 10;
    static final int MEMBER_FAULT = 13;
    static final int MONITORED_OBJECT_FAULT = 14;

    private EventAlgorithms() {
    }

    /**
     * The state of a value between two limits. "Above" and "below" are strict. The object stays in its limit state
     * until the value passes {@code highReturn} or {@code lowReturn}, and goes from one limit to the other directly.
     * A limit of infinity is a limit that is not enabled. A state that is not one of these three stays.
     */
    static EventState range(EventState current, float value, float high, float highReturn, float low, float lowReturn) {
        boolean atHigh = current.equals(EventState.HIGH_LIMIT);
        boolean atLow = current.equals(EventState.LOW_LIMIT);
        if (!atHigh && !atLow && !current.equals(EventState.NORMAL)) {
            return current;
        }
        if (value > high || atHigh && value >= highReturn && value >= low) {
            return EventState.HIGH_LIMIT;
        }
        return value < low || atLow && value <= lowReturn ? EventState.LOW_LIMIT : EventState.NORMAL;
    }

    /** The first of {@code strings} that the value contains; an empty string matches only an empty value. */
    static Optional<BACnetValue.CharacterString> match(BACnetValue.CharacterString value,
                                                       List<BACnetValue.CharacterString> strings) {
        String text = value.text();
        return strings.stream().filter(s -> {
            String wanted = s.text();
            return text == null || wanted == null ? value.equals(s)
                    : wanted.isEmpty() ? text.isEmpty() : text.contains(wanted);
        }).findFirst();
    }

    /** Checks some Fault_Parameters. */
    static void check(FaultParameter p) {
        switch (p) {
            case FaultParameter.OfFaultState s -> EnrollmentAlgorithm.sameKind(s.value().listOfFaultValues());
            case FaultParameter.OfFaultOutOfRange r -> {
                if (r.value().minNormalValue().getClass() != r.value().maxNormalValue().getClass()
                        || r.value().minNormalValue() instanceof FaultNormalValue.Unknown) {
                    throw new IllegalArgumentException("the two normal values have different types");
                }
            }
            case FaultParameter.OfNone n -> { }
            case FaultParameter.OfFaultCharacterstring c -> { }
            case FaultParameter.OfFaultStatusFlags f -> { }
            default -> throw new IllegalArgumentException("fault algorithm not available: "
                    + p.getClass().getSimpleName());
        }
    }

    /**
     * The Reliability that a fault algorithm finds, 0 for none.
     *
     * @throws PropertyException when a property does not exist, or does not have the datatype of the algorithm
     */
    static long fault(FaultParameter p, EnrollmentAlgorithm.Source source) throws PropertyException {
        return switch (p) {
            case FaultParameter.OfFaultCharacterstring c -> {
                if (!(source.value() instanceof BACnetValue.CharacterString text)) {
                    throw PropertyException.invalidDatatype();
                }
                yield match(text, c.value().listOfFaultValues()).isPresent() ? MULTI_STATE_FAULT : 0;
            }
            case FaultParameter.OfFaultState s -> {
                List<PropertyStates> faults = s.value().listOfFaultValues();
                yield faults.contains(EnrollmentAlgorithm.stateLike(faults.getFirst(), source.value()))
                        ? MULTI_STATE_FAULT : 0;
            }
            case FaultParameter.OfFaultStatusFlags f -> {
                if (!(source.value(f.value().statusFlagsReference()) instanceof BACnetValue.BitString flags)
                        || flags.length() != 4) {
                    throw PropertyException.invalidDatatype();
                }
                yield flags.get(1) ? MEMBER_FAULT : 0;
            }
            case FaultParameter.OfFaultOutOfRange r -> outside(source.value(), r.value().minNormalValue(),
                    r.value().maxNormalValue());
            default -> 0;
        };
    }

    private static long outside(BACnetValue value, FaultNormalValue min, FaultNormalValue max)
            throws PropertyException {
        int below;
        int above;
        if (value instanceof BACnetValue.Real v && min instanceof FaultNormalValue.OfReal a
                && max instanceof FaultNormalValue.OfReal b) {
            below = Float.compare(v.value(), a.value());
            above = Float.compare(v.value(), b.value());
        } else if (value instanceof BACnetValue.DoubleValue v && min instanceof FaultNormalValue.OfDouble a
                && max instanceof FaultNormalValue.OfDouble b) {
            below = Double.compare(v.value(), a.value());
            above = Double.compare(v.value(), b.value());
        } else if (value instanceof BACnetValue.Unsigned v && min instanceof FaultNormalValue.OfUnsigned a
                && max instanceof FaultNormalValue.OfUnsigned b) {
            below = Long.compareUnsigned(v.value(), a.value());
            above = Long.compareUnsigned(v.value(), b.value());
        } else if (value instanceof BACnetValue.Signed v && min instanceof FaultNormalValue.OfInteger a
                && max instanceof FaultNormalValue.OfInteger b) {
            below = Long.compare(v.value(), a.value());
            above = Long.compare(v.value(), b.value());
        } else {
            throw PropertyException.invalidDatatype();
        }
        return below < 0 ? UNDER_RANGE : above > 0 ? OVER_RANGE : 0;
    }
}
