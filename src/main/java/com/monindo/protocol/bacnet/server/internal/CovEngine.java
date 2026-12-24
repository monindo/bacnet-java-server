package com.monindo.protocol.bacnet.server.internal;

import java.util.Set;
import java.util.HashSet;
import com.monindo.protocol.bacnet.type.SubscribeCOVPropertyMultipleRequest;
import com.monindo.protocol.bacnet.type.COVSubscriptionSpecification;
import com.monindo.protocol.bacnet.type.COVReference;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.apdu.CovCodec.SubscribeRequest;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * COV subscriptions of the server: bounded in total and per subscriber address, with a lifetime
 * limit. Change detection compares the monitored value (with COV_Increment for REAL values) and Status_Flags with what
 * was last notified; notifications go out through a {@link Notifier}. Thread-safe; lock order is engine, then
 * database.
 */
final class CovEngine {

    /** Sends one notification. */
    interface Notifier {
        void notify(BACnetAddress subscriber, boolean confirmed, long processId, ObjectIdentifier object,
                    long timeRemaining, List<PropertyValue> values);

        /** The notification of a subscription made with SubscribeCOVPropertyMultiple. */
        default void notifyMultiple(BACnetAddress subscriber, boolean confirmed, long processId,
                                    ObjectIdentifier object, long timeRemaining, List<PropertyValue> values,
                                    boolean timestamped) {
            notify(subscriber, confirmed, processId, object, timeRemaining, values);
        }
    }

    private record Key(BACnetAddress subscriber, long processId, ObjectIdentifier object, PropertyReference property,
                       boolean multiple) {
    }

    private static final class Subscription {
        final Key key;
        boolean confirmed;
        /** Expiry in {@link #clock} nanoseconds, or {@code Long.MIN_VALUE} for an indefinite subscription. */
        long expiresAt;
        Float covIncrement;
        boolean timestamped;
        BACnetValue lastValue;
        BACnetValue.BitString lastFlags;

        Subscription(Key key) {
            this.key = key;
        }

        boolean indefinite() {
            return expiresAt == Long.MIN_VALUE;
        }
    }

    private final Object lock = new Object();
    /** Held around taking a snapshot and sending it, so a subscriber never gets an older value after a newer one. */
    private final Object order = new Object();
    private final Map<Key, Subscription> subscriptions = new LinkedHashMap<>();
    private final Map<Object, Integer> perPeer = new HashMap<>();
    private final ObjectDatabase database;
    private final ServerLimits limits;
    private final Notifier notifier;
    private final LongSupplier clock;

    CovEngine(ObjectDatabase database, ServerLimits limits, Notifier notifier, LongSupplier nanoClock) {
        this.database = database;
        this.limits = limits;
        this.notifier = notifier;
        this.clock = nanoClock;
    }

    int active() {
        synchronized (lock) {
            return subscriptions.size();
        }
    }

    /**
     * Executes SubscribeCOV or SubscribeCOVProperty from {@code subscriber}.
     *
     * @return {@code null} on success (answer SimpleACK, then call {@link #sendInitial}), or the error to answer
     */
    BACnetError subscribe(BACnetAddress subscriber, SubscribeRequest req) {
        ObjectIdentifier object;
        try {
            object = database.checkCovTarget(req.object(), req.property());
        } catch (PropertyException e) {
            if (req.cancellation() && e.error().errorCode().equals(ErrorCode.UNKNOWN_OBJECT)) {
                // Cancelling what does not exist still succeeds.
                return null;
            }
            return e.error();
        }
        Key key = new Key(subscriber, req.processId(), object, req.property(), false);
        synchronized (lock) {
            if (req.cancellation()) {
                Subscription removed = subscriptions.remove(key);
                if (removed != null) {
                    release(subscriber);
                }
                return null;
            }
            long lifetime = req.lifetime() < 0 ? 0 : req.lifetime(); // absent = indefinite (SubscribeCOV only)
            if (req.property() != null && lifetime == 0) {
                // SubscribeCOVProperty does not allow an indefinite lifetime.
                return new BACnetError(ErrorClass.SERVICES, ErrorCode.VALUE_OUT_OF_RANGE);
            }
            if (lifetime > limits.maxCovLifetime().toSeconds()) {
                return new BACnetError(ErrorClass.SERVICES, ErrorCode.VALUE_OUT_OF_RANGE);
            }
            if (req.covIncrement() != null && (!Float.isFinite(req.covIncrement()) || req.covIncrement() < 0)) {
                return new BACnetError(ErrorClass.SERVICES, ErrorCode.VALUE_OUT_OF_RANGE);
            }
            Subscription s = subscriptions.get(key);
            if (s == null) {
                Object ip = peerKey(subscriber);
                if (subscriptions.size() >= limits.maxCovSubscriptions()
                        || perPeer.getOrDefault(ip, 0) >= limits.maxCovSubscriptionsPerPeer()) {
                    return new BACnetError(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_ADD_LIST_ELEMENT);
                }
                s = new Subscription(key);
                subscriptions.put(key, s);
                perPeer.merge(ip, 1, Integer::sum);
            }
            // A new subscription or a renewal: parameters replaced, lifetime restarted.
            s.confirmed = Boolean.TRUE.equals(req.confirmed());
            s.expiresAt = lifetime == 0 ? Long.MIN_VALUE : clock.getAsLong() + lifetime * 1_000_000_000L;
            s.covIncrement = req.covIncrement();
            return null;
        }
    }

