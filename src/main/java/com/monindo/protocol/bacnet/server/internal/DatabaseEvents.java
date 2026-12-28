package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.internal.ObjectDatabase.EventView;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.codec.EncodeException;
import com.monindo.protocol.bacnet.node.internal.Reach;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.ExtendedNotification;
import com.monindo.protocol.bacnet.type.ExtendedNotificationParameter;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import com.monindo.protocol.bacnet.type.Recipient;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Event reporting in an {@link ObjectDatabase}: event states, summaries, acknowledgement, alerts, and what the Event
 * Log and Notification Forwarder objects do with a notification.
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
            boolean transition = o.setEventState(state, time);
            db.eventsChanged(o);
            return transition;
        });
        if (changed) {
            db.listener.changed(id);
        }
    }

    /** Every object with event reporting and event detection enabled, in Object_List order. */
    List<EventView> eventObjects() {
        List<EventView> out = new ArrayList<>();
        db.locked(() -> {
            for (ServedObject so : db.objects.values()) {
                if (so.events() != null && so.events().detects()) {
                    EventStateMachine e = so.events();
                    out.add(new EventView(so.identifier(), e.state(), e.acked(), e.stamps(), e.effective(),
                            destinations(e.effective().notificationClass())));
                }
            }
            return null;
        });
        return out;
    }

    private List<Destination> destinations(long notificationClass) {
        NotificationClassObject c = db.notificationClass(notificationClass);
        return c == null ? List.of() : c.destinations();
    }

    /**
     * AcknowledgeAlarm, after the alarm-acknowledgement policy permitted it.
     *
     * @return {@code true} when a transition was acknowledged, {@code false} when it already was
     * @throws PropertyException unknown object; object / no-alarm-configured for an object without event reporting;
     *                           the errors of {@link EventStateMachine#acknowledge}
     */
    boolean acknowledge(ObjectIdentifier id, EventState state, TimeStamp timeStamp) throws PropertyException {
        boolean acknowledged = db.locked(() -> {
            ServedObject o = db.find(id);
            if (o.events() == null) {
                throw new PropertyException(ErrorClass.OBJECT, ErrorCode.NO_ALARM_CONFIGURED);
            }
            boolean done = o.events().acknowledge(state, timeStamp, db.clock.get());
            db.eventsChanged(o);
            return done;
        });
        if (acknowledged) {
            db.listener.changed(id); // the recipients are told
        }
        return acknowledged;
    }

    /**
     * One event notification to send.
     *
     * @param message   what it says; {@code null} when it does not fit in one APDU
     * @param what      the event, for a diagnostic event
     * @param targets   where it goes
     * @param reception how it came in, or {@code null} for an event of this server
     * @param lost      why the server cannot send it, or {@code null}
     */
    record Notice(EventMessage message, String what, List<Target> targets, Reception reception, String lost) {
    }

    /**
     * Takes the transitions of an object since the last call, adds them to the Event Log objects, and says where they
     * go: to the recipients of the Notification Class and, when it names this server, of the Notification Forwarder
     * objects. A transition that nobody wants is left out.
     */
    List<Notice> take(ObjectIdentifier id) {
        return db.locked(() -> {
            ServedObject o = db.objects.get(id);
            if (o == null || o.events() == null) {
                return List.of();
            }
            List<Notice> out = new ArrayList<>();
            for (EventTransition t : o.events().take()) {
                NotificationClassObject c = db.notificationClass(t.notificationClass());
                List<Destination> destinations = c == null ? List.of()
                        : c.destinations(EventStateMachine.transition(t.to()), t.time());
                if (!destinations.isEmpty() || hasLog()) {
                    notice(o, t, c, destinations, out);
                }
            }
            return out;
        });
    }

    private void notice(ServedObject o, EventTransition t, NotificationClassObject c, List<Destination> destinations,
                        List<Notice> out) {
        int transition = EventStateMachine.transition(t.to());
        LocalObject.EventReporting declared = o.events().declared();
        int priority = c != null ? c.priority(transition) : declared.priorities().get(transition).intValue();
        boolean ackRequired = !(o instanceof AlertEnrollmentObject) // an alert is never acknowledged
                && EventStateMachine.bit(c != null ? c.ackRequired() : declared.ackRequired(), transition);
        String what = "event of " + t.object();
        EventMessage message;
        try {
            message = EventMessage.own(db.device.identifier(), t, priority, ackRequired);
        } catch (EncodeException e) {
            out.add(new Notice(null, what, destinations.stream().map(Target::of).toList(), null,
                    "the notification is longer than one APDU"));
            return;
        }
        LocalDateTime now = db.clock.get();
        log(message, true, now);
        List<Target> targets = new ArrayList<>();
        String lost = null;
        for (Destination d : destinations) {
            if (!(d.recipient() instanceof Recipient.OfDevice r) || !r.value().equals(db.device.identifier())) {
                targets.add(Target.of(d));
            } else if (forwarders().isEmpty()) {
                lost = "the server is its own recipient, and has no Notification Forwarder";
            } else {
                forwarders().forEach(f -> targets.addAll(f.targets(message, d.processIdentifier(),
                        NotificationForwarderObject.NO_PORT, true, now)));
            }
        }
        if (!targets.isEmpty() || lost != null) {
            out.add(new Notice(message, what, targets, null, lost));
        }
    }

    /**
     * A notification of another device: adds it to the Event Log objects that take it.
     *
     * @param port the identifier of the port that received it
     * @return where the Notification Forwarder objects send it; without targets when they do not
     */
    Notice received(EventMessage message, Reception reception, int port) {
        return db.locked(() -> {
            LocalDateTime now = db.clock.get();
            log(message, false, now);
            List<Target> targets = new ArrayList<>();
            if (reception.reach() != Reach.GLOBAL_BROADCAST) { // every device has it already
                forwarders().forEach(f -> targets.addAll(f.targets(message, message.processIdentifier(), port, false,
                        now)));
            }
            return new Notice(message, "event of " + message.eventObject() + " in " + message.initiatingDevice(),
                    targets, reception, null);
        });
    }

    /** Whether an object of the server takes the notifications of other devices. */
    boolean takesRemote() {
        return db.locked(() -> receivers().stream().anyMatch(o -> o instanceof EventLogObject l && l.takesRemote()
                || o instanceof NotificationForwarderObject f && f.takesRemote()));
    }

    private void log(EventMessage message, boolean local, LocalDateTime now) {
        for (ServedObject o : receivers()) {
            // The event of a log that filled up does not go into the same log: it would fill it again.
            if (o instanceof EventLogObject l && (local || l.takesRemote()) && !message.tellsAbout(l.identifier())
                    && l.accepts(now)) {
                l.add(message, now);
                db.recordsChanged(l);
            }
        }
    }

    private boolean hasLog() {
        return receivers().stream().anyMatch(EventLogObject.class::isInstance);
    }

    private List<NotificationForwarderObject> forwarders() {
        return receivers().stream().filter(NotificationForwarderObject.class::isInstance)
                .map(NotificationForwarderObject.class::cast).toList();
    }

    private List<ServedObject> receivers() {
        return db.receivers.stream().map(db.objects::get).filter(Objects::nonNull).toList();
    }

    /**
     * Issues an alert (local API).
     *
     * @return {@code false} when Event_Detection_Enable of the Alert Enrollment is FALSE
     */
    boolean issueAlert(ObjectIdentifier alertEnrollment, ObjectIdentifier source, long type,
                       List<ExtendedNotificationParameter> parameters) {
        if (type < 0 || type > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException("event type out of range 0..4294967295: " + type);
        }
        List<ExtendedNotificationParameter> all = new ArrayList<>(parameters.size() + 1);
        ObjectIdentifier about = db.resolve(Objects.requireNonNull(source, "source"));
        all.add(new ExtendedNotificationParameter.OfObjectIdentifier(about));
        all.addAll(parameters);
        NotificationParameters values = new NotificationParameters.OfExtended(
                new ExtendedNotification(db.config.identity().vendorId(), type, all));
        boolean issued = db.locked(() -> {
            if (!(db.objects.get(Objects.requireNonNull(alertEnrollment, "alertEnrollment"))
                    instanceof AlertEnrollmentObject a)) {
                throw new IllegalArgumentException(alertEnrollment + " is not an Alert Enrollment object of this server");
            }
            if (!db.contains(about)) {
                throw new IllegalArgumentException("unknown object " + about);
            }
            LocalDateTime now = db.clock.get();
            LocalObject.EventReporting r = a.events().declared();
            try {
                EventMessage.own(db.device.identifier(), new EventTransition(alertEnrollment, EventState.NORMAL,
                        EventState.NORMAL, now, ServerValues.stamp(now), 0xFFFF_FFFFL, r.eventType(), r.notifyType(),
                        values), 0, false);
            } catch (EncodeException e) {
                throw new IllegalArgumentException("the parameters do not fit in one APDU", e);
            }
            boolean done = a.issue(about, values, now);
            db.eventsChanged(a);
            if (done) {
                db.localChange(a, new DatabaseState.Field(PropertyIdentifier.PRESENT_VALUE, 0));
            }
            return done;
        });
        if (issued) {
            db.listener.changed(alertEnrollment);
        }
        return issued;
    }
}
