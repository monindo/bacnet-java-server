package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.DeviceManagementCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The time master: sends TimeSynchronization and UTCTimeSynchronization to the recipients in the Device object.
 *
 * <p>A round puts each recipient in the list of those that wait, once. A recipient leaves it when its message is sent, or
 * after {@link #WAIT_NANOS} without an address. The time in a message is the time when it leaves. What waits is bounded by
 * the two lists of the Device object. One lock guards the state; the lock order is this one, then the database. Nothing is
 * sent while the lock is held.
 */
final class TimeSynchronizer {

    /** How long a recipient waits for its address: less than the shortest interval, and enough for 100 questions. */
    static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int NORMAL_PRIORITY = 0;

    /** A recipient in one of the two lists. */
    private record Key(Recipient recipient, boolean utc) {
        String text() {
            return service() + " to " + Target.text(recipient);
        }

        String service() {
            return ServiceChoice.unconfirmedName(choice());
        }

        int choice() {
            return utc ? ServiceChoice.UTC_TIME_SYNCHRONIZATION : ServiceChoice.TIME_SYNCHRONIZATION;
        }
    }

    /** A message that can leave; {@code to} is {@code null} for a broadcast. */
    private record Step(Key key, BACnetAddress to) {
    }

    private final ObjectDatabase database;
    private final Clock clock;
    private final Counters stats;
    private final Diagnostics diagnostics;
    private final Outbox outbox;
    private final Supplier<CommunicationState> communication;
    private final RecipientAddresses addresses;
    private final RecipientBindings bindings;
    private final SynchronizationTimer timer = new SynchronizationTimer();
    /** The recipients that wait, with the time when their round began. */
    private final Map<Key, Long> waiting = new LinkedHashMap<>();
    /** Why the last message to a recipient did not leave, as it was reported. */
    private final Map<Key, String> reported = new HashMap<>();
    private boolean started;
    private boolean closed;

    TimeSynchronizer(ServerContext context, Outbox outbox, Supplier<CommunicationState> communication,
                     RecipientAddresses addresses, RecipientBindings bindings) {
        this.database = context.database();
        this.clock = context.config().clock();
        this.stats = context.stats();
        this.diagnostics = context.diagnostics();
        this.outbox = outbox;
        this.communication = communication;
        this.addresses = addresses;
        this.bindings = bindings;
    }

    void start() {
        synchronized (this) {
            started = true;
        }
        run();
    }

    /** Periodic work: starts a round that is due, and goes on with the recipients that wait. */
    void run() {
        TimeMasterSettings.Values settings = database.timeMaster();
        if (settings == null) {
            return;
        }
        synchronized (this) {
            if (!started || closed) {
                return;
            }
            if (timer.due(settings, clock.instant(), clock.getZone(), database.nanoTime())) {
                enqueue(settings);
            }
        }
        flush(settings);
    }

    /** One round now, for the application. The periodic rounds do not change. */
    void sendNow() {
        TimeMasterSettings.Values settings = database.timeMaster();
        if (settings == null) {
            throw new IllegalStateException("this server has no timeMaster(..)");
        }
        synchronized (this) {
            if (!started || closed) {
                return;
            }
            enqueue(settings);
        }
        flush(settings);
    }

    /** An address was learned: what waited for it leaves. */
    void addressLearned() {
        TimeMasterSettings.Values settings = database.timeMaster();
        if (settings != null) {
            flush(settings);
        }
    }

    /** Lock held. */
    private void enqueue(TimeMasterSettings.Values settings) {
        long now = database.nanoTime();
        for (boolean utc : new boolean[] {false, true}) {
            settings.recipients(utc).forEach(r -> waiting.put(new Key(r, utc), now));
        }
        reported.keySet().removeIf(k -> !settings.recipients(k.utc()).contains(k.recipient()));
    }

    private void flush(TimeMasterSettings.Values settings) {
        List<Step> steps = new ArrayList<>();
        Map<Key, String> failures = new LinkedHashMap<>();
        List<Recipient> ask = new ArrayList<>();
        boolean enabled = communication.get() == CommunicationState.ENABLED;
        long now = System.nanoTime();
        synchronized (this) {
            if (closed) {
                return;
            }
            long age = database.nanoTime();
            for (Iterator<Map.Entry<Key, Long>> i = waiting.entrySet().iterator(); i.hasNext();) {
                Map.Entry<Key, Long> e = i.next();
                Key key = e.getKey();
                if (!settings.recipients(key.utc()).contains(key.recipient())) {
                    i.remove(); // taken out of the list meanwhile
                    continue;
                }
                boolean broadcast = addresses.isBroadcast(key.recipient());
                // Checked again: the server may know its own address only since it started.
                String refused = !enabled ? "communication is disabled"
                        : broadcast ? null : addresses.refusal(key.recipient(), false, true);
                BACnetAddress to = refused != null || broadcast ? null : bindings.address(key.recipient(), now);
                if (refused != null) {
                    failures.put(key, refused);
                } else if (broadcast || to != null) {
                    steps.add(new Step(key, to));
                } else if (age - e.getValue() < WAIT_NANOS) {
                    ask.add(key.recipient());
                    continue;
                } else {
                    failures.put(key, "no address found");
                }
                i.remove();
            }
            steps.forEach(s -> reported.remove(s.key()));
            stats.timeSynchronizationsFailed.add(failures.size());
            failures.entrySet().removeIf(f -> f.getValue().equals(reported.put(f.getKey(), f.getValue())));
        }
        ask.forEach(r -> bindings.ask(r, now));
        steps.forEach(this::send);
        failures.forEach((key, why) -> diagnostics.emit(Kind.TIME_SYNCHRONIZATION_UNDELIVERED, null, key.text() + ": "
                + why));
    }

    private void send(Step step) {
        Instant now = clock.instant();
        ZoneId zone = step.key().utc() ? ZoneOffset.UTC : clock.getZone();
        LocalDateTime time = LocalDateTime.ofInstant(now, zone);
        Apdu apdu = new Apdu.UnconfirmedRequest(step.key().choice(),
                DeviceManagementCodec.encodeTimeSynchronization(ServerValues.date(time), ServerValues.time(time)));
        if (step.to() != null) {
            outbox.send(step.to(), Frames.unicast(step.to(), false, apdu));
        } else {
            Address a = ((Recipient.OfAddress) step.key().recipient()).value();
            outbox.sendToLocalNetwork(Frames.broadcast(addresses.isLocal(a) ? -1 : (int) a.networkNumber(),
                    NORMAL_PRIORITY, apdu));
        }
        stats.timeSynchronizationsSent.increment();
    }

    /** Drops what waits; nothing is sent any more. */
    synchronized void close() {
        closed = true;
        waiting.clear();
    }

    /** For tests: the recipients that wait for an address. */
    synchronized int pending() {
        return waiting.size();
    }
}
