package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetRejectException;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.Segmentation;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.tsm.TsmEvents;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Writes the members of the Schedule objects that are on other devices, with WriteProperty.
 *
 * <p>Each member has at most one write under way. A newer value replaces the one that waits: a member never gets an
 * old value after a new one. A member whose device is not found or does not answer is tried again every minute, until
 * it has the value; a member that refuses the value waits for the next one. No request thread and no timer waits for
 * an answer. One lock guards the writes; the lock order is this one, then the database. Nothing is sent while the lock
 * is held.
 */
final class ScheduledWriter {

    private static final long ADDRESS_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_IN_FLIGHT = 16;
    private static final int CAPACITY = DeviceObject.MAX_APDU;

    private record Key(ObjectIdentifier schedule, DeviceObjectPropertyReference target) {
    }

    private static final class Entry {
        final Key key;
        /** The value to write; {@code null} when the one under way is the last. */
        DatabaseSchedules.Remote waiting;
        boolean inFlight;
        /** When the entry may be tried, and since when it waits for an address. */
        long notBefore;

        Entry(Key key) {
            this.key = key;
        }
    }

    private record Step(Entry entry, DatabaseSchedules.Remote write, BACnetAddress to) {
    }

    private record Lost(Key key, DatabaseSchedules.Remote write) {
    }

    private final DatabaseSchedules schedules;
    private final DefaultBACnetNode node;
    private final Supplier<CommunicationState> communication;
    private final TsmEvents tsmEvents;
    private final RecipientBindings bindings;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private int inFlight;
    private boolean closed;

    ScheduledWriter(ServerContext context, Supplier<CommunicationState> communication, TsmEvents tsmEvents,
                    RecipientBindings bindings) {
        this.schedules = context.database().schedules();
        this.node = context.node();
        this.communication = communication;
        this.tsmEvents = tsmEvents;
        this.bindings = bindings;
    }

    /** A schedule changed, or went: takes its new writes over, and forgets the members that it does not have now. */
    void objectChanged(ObjectIdentifier object) {
        if (!object.type().equals(ObjectType.SCHEDULE)) {
            return;
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            // Taken under this lock, so that two threads keep the order of the values.
            Set<DeviceObjectPropertyReference> now = schedules.remoteTargets(object);
            entries.values().removeIf(e -> e.key.schedule().equals(object) && !now.contains(e.key.target())
                    && forget(e));
            for (DatabaseSchedules.Remote write : schedules.takeRemote(object)) {
                Entry e = entries.computeIfAbsent(new Key(object, write.target()), Entry::new);
                e.waiting = write;
                e.notBefore = System.nanoTime();
            }
        }
        run();
    }

    /** Drops what waits; {@code true} when nothing is under way either. */
    private static boolean forget(Entry e) {
        e.waiting = null;
        return !e.inFlight;
    }

    /** Sends what can go now. */
    void run() {
        if (communication.get() != CommunicationState.ENABLED) {
            return; // it waits: the members get the value once communication is enabled
        }
        long now = System.nanoTime();
        List<Step> steps = new ArrayList<>();
        List<Lost> lost = new ArrayList<>();
        List<Recipient> unknown = new ArrayList<>();
        synchronized (this) {
            for (Entry e : entries.values()) {
                if (closed || inFlight >= MAX_IN_FLIGHT) {
                    break;
                }
                if (e.waiting == null || e.inFlight || now - e.notBefore < 0) {
                    continue;
                }
                Recipient device = device(e.key);
                BACnetAddress to = bindings.address(device, now);
                unknown.add(device); // asks when there is no address, or an old one
                if (to != null) {
                    e.inFlight = true;
                    inFlight++;
                    steps.add(new Step(e, e.waiting, to));
                    e.waiting = null;
                } else if (now - e.notBefore >= ADDRESS_WAIT_NANOS) {
                    lost.add(new Lost(e.key, e.waiting));
                    e.notBefore = now + RETRY_NANOS;
                }
            }
        }
        unknown.stream().distinct().forEach(d -> bindings.ask(d, now));
        for (Lost l : lost) {
            schedules.outcome(l.key().schedule(), l.write(), new ScheduleObject.Failure(false,
                    "no address found for device " + instance(l.key())));
        }
        for (Step step : steps) {
            send(step).whenComplete((ack, failure) -> answered(step, failure));
        }
    }

    private static Recipient device(Key key) {
        return new Recipient.OfDevice(key.target().deviceIdentifier().orElseThrow());
    }

    private static int instance(Key key) {
        return key.target().deviceIdentifier().orElseThrow().instance();
    }

    private CompletableFuture<?> send(Step step) {
        DeviceObjectPropertyReference t = step.write().target();
        PropertyReference ref = t.propertyArrayIndex().map(i -> PropertyReference.of(t.propertyIdentifier(), i))
                .orElseGet(() -> PropertyReference.of(t.propertyIdentifier()));
        try {
            byte[] params = PropertyCodec.encodeWriteProperty(t.objectIdentifier(), ref, step.write().value(),
                    step.write().priority(), CAPACITY);
            return node.submit(step.to(), ServiceChoice.WRITE_PROPERTY, params, DeviceObject.MAX_APDU,
                    Segmentation.UNKNOWN, false, tsmEvents);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e); // an entry is never left under way
        }
    }

    private void answered(Step step, Throwable failure) {
        Key key = step.entry().key;
        boolean answered = failure instanceof BACnetErrorException || failure instanceof BACnetRejectException;
        boolean member;
        synchronized (this) {
            inFlight--;
            step.entry().inFlight = false;
            if (closed) {
                return;
            }
            member = schedules.remoteTargets(key.schedule()).contains(key.target());
            if (step.entry().waiting == null) {
                if (failure == null || answered || !member) {
                    entries.remove(key, step.entry());
                } else {
                    step.entry().waiting = step.write();
                    step.entry().notBefore = System.nanoTime() + RETRY_NANOS;
                }
            }
        }
        if (failure != null && !answered) {
            bindings.doubt(device(key));
        }
        if (member) {
            schedules.outcome(key.schedule(), step.write(), failure == null ? null
                    : new ScheduleObject.Failure(answered, answered ? String.valueOf(failure.getMessage())
                            : "no result from device " + instance(key) + " (" + failure.getMessage() + ")"));
        }
        run(); // the next one, or a value that came meanwhile
    }

    /** Drops what waits; nothing is written any more. */
    synchronized void close() {
        closed = true;
        entries.clear();
    }

    /** For tests: the members that wait for a write or for its answer. */
    synchronized int pending() {
        return entries.size();
    }
}