    /** The first reference of a SubscribeCOVPropertyMultiple that was refused, with the reason. */
    record Refusal(ObjectIdentifier object, PropertyReference property, BACnetError error) {
    }

    /**
     * Executes SubscribeCOVPropertyMultiple: every reference is subscribed, or none. A request without lifetime and
     * without notification type cancels the references it names, or all of them when it names none.
     *
     * @return {@code null} on success (answer SimpleACK, then call {@link #sendInitialMultiple})
     */
    Refusal subscribeMultiple(BACnetAddress subscriber, SubscribeCOVPropertyMultipleRequest req) {
        long processId = req.subscriberProcessIdentifier();
        boolean cancellation = req.lifetime().isEmpty() && req.issueConfirmedNotifications().isEmpty();
        long lifetime = req.lifetime().orElse(0L);
        synchronized (lock) {
            if (cancellation) {
                Set<Key> named = new HashSet<>(keys(subscriber, req));
                Iterator<Subscription> it = subscriptions.values().iterator();
                while (it.hasNext()) {
                    Key k = it.next().key;
                    if (k.multiple() && k.subscriber().equals(subscriber) && k.processId() == processId
                            && (req.listOfCovSubscriptionSpecifications().isEmpty() || named.contains(k))) {
                        it.remove();
                        release(subscriber);
                    }
                }
                return null;
            }
            Map<Key, COVReference> wanted = new LinkedHashMap<>();
            for (COVSubscriptionSpecification spec : req.listOfCovSubscriptionSpecifications()) {
                for (COVReference reference : spec.listOfCovReferences()) {
                    PropertyReference property = reference.monitoredProperty();
                    ObjectIdentifier object;
                    try {
                        object = database.checkCovTarget(spec.monitoredObjectIdentifier(), property);
                    } catch (PropertyException e) {
                        return new Refusal(spec.monitoredObjectIdentifier(), property, e.error());
                    }
                    Float increment = reference.covIncrement().orElse(null);
                    if (lifetime <= 0 || lifetime > limits.maxCovLifetime().toSeconds()
                            || increment != null && (!Float.isFinite(increment) || increment < 0)) {
                        return new Refusal(object, property,
                                new BACnetError(ErrorClass.SERVICES, ErrorCode.VALUE_OUT_OF_RANGE));
                    }
                    wanted.put(new Key(subscriber, processId, object, property, true), reference);
                }
            }
            Object ip = peerKey(subscriber);
            long added = wanted.keySet().stream().filter(k -> !subscriptions.containsKey(k)).count();
            if (added > 0 && (subscriptions.size() + added > limits.maxCovSubscriptions()
                    || perPeer.getOrDefault(ip, 0) + added > limits.maxCovSubscriptionsPerPeer())) {
                Key first = wanted.keySet().iterator().next();
                return new Refusal(first.object(), first.property(),
                        new BACnetError(ErrorClass.RESOURCES, ErrorCode.NO_SPACE_TO_ADD_LIST_ELEMENT));
            }
            wanted.forEach((key, reference) -> {
                Subscription s = subscriptions.get(key);
                if (s == null) {
                    s = new Subscription(key);
                    subscriptions.put(key, s);
                    perPeer.merge(ip, 1, Integer::sum);
                }
                s.confirmed = req.issueConfirmedNotifications().orElse(false);
                s.expiresAt = clock.getAsLong() + lifetime * 1_000_000_000L;
                s.covIncrement = reference.covIncrement().orElse(null);
                s.timestamped = reference.timestamped();
            });
            return null;
        }
    }

    private List<Key> keys(BACnetAddress subscriber, SubscribeCOVPropertyMultipleRequest req) {
        List<Key> keys = new ArrayList<>();
        for (COVSubscriptionSpecification spec : req.listOfCovSubscriptionSpecifications()) {
            ObjectIdentifier object = database.resolve(spec.monitoredObjectIdentifier());
            for (COVReference reference : spec.listOfCovReferences()) {
                keys.add(new Key(subscriber, req.subscriberProcessIdentifier(), object, reference.monitoredProperty(),
                        true));
            }
        }
        return keys;
    }

    /** Sends the initial notifications of a multiple subscription just accepted. */
    void sendInitialMultiple(BACnetAddress subscriber, SubscribeCOVPropertyMultipleRequest req) {
        synchronized (order) {
            List<Runnable> sends = new ArrayList<>();
            synchronized (lock) {
                for (Key key : keys(subscriber, req)) {
                    Subscription s = subscriptions.get(key);
                    if (s != null) {
                        prepare(s, true, sends);
                    }
                }
            }
            sends.forEach(Runnable::run);
        }
    }

