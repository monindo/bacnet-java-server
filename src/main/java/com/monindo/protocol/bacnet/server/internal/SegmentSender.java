package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.AbortReason;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Sends segmented ComplexACKs. Segment 0 goes out alone
 * and the sender waits for its Segment-ACK, which carries the requester's window (the rule that
 * works with every segmenting peer we tested). Then up to that window of segments at a time, the window never larger than proposed.
 * A missing Segment-ACK retransmits the window up to the retry count, then the transaction is aborted.
 * A negative Segment-ACK retransmits from the segment after the one it names.
 * A Segment-ACK that acknowledges no new segment is a duplicate, positive or negative. It sends nothing, and the
 * retries and the timer stay as they are. So the segments sent for one window are bounded, whatever the requester
 * sends.
 * Transactions are bounded in total and per peer. Thread-safe.
 */
final class SegmentSender {

    /** Sends one datagram to a peer. */
    interface Output {
        void send(BACnetAddress to, byte[] datagram);
    }

    /** Header of a segmented ComplexACK: PDU type, invoke id, sequence number, window, service choice. */
    static final int SEGMENT_HEADER = 5;

    private record Key(BACnetAddress peer, int invokeId) {
    }

    private final class Tx {
        final Key key;
        final int service;
        final byte[] parameters;
        final int segmentSize;
        final int count;
        int base;
        int sentUpTo;
        int retriesLeft;
        ScheduledFuture<?> timer;

        Tx(Key key, int service, byte[] parameters, int segmentSize) {
            this.key = key;
            this.service = service;
            this.parameters = parameters;
            this.segmentSize = segmentSize;
            this.count = segmentCount(parameters.length, segmentSize);
            this.retriesLeft = retries;
        }
    }

    private final Object lock = new Object();
    private final Map<Key, Tx> active = new HashMap<>();
    private final Map<BACnetAddress, Integer> perPeer = new HashMap<>();
    private final int maxTotal;
    private final int maxPerPeer;
    private final int proposedWindow;
    private final int retries;
    private final Duration segmentTimeout;
    private final ScheduledExecutorService scheduler;
    private final Output output;
    private final Runnable onTimeoutAbort;

    SegmentSender(int maxTotal, int maxPerPeer, int proposedWindow, int retries, Duration segmentTimeout,
                  ScheduledExecutorService scheduler, Output output, Runnable onTimeoutAbort) {
        this.maxTotal = maxTotal;
        this.maxPerPeer = maxPerPeer;
        this.proposedWindow = proposedWindow;
        this.retries = retries;
        this.segmentTimeout = segmentTimeout;
        this.scheduler = scheduler;
        this.output = output;
        this.onTimeoutAbort = onTimeoutAbort;
    }

    /** Segments needed for {@code length} octets of parameters. */
    static int segmentCount(int length, int segmentSize) {
        return Math.max(1, (length + segmentSize - 1) / segmentSize);
    }

    int active() {
        synchronized (lock) {
            return active.size();
        }
    }

    /** Whether a segmented response to this request is in progress (a retransmitted request is then ignored). */
    boolean isActive(BACnetAddress peer, int invokeId) {
        synchronized (lock) {
            return active.containsKey(new Key(peer, invokeId));
        }
    }

    /**
     * Starts a segmented response. The caller already checked that the requester accepts segments and that the
     * segment count is allowed.
     *
     * @return {@code false} when the transaction bound is reached (answer Abort out-of-resources)
     */
    boolean start(BACnetAddress peer, int invokeId, int service, byte[] parameters, int maxApdu) {
        Key key = new Key(peer, invokeId);
        List<byte[]> out = new ArrayList<>(1);
        synchronized (lock) {
            if (active.containsKey(key)) {
                return true; // already being sent
            }
            if (active.size() >= maxTotal || perPeer.getOrDefault(peer, 0) >= maxPerPeer) {
                return false;
            }
            Tx tx = new Tx(key, service, parameters, maxApdu - SEGMENT_HEADER);
            active.put(key, tx);
            perPeer.merge(peer, 1, Integer::sum);
            tx.sentUpTo = 1;
            out.add(segment(tx, 0));
            schedule(tx);
        }
        out.forEach(d -> output.send(peer, d));
        return true;
    }

