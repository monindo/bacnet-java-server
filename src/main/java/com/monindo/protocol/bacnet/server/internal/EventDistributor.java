package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Segmentation;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.Reach;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.tsm.TsmEvents;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Sends the event notifications of the server to the recipients of its Notification Class objects, and what its
 * Notification Forwarder objects pass on.
 *
 * <p>Each recipient has a lane: its notifications leave in order, one confirmed request at a time, at a bounded rate.
 * A recipient that does not answer delays no other one. The notifications that wait are bounded for all lanes
 * together: the oldest goes first. The notifications of other devices have lanes and a bound of their own: a flood of
 * them does not push out an alarm of this server. Each notification that is lost gives a diagnostic event. One lock
 * guards the lanes; the lock order is this one, then the database. Nothing is sent while the lock is held.
 */
final class EventDistributor {

    /** How long a notification waits for the address of its recipient. */
    private static final long ADDRESS_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** A lane that is empty for this long goes, and its rate limiter with it. */
    private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** The same notification does not go out twice in this time: forwarders that name each other make no loop. */
    private static final long REPEAT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_REPEATS = 1_000;

    /** The recipient, whether it wants confirmed notifications, and whether they come from another device. */
    private record LaneKey(Recipient recipient, boolean confirmed, boolean forwarded) {
    }

    /** A notification that did not reach a recipient. {@code peer} is {@code null} when its address is not known. */
    private record Loss(BACnetAddress peer, String detail) {
        static Loss of(DatabaseEvents.Notice notice, Target target, BACnetAddress peer, String why) {
            return new Loss(peer, notice.what() + " not delivered to " + target + ": " + why);
        }
    }

    private record Pending(Lane lane, DatabaseEvents.Notice notice, Target target, long since) {

        Loss lost(BACnetAddress peer, String why) {
            return Loss.of(notice, target, peer, why);
        }

