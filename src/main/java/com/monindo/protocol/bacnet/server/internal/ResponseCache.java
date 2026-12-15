package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Recent confirmed requests and their answers, so that a retransmitted request (same peer, invoke id, service and
 * parameters within the window) is answered again without executing it twice: a retransmitted
 * WriteProperty must not command twice. Bounded: the oldest entry is evicted. Entries older than the window are
 * purged by {@link #sweep(long)} and on each new request. A request's parameters can carry a password
 * (DeviceCommunicationControl, ReinitializeDevice): they are overwritten whenever an entry leaves the cache, so a
 * password stays in memory at most for the window plus one sweep. Thread-safe.
 */
final class ResponseCache {

    /** What to do with a request. */
    enum Verdict {
        /** Not seen: execute it. */
        NEW,
        /** Seen and still executing (or being sent in segments): ignore the retransmission. */
        IN_PROGRESS,
        /** Seen and answered: send {@link Lookup#answer()} again. */
        REPLAY,
        /**
         * Seen, and its ComplexACK did not fit one APDU: answered in segments, which are not kept, or refused with an
         * Abort that depends on the request's header. The request must not be executed again, so it is refused with
         * the Abort a fresh execution would give, for the header the duplicate carries, for
         * {@link Lookup#segmentedLength()} octets of ComplexACK parameters. Only reported once the segmented send has
         * ended (the caller checks that first).
         */
        SEGMENTED
    }

    /**
     * The verdict and, for {@link Verdict#REPLAY}, the answer to send again; {@code error} says that the answer is a
     * Reject or an Abort, so the replay is held to the error-reply rate rather than the request rate;
     * for {@link Verdict#SEGMENTED}, {@code segmentedLength} is the length of the segmented answer's parameters.
     */
    record Lookup(Verdict verdict, byte[] answer, boolean error, int segmentedLength) {

        static Lookup of(Verdict verdict) {
            return new Lookup(verdict, null, false, -1);
        }
    }

    private record Key(BACnetAddress peer, int invokeId) {
    }

    private static final class Slot {
        final int service;
        final byte[] parameters;
        final long created;
        boolean done;
        byte[] answer;
        boolean error;
        int segmentedLength = -1;

        Slot(int service, byte[] parameters, long created) {
            this.service = service;
            this.parameters = parameters;
            this.created = created;
        }
    }

    private final Object lock = new Object();
    private final int capacity;
    private final long windowNanos;
    private final Map<Key, Slot> entries = new LinkedHashMap<>();

    ResponseCache(int capacity, long windowNanos) {
        this.capacity = capacity;
        this.windowNanos = windowNanos;
    }

    /** Classifies a request and, when it is new, records it as in progress. */
    Lookup check(BACnetAddress peer, int invokeId, int service, byte[] parameters, long now) {
        return check(peer, invokeId, service, parameters, now, false);
    }

    /**
     * As {@link #check(BACnetAddress, int, int, byte[], long)}. With {@code repeatSegmented}, a duplicate that would
     * get {@link Verdict#SEGMENTED} is new instead: it is recorded as in progress again, so that its own
     * retransmissions are ignored until it is answered. The caller sets it only for a request that is safe to execute
     * twice.
     */
    Lookup check(BACnetAddress peer, int invokeId, int service, byte[] parameters, long now,
                 boolean repeatSegmented) {
        if (capacity == 0) {
            return Lookup.of(Verdict.NEW);
        }
        Key key = new Key(peer, invokeId);
        synchronized (lock) {
            Slot e = entries.get(key);
            if (e != null && e.service == service && now - e.created < windowNanos
                    && Arrays.equals(e.parameters, parameters)) {
                boolean segmented = e.done && e.segmentedLength >= 0;
                if (segmented && !repeatSegmented) {
                    return new Lookup(Verdict.SEGMENTED, null, false, e.segmentedLength);
                }
                if (!segmented) {
                    if (!e.done || e.answer == null) {
                        return Lookup.of(Verdict.IN_PROGRESS);
                    }
                    return new Lookup(Verdict.REPLAY, e.answer, e.error, -1);
                }
            }
            wipe(entries.remove(key)); // re-insert so that the newest entries are evicted last
            purge(now);
            entries.put(key, new Slot(service, parameters.clone(), now));
            if (entries.size() > capacity) {
                Iterator<Slot> eldest = entries.values().iterator();
                wipe(eldest.next());
                eldest.remove();
            }
            return Lookup.of(Verdict.NEW);
        }
    }

    /** Whether this request is still the one its peer waits for under this invoke id, within the window. */
    boolean awaiting(BACnetAddress peer, int invokeId, int service, byte[] parameters, long now) {
        if (capacity == 0) {
            return true;
        }
        synchronized (lock) {
            Slot e = entries.get(new Key(peer, invokeId));
            return e != null && !e.done && e.service == service && now - e.created < windowNanos
                    && Arrays.equals(e.parameters, parameters);
        }
    }

    /** Records the answer datagram; {@code error} when it is a Reject or an Abort. */
    void complete(BACnetAddress peer, int invokeId, byte[] answer, boolean error) {
        if (capacity == 0) {
            return;
        }
        synchronized (lock) {
            Slot e = entries.get(new Key(peer, invokeId));
            if (e != null) {
                e.done = true;
                e.answer = answer;
                e.error = error;
            }
        }
    }

    /**
     * Records that the request's answer, {@code length} octets of ComplexACK parameters, did not fit one APDU: it was
     * sent in segments, which are not kept, or refused with a header-dependent Abort. A later duplicate gets
     * {@link Verdict#SEGMENTED}.
     */
    void completeSegmented(BACnetAddress peer, int invokeId, int length) {
        if (capacity == 0) {
            return;
        }
        synchronized (lock) {
            Slot e = entries.get(new Key(peer, invokeId));
            if (e != null) {
                e.done = true;
                e.answer = null;
                e.segmentedLength = length;
            }
        }
    }

    /** Forgets a request that was not executed (dropped by a bound), so its retransmission is executed. */
    void forget(BACnetAddress peer, int invokeId) {
        synchronized (lock) {
            wipe(entries.remove(new Key(peer, invokeId)));
        }
    }

    /** Removes (and overwrites) the entries older than the window. Called periodically. */
    void sweep(long now) {
        synchronized (lock) {
            purge(now);
        }
    }

    /** Overwrites every entry and empties the cache (server closed). */
    void clear() {
        synchronized (lock) {
            entries.values().forEach(ResponseCache::wipe);
            entries.clear();
        }
    }

    /**
     * Entries are kept in creation order (a new request is re-inserted at the end), so the expired ones are at the
     * head. Caller holds the lock.
     */
    private void purge(long now) {
        Iterator<Slot> it = entries.values().iterator();
        while (it.hasNext()) {
            Slot e = it.next();
            if (now - e.created < windowNanos) {
                return;
            }
            wipe(e);
            it.remove();
        }
    }

    private static void wipe(Slot e) {
        if (e != null) {
            Arrays.fill(e.parameters, (byte) 0);
        }
    }

    int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    /** Test hook: the cache's own copies of the request parameters (not copies of them), oldest first. */
    java.util.List<byte[]> heldParameters() {
        synchronized (lock) {
            java.util.List<byte[]> held = new java.util.ArrayList<>(entries.size());
            entries.values().forEach(e -> held.add(e.parameters));
            return held;
        }
    }
}