    /** A Segment-ACK from a requester (server bit 0). Unknown transactions are ignored. */
    void onSegmentAck(BACnetAddress peer, Apdu.SegmentAck ack) {
        List<byte[]> out = new ArrayList<>();
        synchronized (lock) {
            Tx tx = active.get(new Key(peer, ack.invokeId()));
            if (tx == null) {
                return;
            }
            int acked = -1;
            for (int i = tx.sentUpTo - 1; i >= Math.max(0, tx.base - 1); i--) {
                if ((i & 0xFF) == ack.sequenceNumber()) {
                    acked = i;
                    break;
                }
            }
            if (acked < 0) {
                return; // stale or foreign sequence number
            }
            if (acked < tx.base) {
                // A duplicate, positive or negative: it acknowledges no new segment, so nothing is sent. The retries
                // and the timer stay as they are: the segment timeout sends the window again.
                return;
            }
            tx.base = acked + 1;
            if (tx.base >= tx.count) {
                finish(tx);
                return;
            }
            int window = Math.max(1, Math.min(ack.actualWindowSize(), proposedWindow));
            int end = Math.min(tx.count, tx.base + window);
            for (int i = tx.base; i < end; i++) {
                out.add(segment(tx, i));
            }
            tx.sentUpTo = end;
            tx.retriesLeft = retries;
            schedule(tx);
        }
        out.forEach(d -> output.send(peer, d));
    }

    /** An Abort from the requester (server bit 0) ends the transaction. */
    void onAbort(BACnetAddress peer, int invokeId) {
        synchronized (lock) {
            Tx tx = active.get(new Key(peer, invokeId));
            if (tx != null) {
                finish(tx);
            }
        }
    }

    void close() {
        synchronized (lock) {
            for (Tx tx : new ArrayList<>(active.values())) {
                finish(tx);
            }
        }
    }

    private void timeout(Tx tx) {
        List<byte[]> out = new ArrayList<>();
        boolean aborted = false;
        synchronized (lock) {
            if (active.get(tx.key) != tx) {
                return;
            }
            if (tx.retriesLeft > 0) {
                tx.retriesLeft--;
                for (int i = tx.base; i < tx.sentUpTo; i++) {
                    out.add(segment(tx, i));
                }
                schedule(tx);
            } else {
                finish(tx);
                aborted = true;
                out.add(Frames.unicast(tx.key.peer(), false,
                        new Apdu.Abort(true, tx.key.invokeId(), (int) AbortReason.TSM_TIMEOUT.value())));
            }
        }
        out.forEach(d -> output.send(tx.key.peer(), d));
        if (aborted) {
            onTimeoutAbort.run();
        }
    }

    private void schedule(Tx tx) {
        if (tx.timer != null) {
            tx.timer.cancel(false);
        }
        try {
            tx.timer = scheduler.schedule(() -> timeout(tx), segmentTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            finish(tx); // shutting down
        }
    }

    private void finish(Tx tx) {
        if (active.remove(tx.key) == tx) {
            perPeer.computeIfPresent(tx.key.peer(), (k, n) -> n <= 1 ? null : n - 1);
        }
        if (tx.timer != null) {
            tx.timer.cancel(false);
            tx.timer = null;
        }
    }

    /** Segment {@code index} as a datagram; every segment expects a reply (V-11). */
    private byte[] segment(Tx tx, int index) {
        int from = index * tx.segmentSize;
        int to = Math.min(tx.parameters.length, from + tx.segmentSize);
        byte[] slice = Arrays.copyOfRange(tx.parameters, from, to);
        boolean more = index < tx.count - 1;
        Apdu apdu = new Apdu.ComplexAck(true, more, tx.key.invokeId(), index & 0xFF, proposedWindow, tx.service, slice);
        return Frames.unicast(tx.key.peer(), true, apdu);
    }
}
