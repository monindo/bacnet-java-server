package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.internal.ObjectDatabase.EventView;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Event reporting in an {@link ObjectDatabase}: event states, summaries and acknowledgement.
 */
final class DatabaseEvents {

    private final ObjectDatabase db;

    DatabaseEvents(ObjectDatabase db) {
        this.db = db;
    }

    /** Sets the Event_State of a point with event reporting (local API); notifies COV when Status_Flags change. */
    void setEventState(ObjectIdentifier id, EventState state, LocalDateTime time) {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(time, "time");
        ServerValues.date(time); // year range checked before anything changes
        boolean changed = db.locked(() -> {
            PointObject o = db.point(id);
            if (!o.hasEventReporting()) {
                throw new IllegalArgumentException(id + " has no event reporting");
            }
            return o.setEventState(state, time);
        });
        if (changed) {
            db.listener.changed(id);
        }
    }

    /** Every point with event reporting and event detection enabled, in Object_List order. */
    List<EventView> eventObjects() {
        List<EventView> out = new ArrayList<>();
        db.locked(() -> {
            for (ServedObject so : db.objects.values()) {
                if (so instanceof PointObject o && o.hasEventReporting() && o.detectsEvents()) {
                    out.add(new EventView(o.identifier(), o.eventState(), o.ackedTransitions(), o.eventTimeStamps(),
                            o.spec.eventReporting().orElseThrow()));
                }
            }
            return null;
        });
        return out;
    }

    /**
     * AcknowledgeAlarm, after the alarm-acknowledgement policy permitted it.
     *
     * @return {@code true} when a transition was acknowledged, {@code false} when it already was
     * @throws PropertyException unknown object; services / no-alarm-configured for an object without event reporting;
     *                           the errors of {@link PointObject#acknowledge}
     */
    boolean acknowledge(ObjectIdentifier id, EventState state, TimeStamp timeStamp) throws PropertyException {
        return db.locked(() -> {
            if (!(db.find(id) instanceof PointObject o) || !o.hasEventReporting()) {
                throw new PropertyException(ErrorClass.SERVICES, ErrorCode.NO_ALARM_CONFIGURED);
            }
            return o.acknowledge(state, timeStamp);
        });
    }
}
