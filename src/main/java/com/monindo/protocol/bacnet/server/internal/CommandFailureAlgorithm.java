package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.type.CommandFailureNotification;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;

/**
 * COMMAND_FAILURE of a binary or multi-state output: offnormal while Feedback_Value differs from Present_Value. Until
 * the application gives the feedback, also after a restart, the state does not change.
 */
final class CommandFailureAlgorithm extends PointAlgorithm {

    private BACnetValue feedback;

    CommandFailureAlgorithm(PointObject point, long timeDelay, long timeDelayNormal) {
        super(point, timeDelay, timeDelayNormal);
    }

    @Override
    PointAlgorithm copy(PointObject other) {
        CommandFailureAlgorithm c = new CommandFailureAlgorithm(other, timeDelay(), ownTimeDelayNormal());
        c.feedback = feedback;
        return c;
    }

    void feedback(BACnetValue value) {
        this.feedback = value;
    }

    /** Feedback_Value: Present_Value while the feedback is not known. */
    BACnetValue feedbackValue() {
        return feedback == null ? point.effectivePresentValue() : feedback;
    }

    @Override
    public EventType type() {
        return EventType.COMMAND_FAILURE;
    }

    @Override
    public EventState indicate(EventState current) {
        if (feedback == null || !current.equals(EventState.NORMAL) && !current.equals(EventState.OFFNORMAL)) {
            return current;
        }
        return feedback.equals(point.effectivePresentValue()) ? EventState.NORMAL : EventState.OFFNORMAL;
    }

    @Override
    public NotificationParameters values(EventState from, EventState to, StatusFlags flags) {
        return new NotificationParameters.OfCommandFailure(new CommandFailureNotification(
                point.effectivePresentValue(), flags, feedbackValue()));
    }

    @Override
    BACnetValue read(PropertyIdentifier p) {
        return p.equals(PropertyIdentifier.FEEDBACK_VALUE) ? feedbackValue() : super.read(p);
    }

    @Override
    boolean isWritable(PropertyIdentifier p) {
        return super.read(p) != null; // the feedback comes from the application
    }
}