        /** Two notifications with the same content are still two. */
        @Override
        public boolean equals(Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    private static final class Lane {
        final LaneKey key;
        final Deque<Pending> waiting = new ArrayDeque<>();
        final RateLimiter rate;
        /** A thread or a confirmed request owns the lane: only the owner takes from it. */
        boolean owned;
        long lastUse;

        Lane(LaneKey key, int ratePerSecond) {
            this.key = key;
            this.rate = new RateLimiter(ratePerSecond);
        }
    }

    /** What the owner of a lane does next: send {@code pending} to {@code to} ({@code null} for a broadcast). */
    private record Step(Pending pending, BACnetAddress to) {
    }

    private final ObjectDatabase database;
    private final Counters stats;
    private final Diagnostics diagnostics;
    private final DefaultBACnetNode node;
    private final Outbox outbox;
    private final Supplier<CommunicationState> communication;
    private final TsmEvents tsmEvents;
    private final RecipientAddresses addresses;
    private final RecipientBindings bindings;
    private final int maxPending;
    private final int maxPerSecond;
    private final Map<LaneKey, Lane> lanes = new HashMap<>();
    /** Every waiting notification of this server, the oldest first. */
    private final Deque<Pending> order = new ArrayDeque<>();
    /** Every waiting notification of another device, the oldest first. */
    private final Deque<Pending> forwardedOrder = new ArrayDeque<>();
    /** When each of the latest forwarded notifications came in, the oldest first, by the digest of its content. */
    private final Map<String, Long> forwarded = new LinkedHashMap<>();
    private boolean closed;
    /** Before the start, the transitions stay in their objects: nothing can be sent, and a stored state can come. */
    private boolean started;

    EventDistributor(ServerContext context, Outbox outbox, Supplier<CommunicationState> communication,
                     TsmEvents tsmEvents, RecipientAddresses addresses, RecipientBindings bindings) {
        this.database = context.database();
        this.stats = context.stats();
        this.diagnostics = context.diagnostics();
        this.node = context.node();
        this.outbox = outbox;
        this.communication = communication;
        this.tsmEvents = tsmEvents;
        this.addresses = addresses;
        this.bindings = bindings;
        this.maxPending = context.config().limits().maxPendingNotifications();
        this.maxPerSecond = context.config().limits().maxNotificationsPerSecond();
    }

    /** The server runs: sends what its objects found before. */
    void start() {
        synchronized (this) {
            started = true;
        }
        database.events().eventObjects().forEach(e -> objectChanged(e.object()));
    }

    /** The object changed: queues what its new transitions tell, and sends what can go now. */
    void objectChanged(ObjectIdentifier object) {
        List<Lane> ready = new ArrayList<>();
        List<Loss> losses = new ArrayList<>();
        synchronized (this) {
            if (!started) {
                return;
            }
            // Taken under this lock, so that two threads keep the order of the transitions.
            for (DatabaseEvents.Notice notice : database.events().take(object)) {
                enqueue(notice, ready, losses);
            }
        }
        report(losses);
        ready.forEach(this::run);
    }

    /**
     * A notification of another device came in: the Event Log objects get it, and the Notification Forwarder objects
     * pass it on.
     */
    void received(EventMessage message, Reception reception) {
        if (message.initiatingDevice().equals(database.deviceIdentifier())) {
            return; // it comes back, from a forwarder or as a broadcast: it was logged and sent when it occurred
        }
        List<Lane> ready = new ArrayList<>();
        List<Loss> losses = new ArrayList<>();
        synchronized (this) {
            if (!started || closed) {
                return;
            }
            DatabaseEvents.Notice notice = database.events().received(message, reception, port(reception));
            if (!notice.targets().isEmpty()) {
                if (repeated(message, System.nanoTime())) {
                    losses.add(new Loss(null, notice.what() + " not forwarded again: it came twice within 10 s. Two "
                            + "forwarders that send to each other do this"));
                } else {
                    enqueue(notice, ready, losses);
                }
            }
        }
        report(losses);
        ready.forEach(this::run);
    }

    /** The port identifier in Port_Filter: 0, or for a gateway 1 (its own network) or 2 (the virtual network). */
    private int port(Reception reception) {
        return !node.isRouter() ? 0 : reception.network() == 0 ? 1 : 2;
    }

    /** Whether the same notification came in a short time ago. Lock held. */
    private boolean repeated(EventMessage message, long now) {
        forwarded.values().removeIf(since -> now - since > REPEAT_NANOS);
        String digest = message.digest();
        if (forwarded.containsKey(digest)) {
            return true;
        }
        if (forwarded.size() >= MAX_REPEATS) {
            forwarded.remove(forwarded.keySet().iterator().next());
        }
        forwarded.put(digest, now);
        return false;
    }

    private void report(List<Loss> losses) {
        for (Loss loss : losses) {
            diagnostics.emit(Kind.NOTIFICATION_UNDELIVERED, loss.peer(), loss.detail());
        }
    }

    /** Lock held. */
    private void enqueue(DatabaseEvents.Notice notice, List<Lane> ready, List<Loss> losses) {
        if (closed) {
            return;
        }
        String lost = notice.message() == null ? notice.lost()
                : communication.get() != CommunicationState.ENABLED ? "communication is disabled" : null;
        if (notice.message() != null && notice.lost() != null) {
            losses.add(new Loss(null, notice.what() + " not delivered: " + notice.lost()));
            stats.eventNotificationsDropped.increment();
        }
        for (Target target : notice.targets()) {
            if (lost != null) {
                losses.add(Loss.of(notice, target, null, lost));
                stats.eventNotificationsDropped.increment();
            } else if (!returns(notice, target)) {
                enqueue(notice, target, ready, losses);
            }
        }
    }

    /** Whether the target is a broadcast on the network that the notification came from: it would come back. */
    private boolean returns(DatabaseEvents.Notice notice, Target target) {
        return notice.reception() != null && target.recipient() instanceof Recipient.OfAddress a
                && addresses.isBroadcast(a.value()) && addresses.isOn(a.value(), notice.reception());
    }

    private Deque<Pending> order(Lane lane) {
        return lane.key.forwarded() ? forwardedOrder : order;
    }

    /** Lock held. Drops the oldest notification when there is no room. */
    private void enqueue(DatabaseEvents.Notice notice, Target target, List<Lane> ready, List<Loss> losses) {
        Lane lane = lanes.computeIfAbsent(
                new LaneKey(target.recipient(), target.confirmed(), notice.reception() != null),
                k -> new Lane(k, maxPerSecond));
        Deque<Pending> all = order(lane);
        if (all.size() >= maxPending) {
            Pending oldest = all.removeFirst();
            oldest.lane().waiting.removeFirst(); // the oldest of all is the oldest of its lane
            stats.eventNotificationsDropped.increment();
            losses.add(oldest.lost(null, "more than " + maxPending + " notifications wait"));
        }
        Pending p = new Pending(lane, notice, target, System.nanoTime());
        lane.waiting.addLast(p);
        lane.lastUse = p.since();
        all.addLast(p);
        if (!ready.contains(lane)) {
            ready.add(lane);
        }
    }

    /** Sends what the lane holds, unless another owner does it. */
    private void run(Lane lane) {
        synchronized (this) {
            if (lane.owned) {
                return;
            }
            lane.owned = true;
        }
        runOwned(lane);
    }

    private void runOwned(Lane lane) {
        while (true) {
            Step step = next(lane);
            if (step == null) {
                return;
            }
            CompletableFuture<?> answer = send(step);
            if (answer == null) {
                continue;
            }
            if (!answer.isDone()) {
                answer.whenComplete((ack, failure) -> {
                    answered(step, failure);
                    runOwned(lane);
                });
                return;
            }
            answered(step, answer.isCompletedExceptionally() ? answer.exceptionNow() : null);
        }
    }

    /** The next notification to send, or {@code null}: the lane is then free. */
    private Step next(Lane lane) {
        List<Loss> losses = new ArrayList<>();
        boolean ask = false;
        Step step = null;
        long now = System.nanoTime();
        synchronized (this) {
            while (step == null && !lane.waiting.isEmpty()) {
                Pending p = lane.waiting.peekFirst();
                boolean broadcast = lane.key.recipient() instanceof Recipient.OfAddress a
                        && addresses.isBroadcast(a.value());
                BACnetAddress to = broadcast ? null : bindings.address(lane.key.recipient(), now);
                ask = !broadcast;
                if (to == null && !broadcast) {
                    if (now - p.since() < ADDRESS_WAIT_NANOS) {
                        break;
                    }
                    take(p);
                    losses.add(p.lost(null, "no address found"));
                } else if (to != null && hasIt(p.notice(), to)) {
                    take(p);
                } else if (lane.rate.tryAcquire()) {
                    take(p);
                    step = new Step(p, to);
                } else {
                    break; // the periodic work comes back to it
                }
            }
            lane.lastUse = now;
            lane.owned = step != null;
        }
        if (ask && communication.get() == CommunicationState.ENABLED) {
            bindings.ask(lane.key.recipient(), now);
        }
        stats.eventNotificationsDropped.add(losses.size());
        report(losses);
        return step;
    }

    /** Whether the device at {@code to} received the notification itself, because it was a broadcast there. */
    private static boolean hasIt(DatabaseEvents.Notice notice, BACnetAddress to) {
        Reception r = notice.reception();
        return r != null && r.reach() != Reach.UNICAST
                && (r.network() == 0 ? !to.isRemote() : to.isRemote() && to.network() == r.network());
    }

    private void take(Pending p) {
        p.lane().waiting.removeFirst();
        order(p.lane()).remove(p);
    }

    /** Sends one notification; the answer to wait for, or {@code null}. */
    private CompletableFuture<?> send(Step step) {
        Target d = step.pending().target();
        DatabaseEvents.Notice notice = step.pending().notice();
        // Checked again: the server may know its own address only since it started.
        String refused = communication.get() != CommunicationState.ENABLED ? "communication is disabled"
                : addresses.refusal(d.recipient(), d.confirmed(), false);
        if (refused != null) {
            stats.eventNotificationsDropped.increment();
            report(List.of(step.pending().lost(step.to(), refused)));
            return null;
        }
        byte[] params = notice.message().parameters(d.processIdentifier());
        int priority = networkPriority(notice.message().priority());
        stats.eventNotificationsSent.increment();
        if (d.confirmed()) {
            try {
                return node.submit(step.to(), ServiceChoice.CONFIRMED_EVENT_NOTIFICATION, params,
                        DeviceObject.MAX_APDU, Segmentation.UNKNOWN, false, tsmEvents, priority)
                        .toCompletableFuture();
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e); // a lane is never left without an answer
            }
        }
        Apdu apdu = new Apdu.UnconfirmedRequest(ServiceChoice.UNCONFIRMED_EVENT_NOTIFICATION, params);
        if (step.to() != null) {
            outbox.send(step.to(), Frames.unicast(step.to(), false, priority, apdu));
        } else {
            Address a = ((Recipient.OfAddress) d.recipient()).value();
            outbox.sendToLocalNetwork(Frames.broadcast(addresses.isLocal(a) ? -1 : (int) a.networkNumber(), priority,
                    apdu));
        }
        return null;
    }