    /** The per-peer limit key: the IP address, the VMAC on BACnet/SC or the MAC on a data link. */
    private static Object peerKey(BACnetAddress a) {
        if (a.socketAddress() != null) {
            return a.socketAddress().getAddress();
        }
        byte[] mac = a.isSecureConnect() ? a.vmac() : a.linkMac();
        return java.util.HexFormat.of().formatHex(mac);
    }

    private void release(BACnetAddress subscriber) {
        Object ip = peerKey(subscriber);
        perPeer.computeIfPresent(ip, (k, n) -> n <= 1 ? null : n - 1);
    }

    /** Sends the initial notification of a subscription just accepted. */
    void sendInitial(BACnetAddress subscriber, SubscribeRequest req) {
        synchronized (order) {
            ObjectIdentifier object = database.resolve(req.object());
            Key key = new Key(subscriber, req.processId(), object, req.property(), false);
            List<Runnable> sends = new ArrayList<>(1);
            synchronized (lock) {
                Subscription s = subscriptions.get(key);
                if (s != null) {
                    prepare(s, true, sends);
                }
            }
            sends.forEach(Runnable::run);
        }
    }

    /** Called after an object changed: notifies every subscription whose change criteria are met. */
    void objectChanged(ObjectIdentifier object) {
        synchronized (order) {
            List<Runnable> sends = new ArrayList<>();
            synchronized (lock) {
                for (Subscription s : subscriptions.values()) {
                    if (s.key.object().equals(object)) {
                        prepare(s, false, sends);
                    }
                }
            }
            sends.forEach(Runnable::run);
        }
    }

    /** Drops every subscription to a removed object. */
    void objectRemoved(ObjectIdentifier object) {
        synchronized (lock) {
            Iterator<Subscription> it = subscriptions.values().iterator();
            while (it.hasNext()) {
                Subscription s = it.next();
                if (s.key.object().equals(object)) {
                    it.remove();
                    release(s.key.subscriber());
                }
            }
        }
    }

    /** Removes expired subscriptions; returns how many. */
    int sweep() {
        long now = clock.getAsLong();
        int removed = 0;
        synchronized (lock) {
            Iterator<Subscription> it = subscriptions.values().iterator();
            while (it.hasNext()) {
                Subscription s = it.next();
                if (!s.indefinite() && now - s.expiresAt >= 0) {
                    it.remove();
                    release(s.key.subscriber());
                    removed++;
                }
            }
        }
        return removed;
    }

    void clear() {
        synchronized (lock) {
            subscriptions.clear();
            perPeer.clear();
        }
    }

    /** Builds the notification of {@code s} if {@code force} or its value or flags changed enough. Lock held. */
    private void prepare(Subscription s, boolean force, List<Runnable> sends) {
        ObjectDatabase.CovSnapshot snap = database.covSnapshot(s.key.object(), s.key.property());
        if (snap == null) {
            return;
        }
        if (!force && !changed(s, snap)) {
            return;
        }
        s.lastValue = snap.value();
        s.lastFlags = snap.statusFlags();
        long remaining = 0;
        if (!s.indefinite()) {
            long nanos = s.expiresAt - clock.getAsLong();
            remaining = Math.max(0, (nanos + 999_999_999L) / 1_000_000_000L);
        }
        PropertyReference monitored = s.key.property() != null ? s.key.property()
                : PropertyReference.of(PropertyIdentifier.PRESENT_VALUE);
        List<PropertyValue> values = new ArrayList<>(2);
        values.add(PropertyValue.of(monitored, snap.value()));
        if (!monitored.property().equals(PropertyIdentifier.STATUS_FLAGS)) {
            values.add(PropertyValue.of(PropertyReference.of(PropertyIdentifier.STATUS_FLAGS), snap.statusFlags()));
        }
        BACnetAddress to = s.key.subscriber();
        boolean confirmed = s.confirmed;
        long pid = s.key.processId();
        ObjectIdentifier object = s.key.object();
        long time = remaining;
        if (s.key.multiple()) {
            boolean timestamped = s.timestamped;
            sends.add(() -> notifier.notifyMultiple(to, confirmed, pid, object, time, values, timestamped));
        } else {
            sends.add(() -> notifier.notify(to, confirmed, pid, object, time, values));
        }
    }

    /** REAL beyond the increment, any other change, or a Status_Flags change. */
    private static boolean changed(Subscription s, ObjectDatabase.CovSnapshot snap) {
        if (!Objects.equals(s.lastFlags, snap.statusFlags())) {
            return true;
        }
        BACnetValue last = s.lastValue;
        BACnetValue now = snap.value();
        if (last instanceof BACnetValue.Real a && now instanceof BACnetValue.Real b) {
            return beyond(a.value(), b.value(), s.covIncrement != null ? s.covIncrement : snap.covIncrement());
        }
        return !Objects.equals(last, now);
    }

    /** Whether a REAL changed by the increment. A value that stays NaN or infinite did not change. */
    static boolean beyond(float last, float now, float increment) {
        return Float.compare(last, now) != 0 && (increment <= 0 || !(Math.abs(now - last) < increment));
    }
}
