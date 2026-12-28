package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;

/**
 * The event algorithm of a point (intrinsic reporting), with the properties of the point that are its parameters.
 * Accessed under the {@link ObjectDatabase} lock.
 */
abstract sealed class PointAlgorithm implements EventAlgorithm
        permits OutOfRangeAlgorithm, ChangeOfStateAlgorithm, CommandFailureAlgorithm {

    final PointObject point;
    private long timeDelay;
    /** Time_Delay_Normal, or -1 when the object does not have it. */
    private long timeDelayNormal;

    PointAlgorithm(PointObject point, long timeDelay, long timeDelayNormal) {
        this.point = point;
        this.timeDelay = timeDelay;
        this.timeDelayNormal = timeDelayNormal;
    }

    /** The algorithm that {@code point} was built with, or {@code null}. */
    static PointAlgorithm of(PointObject point) {
        LocalObject spec = point.spec;
        long normal = spec.timeDelayNormal().orElse(-1);
        return spec.outOfRange().<PointAlgorithm>map(o -> new OutOfRangeAlgorithm(point, o, normal))
                .or(() -> spec.changeOfState().map(c -> new ChangeOfStateAlgorithm(point, c, normal)))
                .or(() -> spec.commandFailureTimeDelay().stream().boxed()
                        .map(d -> (PointAlgorithm) new CommandFailureAlgorithm(point, d, normal)).findFirst())
                .orElse(null);
    }

    /** The same parameters on {@code other}, the private copy of the point. */
    abstract PointAlgorithm copy(PointObject other);

    @Override
    public final long timeDelay() {
        return timeDelay;
    }

    @Override
    public final long timeDelayNormal() {
        return timeDelayNormal < 0 ? timeDelay : timeDelayNormal;
    }

    /** Time_Delay_Normal as it was given: -1 when the object does not have it. */
    final long ownTimeDelayNormal() {
        return timeDelayNormal;
    }

    /** The Reliability that the fault algorithm finds, 0 for none. */
    long fault() {
        return 0;
    }

    /** The value of a parameter, or {@code null} when {@code p} is not one. */
    BACnetValue read(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.TIME_DELAY) ? new BACnetValue.Unsigned(timeDelay)
                : p.equals(PropertyIdentifier.TIME_DELAY_NORMAL) && timeDelayNormal >= 0
                ? new BACnetValue.Unsigned(timeDelayNormal) : null;
    }

    /** Whether a permitted write changes {@code p}. */
    boolean isWritable(PropertyIdentifier p) {
        return read(p) != null;
    }

    /** Writes a parameter that {@link #isWritable} names. */
    void write(PropertyIdentifier p, BACnetValue value) throws PropertyException {
        long seconds = ServerValues.unsigned(value, LocalObject.OutOfRange.MAX_TIME_DELAY);
        if (p.equals(PropertyIdentifier.TIME_DELAY)) {
            timeDelay = seconds;
        } else {
            timeDelayNormal = seconds;
        }
    }
}
