package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.ScheduledWrite;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The Schedule objects of an {@link ObjectDatabase} at work: it writes the members on this server, and gives those on
 * other devices to the {@link ScheduledWriter}. Nothing is written before {@link #start()}: the stored state can still
 * come, and the application is not ready.
 *
 * <p>A member on this server gets its value under the database lock, so a reader sees no moment between two members.
 * A member that refuses the value is tried again at each tick, quietly: its object can come later.
 */
final class DatabaseSchedules {

    /** A write for another device. */
    record Remote(DeviceObjectPropertyReference target, BACnetValue value, Priority priority) {
    }

    /** What a round of writes did: the objects that changed. {@link #publish} tells about the writes. */
    record Round(Set<ObjectIdentifier> changed, List<ScheduledWrite> writes) {

        Round() {
            this(new LinkedHashSet<>(), new ArrayList<>());
        }
    }

    private final ObjectDatabase db;
    /** The Schedule objects; an identifier can stay after its object went. */
    private final Set<ObjectIdentifier> schedules = new LinkedHashSet<>();
    private boolean started;
    private volatile Consumer<ScheduledWrite> reporter = w -> {
    };

    DatabaseSchedules(ObjectDatabase db) {
        this.db = db;
    }

    /** Who is told about each write, and about each new failure. Called without a lock. */
    void setReporter(Consumer<ScheduledWrite> reporter) {
        this.reporter = Objects.requireNonNull(reporter, "reporter");
    }

    /** Lock held. */
    void added(ObjectIdentifier schedule) {
        schedules.add(schedule);
    }

    /** Lock held. */
    void removed(ObjectIdentifier object) {
        schedules.remove(object);
        all().forEach(s -> s.gone(object));
    }

    CalendarObject calendar(ObjectIdentifier id) {
        return db.objects.get(id) instanceof CalendarObject c ? c : null;
    }

    private List<ScheduleObject> all() {
        List<ScheduleObject> out = new ArrayList<>();
        for (ObjectIdentifier id : schedules) {
            if (db.objects.get(id) instanceof ScheduleObject s) {
                out.add(s);
            }
        }
        return out;
    }

    // ---- when it works ------------------------------------------------------------------------------------------

    /** The server runs: every member gets the current value. */
    void start() {
        Round round = new Round();
        db.locked(() -> {
            started = true;
            LocalDateTime now = db.clock.get();
            calendars(now, round.changed());
            run(all(), now, round);
            // The members on other devices wait too: the writer has to hear about every schedule.
            all().forEach(s -> round.changed().add(s.identifier()));
            return null;
        });
        publish(round);
        round.changed().forEach(id -> db.listener.changed(id));
    }

    /** The server closed: nothing is written any more. */
    void stop() {
        db.locked(() -> {
            started = false;
            return null;
        });
    }

    /** The periodic work. Lock held; the caller publishes the round and tells the listener. */
    void tick(LocalDateTime now, Round round) {
        calendars(now, round.changed());
        run(all(), now, round);
    }

    private void calendars(LocalDateTime now, Collection<ObjectIdentifier> changed) {
        for (ServedObject o : db.objects.values()) {
            if (o instanceof CalendarObject c && c.evaluate(now)) {
                changed.add(c.identifier());
            }
        }
    }

    /**
     * An object changed, or went: a schedule writes its members, and the schedules that refer to a calendar calculate
     * their value again. Called without a lock.
     *
     * @return the objects that changed with it
     */
    Set<ObjectIdentifier> objectChanged(ObjectIdentifier object) {
        boolean calendar = object.type().equals(ObjectType.CALENDAR);
        if (!calendar && !object.type().equals(ObjectType.SCHEDULE)) {
            return Set.of();
        }
        Round round = new Round();
        db.locked(() -> {
            List<ScheduleObject> affected = all().stream()
                    .filter(s -> calendar ? s.refersTo(object) : s.identifier().equals(object)).toList();
            run(affected, db.clock.get(), round);
            return null;
        });
        round.changed().remove(object); // the caller tells about it
        publish(round);
        return round.changed();
    }

    /** Tells about the writes of a round. Called without a lock. */
    void publish(Round round) {
        round.writes().forEach(reporter);
    }

    // ---- members on this server ---------------------------------------------------------------------------------

    /** Calculates the schedules, and writes the members on this server that wait. Lock held. */
    private void run(List<ScheduleObject> affected, LocalDateTime now, Round round) {
        for (ScheduleObject s : affected) {
            int before = s.reliability();
            if (s.evaluate(now)) {
                round.changed().add(s.identifier());
            }
            if (!started) {
                continue;
            }
            for (DeviceObjectPropertyReference target : s.due(false)) {
                ScheduleObject.Failure failure = write(s, target, now, round.changed());
                boolean news = s.outcome(target, failure);
                if (failure == null) {
                    s.done(target);
                }
                if (failure == null || news) {
                    round.writes().add(report(s.identifier(), target, s.presentValue(), Priority.of(s.priority()),
                            failure));
                }
            }
            if (s.reliability() != before) {
                round.changed().add(s.identifier());
            }
        }
    }

    private static ScheduledWrite report(ObjectIdentifier schedule, DeviceObjectPropertyReference target,
                                         BACnetValue value, Priority priority, ScheduleObject.Failure failure) {
        return new ScheduledWrite(Instant.now(), schedule, target, value, priority,
                Optional.ofNullable(failure).map(ScheduleObject.Failure::text));
    }

    /** Writes one member; the failure, or {@code null}. Lock held. */
    private ScheduleObject.Failure write(ScheduleObject schedule, DeviceObjectPropertyReference target,
                                         LocalDateTime now, Set<ObjectIdentifier> changed) {
        try {
            ServedObject o = db.find(target.objectIdentifier());
            if (o instanceof DeviceObject || o instanceof ScheduleObject || o instanceof NetworkPortObject
                    || db.builtIn.contains(o.identifier())) {
                throw PropertyException.writeAccessDenied();
            }
            PropertyIdentifier p = target.propertyIdentifier();
            PropertyReference ref = target.propertyArrayIndex().map(i -> PropertyReference.of(p, i))
                    .orElseGet(() -> PropertyReference.of(p));
            BACnetValue value = schedule.presentValue();
            boolean presentValue = p.equals(PropertyIdentifier.PRESENT_VALUE);
            boolean commandable = presentValue && o instanceof PointObject c && c.isCommandable();
            if (value instanceof BACnetValue.Null && presentValue && o instanceof PointObject point && !commandable
                    && point.presentValueWritable()) {
                return null; // no priority to release
            }
            db.apply(o, ref, value, schedule.priority(), now);
            db.localChange(o, commandable
                    ? new DatabaseState.Field(PropertyIdentifier.PRIORITY_ARRAY, schedule.priority())
                    : new DatabaseState.Field(p, 0));
            db.eventsChanged(o);
            if (o instanceof EventLogObject log) {
                db.recordsChanged(log);
            } else if (o instanceof TrendLogObject log) {
                db.recordsChanged(log);
            }
            changed.add(o.identifier());
            return null;
        } catch (PropertyException e) {
            return new ScheduleObject.Failure(true, e.error().toString());
        }
    }

    // ---- members on other devices -------------------------------------------------------------------------------

    /** The members of a schedule on other devices, now; none when it is gone. */
    Set<DeviceObjectPropertyReference> remoteTargets(ObjectIdentifier schedule) {
        return db.locked(() -> {
            Set<DeviceObjectPropertyReference> out = new LinkedHashSet<>();
            if (db.objects.get(schedule) instanceof ScheduleObject s) {
                s.references().stream().filter(s::isRemote).forEach(out::add);
            }
            return out;
        });
    }

    /** The writes for other devices that wait. The caller takes them over: they are not given again. */
    List<Remote> takeRemote(ObjectIdentifier schedule) {
        return db.locked(() -> {
            List<Remote> out = new ArrayList<>();
            if (started && db.objects.get(schedule) instanceof ScheduleObject s) {
                for (DeviceObjectPropertyReference target : s.due(true)) {
                    out.add(new Remote(target, s.presentValue(), Priority.of(s.priority())));
                    s.done(target);
                }
            }
            return out;
        });
    }

    /** The outcome of a write to another device. Called without a lock. */
    void outcome(ObjectIdentifier schedule, Remote write, ScheduleObject.Failure failure) {
        Round round = new Round();
        db.locked(() -> {
            boolean news = failure == null;
            if (db.objects.get(schedule) instanceof ScheduleObject s) {
                int before = s.reliability();
                news |= s.outcome(write.target(), failure);
                if (s.reliability() != before) {
                    round.changed().add(schedule);
                }
            }
            if (news) {
                round.writes().add(report(schedule, write.target(), write.value(), write.priority(), failure));
            }
            return null;
        });
        publish(round);
        round.changed().forEach(id -> db.listener.changed(id));
    }

    // ---- writes from the network --------------------------------------------------------------------------------

    /**
     * What a write of List_Of_Object_Property_References makes the schedule write: the members on this server that it
     * did not have before, with the present value. The write policy has to permit each of them, or a client could reach
     * through the schedule what it may not write itself. Empty for any other write, and for a value that is no such
     * list: the write itself then fails.
     */
    List<Remote> newTargets(ObjectIdentifier object, PropertyIdentifier property, BACnetValue value) {
        if (!property.equals(PropertyIdentifier.LIST_OF_OBJECT_PROPERTY_REFERENCES)) {
            return List.of();
        }
        List<DeviceObjectPropertyReference> given;
        try {
            given = ScheduleObject.targets(value);
        } catch (PropertyException e) {
            return List.of(); // the write itself fails in the same way
        }
        return db.locked(() -> {
            if (!(db.objects.get(object) instanceof ScheduleObject s)) {
                return List.of();
            }
            Set<DeviceObjectPropertyReference> had = new LinkedHashSet<>(s.references());
            return given.stream().filter(r -> !had.contains(r) && !s.isRemote(r)).distinct()
                    .map(r -> new Remote(r, s.presentValue(), Priority.of(s.priority()))).toList();
        });
    }

    // ---- the application ----------------------------------------------------------------------------------------

    /** Whether the application changes this property of a Schedule or a Calendar at run time. */
    static boolean isConfiguration(ServedObject o, PropertyIdentifier p) {
        return o instanceof CalendarObject && CalendarObject.isWritable(p)
                || o instanceof ScheduleObject s && ScheduleObject.isWritable(p) && s.properties().contains(p);
    }
}