    private void answered(Step step, Throwable failure) {
        if (failure == null) {
            return;
        }
        stats.eventNotificationsFailed.increment();
        bindings.doubt(step.pending().target().recipient());
        boolean stopping;
        synchronized (this) {
            stopping = closed;
        }
        if (!stopping) {
            report(List.of(step.pending().lost(step.to(), "not acknowledged (" + failure.getMessage() + ")")));
        }
    }

    /** The network priority of an event priority: 0-63 life safety, 64-127 critical, 128-191 urgent, else normal. */
    static int networkPriority(int eventPriority) {
        return 3 - eventPriority / 64;
    }

    /** An address was learned: the notifications that waited for it leave. */
    void addressLearned() {
        lanesInUse().forEach(this::run);
    }

    /** Periodic work: notifications that waited for the rate or for an address, and idle lanes. */
    void sweep() {
        long now = System.nanoTime();
        lanesInUse().forEach(this::run);
        synchronized (this) {
            lanes.values().removeIf(l -> !l.owned && l.waiting.isEmpty() && now - l.lastUse > IDLE_NANOS);
        }
        bindings.sweep(now);
    }

    private synchronized List<Lane> lanesInUse() {
        return lanes.values().stream().filter(l -> !l.owned && !l.waiting.isEmpty()).toList();
    }

    /** Drops what waits; nothing is sent any more. */
    synchronized void close() {
        closed = true;
        order.clear();
        forwardedOrder.clear();
        lanes.values().forEach(l -> l.waiting.clear());
    }

    /** For tests: the notifications that wait. */
    synchronized int pending() {
        return order.size() + forwardedOrder.size();
    }
}
