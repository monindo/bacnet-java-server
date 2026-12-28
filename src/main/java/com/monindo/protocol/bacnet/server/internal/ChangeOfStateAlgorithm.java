package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;
import java.util.List;

/**
 * CHANGE_OF_STATE of a binary or multi-state point: offnormal while Present_Value is an alarm value. The fault
 * algorithm FAULT_STATE of a multi-state point: a fault while Present_Value is a fault value.
 */
final class ChangeOfStateAlgorithm extends PointAlgorithm {

    private List<Integer> alarmValues;
    private List<Integer> faultValues;

    ChangeOfStateAlgorithm(PointObject point, LocalObject.ChangeOfState c, long timeDelayNormal) {
        super(point, c.timeDelaySeconds(), timeDelayNormal);
        this.alarmValues = c.alarmValues();
        this.faultValues = c.faultValues();
    }

    @Override
    PointAlgorithm copy(PointObject other) {
        return new ChangeOfStateAlgorithm(other, new LocalObject.ChangeOfState(alarmValues, faultValues, timeDelay()),
                ownTimeDelayNormal());
    }

    @Override
    public EventType type() {
        return EventType.CHANGE_OF_STATE;
    }

    @Override
    public EventState indicate(EventState current) {
        if (!current.equals(EventState.NORMAL) && !current.equals(EventState.OFFNORMAL)) {
            return current;
        }
        return alarmValues.contains(point.stateNumber()) ? EventState.OFFNORMAL : EventState.NORMAL;
    }

    @Override
    long fault() {
        return faultValues.contains(point.stateNumber()) ? EventAlgorithms.MULTI_STATE_FAULT : 0;
    }

    @Override
    public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
        return point.changeOfState(flags);
    }

    @Override
    BACnetValue read(PropertyIdentifier p) {
        if (point.spec.isBinary()) {
            return p.equals(PropertyIdentifier.ALARM_VALUE) ? new BACnetValue.Enumerated(alarmValues.getFirst())
                    : super.read(p);
        }
        return p.equals(PropertyIdentifier.ALARM_VALUES) ? list(alarmValues)
                : p.equals(PropertyIdentifier.FAULT_VALUES) ? list(faultValues) : super.read(p);
    }

    private static BACnetValue list(List<Integer> states) {
        return new BACnetValue.ValueList(states.stream().<BACnetValue>map(BACnetValue.Unsigned::new).toList());
    }

    @Override
    void write(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        if (p.equals(PropertyIdentifier.ALARM_VALUE)) {
            point.checkState(value);
            alarmValues = List.of((int) ((BACnetValue.Enumerated) value).value());
        } else if (p.equals(PropertyIdentifier.ALARM_VALUES)) {
            alarmValues = states(value, faultValues);
        } else if (p.equals(PropertyIdentifier.FAULT_VALUES)) {
            faultValues = states(value, alarmValues);
        } else {
            super.write(p, value);
        }
    }

    /** A written list of states of the point, none of them in {@code other}: a state is an alarm or a fault. */
    private List<Integer> states(BACnetValue value, List<Integer> other) throws PropertyException {
        if (!(value instanceof BACnetValue.ValueList l)) {
            throw PropertyException.invalidDatatype();
        }
        if (l.values().size() > point.spec.numberOfStates()) {
            throw PropertyException.valueOutOfRange();
        }
        for (BACnetValue v : l.values()) {
            point.checkState(v);
            if (other.contains((int) ((BACnetValue.Unsigned) v).value())) {
                throw PropertyException.valueOutOfRange();
            }
        }
        return l.values().stream().map(v -> (int) ((BACnetValue.Unsigned) v).value()).distinct().toList();
    }
}
