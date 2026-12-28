package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventType;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.StatusFlags;

/** An event algorithm on one monitored value. Accessed under the {@link ObjectDatabase} lock. */
interface EventAlgorithm {

    EventType type();

    /** Time_Delay in seconds: how long a condition holds before a transition to an offnormal state. */
    long timeDelay();

    /** How long a condition holds before a transition to normal: Time_Delay_Normal, else Time_Delay. */
    default long timeDelayNormal() {
        return timeDelay();
    }

    /**
     * The state that the monitored value indicates now, from {@code current}. A state that the algorithm never
     * gives (one the application set) is returned unchanged.
     */
    EventState indicate(EventState current);

    /** Whether the algorithm indicates {@code current} again: a transition to the same state. */
    default boolean again(EventState current) {
        return false;
    }

    /** A transition of this algorithm occurred: what it compares with starts from the present value. */
    default void accepted() {
    }

    /** The event values of a transition, or {@code null} when these states are not the algorithm's. */
    NotificationParameters values(EventState from, EventState to, StatusFlags flags);
}
