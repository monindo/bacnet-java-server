package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.OutOfRangeNotification;
import com.monindo.protocol.bacnet.type.StatusFlags;

/**
 * OUT_OF_RANGE: above High_Limit is high-limit, below Low_Limit is low-limit. The return to normal needs the value to
 * cross the limit by Deadband. A limit that is not enabled never fires, and returns the object to normal.
 */
final class OutOfRangeAlgorithm extends PointAlgorithm {

    private float highLimit;
    private float lowLimit;
    private float deadband;
    private boolean highLimitEnable;
    private boolean lowLimitEnable;

    OutOfRangeAlgorithm(PointObject point, LocalObject.OutOfRange o, long timeDelayNormal) {
        super(point, o.timeDelaySeconds(), timeDelayNormal);
        this.highLimit = o.highLimit();
        this.lowLimit = o.lowLimit();
        this.deadband = o.deadband();
        this.highLimitEnable = o.highLimitEnable();
        this.lowLimitEnable = o.lowLimitEnable();
    }

    @Override
    PointAlgorithm copy(PointObject other) {
        return new OutOfRangeAlgorithm(other, new LocalObject.OutOfRange(highLimit, lowLimit, deadband,
                highLimitEnable, lowLimitEnable, timeDelay()), ownTimeDelayNormal());
    }

    private float value() {
        return ((BACnetValue.Real) point.effectivePresentValue()).value();
    }

    @Override
    public EventType type() {
        return EventType.OUT_OF_RANGE;
    }

    @Override
    public EventState indicate(EventState current) {
        // A limit that is not enabled is out of reach, and its return is at once.
        float high = highLimitEnable ? highLimit : Float.POSITIVE_INFINITY;
        float low = lowLimitEnable ? lowLimit : Float.NEGATIVE_INFINITY;
        return EventAlgorithms.range(current, value(), high, high - deadband, low, low + deadband);
    }

    @Override
    public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
        // The limit of the new state; on a return to normal, the limit of the state that the object leaves.
        EventState side = to.equals(EventState.NORMAL) ? from : to;
        if (!side.equals(EventState.HIGH_LIMIT) && !side.equals(EventState.LOW_LIMIT)) {
            return null;
        }
        return new NotificationParameters.OfOutOfRange(new OutOfRangeNotification(value(), flags, deadband,
                side.equals(EventState.HIGH_LIMIT) ? highLimit : lowLimit));
    }

    @Override
    BACnetValue read(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.HIGH_LIMIT) ? new BACnetValue.Real(highLimit)
                : p.equals(PropertyIdentifier.LOW_LIMIT) ? new BACnetValue.Real(lowLimit)
                : p.equals(PropertyIdentifier.DEADBAND) ? new BACnetValue.Real(deadband)
                : p.equals(PropertyIdentifier.LIMIT_ENABLE) ? new BACnetValue.BitString(lowLimitEnable, highLimitEnable)
                : super.read(p);
    }

    @Override
    void write(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        boolean high = p.equals(PropertyIdentifier.HIGH_LIMIT);
        boolean low = p.equals(PropertyIdentifier.LOW_LIMIT);
        if (p.equals(PropertyIdentifier.LIMIT_ENABLE)) {
            if (!(value instanceof BACnetValue.BitString bits)) {
                throw PropertyException.invalidDatatype();
            }
            if (bits.length() != 2) {
                throw PropertyException.valueOutOfRange();
            }
            lowLimitEnable = bits.get(0);
            highLimitEnable = bits.get(1);
        } else if (high || low || p.equals(PropertyIdentifier.DEADBAND)) {
            if (!(value instanceof BACnetValue.Real r)) {
                throw PropertyException.invalidDatatype();
            }
            float v = r.value();
            if (!Float.isFinite(v) || high && v < lowLimit || low && v > highLimit || !high && !low && v < 0) {
                throw PropertyException.valueOutOfRange();
            }
            if (high) {
                highLimit = v;
            } else if (low) {
                lowLimit = v;
            } else {
                deadband = v;
            }
        } else {
            super.write(p, value);
        }
    }
}
