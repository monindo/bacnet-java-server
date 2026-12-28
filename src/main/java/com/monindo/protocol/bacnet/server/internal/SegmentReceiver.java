package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.AbortReason;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Reassembles segmented confirmed requests (clause 5.4). Segment 0 is acknowledged at once, then each full window and
 * the last segment; a segment out of order gets a negative Segment-ACK. A segment that the transaction already has
 * from the current window is a duplicate: it is discarded without an answer, and only as many duplicates as the
 * window size bring one negative Segment-ACK. Transactions are bounded in total, per peer and in segments, and end
 * when the next segment does not come within four segment timeouts: only a segment in order restarts that wait. The
 * buffers are overwritten when a transaction ends: a request may carry a password. Thread-safe.
 */
final class SegmentReceiver {

    interface Output {
        void acknowledge(BACnetAddress to, byte[] datagram);

        void abort(BACnetAddress to, byte[] datagram, String why);
    }

    private record Key(BACnetAddress peer, int invokeId) {
    }

    private static final class Tx {
        final Apdu.ConfirmedRequest first;
        final int window;
        byte[] buffer = new byte[0];
        int length;
        int segments;
        int expected;
        int sinceAck;
        /** The duplicates discarded without an answer since the last Segment-ACK. */
        int duplicates;
        ScheduledFuture<?> timer;
        /** Names the current timer: one that already waits for the lock when it is replaced does nothing. */
        long timerGeneration;

        Tx(Apdu.ConfirmedRequest first, int window) {
            this.first = first;
            this.window = window;
        }

        void append(byte[] part) {
            if (length + part.length > buffer.length) {
                byte[] grown = Arrays.copyOf(buffer, Math.max(length + part.length, buffer.length * 2));
                Arrays.fill(buffer, (byte) 0);
                buffer = grown;
            }
            System.arraycopy(part, 0, buffer, length, part.length);
            length += part.length;
        }
    }

    private final Object lock = new Object();
    private final Map<Key, Tx> active = new HashMap<>();
    private final Map<BACnetAddress, Integer> perPeer = new HashMap<>();
    private final int maxTotal;
    private final int maxPerPeer;
    private final int maxSegments;
    private final int maxWindow;
    /** The wait for the next segment: four segment timeouts (clause 5.4.1). */
    private final Duration wait;
    private final ScheduledExecutorService scheduler;
    private final Output output;

    /** A receiver of segments waits this number of segment timeouts for the next segment. */
    static final int SEGMENT_WAIT_FACTOR = 4;

    SegmentReceiver(int maxTotal, int maxPerPeer, int maxSegments, int maxWindow, Duration segmentTimeout,
                    ScheduledExecutorService scheduler, Output output) {
        this.maxTotal = maxTotal;
        this.maxPerPeer = maxPerPeer;
        this.maxSegments = maxSegments;
        this.maxWindow = maxWindow;
        this.wait = segmentTimeout.multipliedBy(SEGMENT_WAIT_FACTOR);
        this.scheduler = scheduler;
        this.output = output;
    }

    int active() {
        synchronized (lock) {
            return active.size();
        }
    }

    /** Takes one segment; the whole request when this was its last one, else {@code null}. */
    Apdu.ConfirmedRequest receive(BACnetAddress peer, Apdu.ConfirmedRequest c) {
        Key key = new Key(peer, c.invokeId());
        synchronized (lock) {
            Tx tx = active.get(key);
            if (tx == null) {
                // A later segment of no transaction is a late retransmission of one that ended.
                tx = c.sequenceNumber() == 0 ? open(key, c) : null;
                if (tx == null) {
                    return null;
                }
            } else if (c.serviceChoice() != tx.first.serviceChoice()) {
                end(key, tx);
                abort(key, AbortReason.INVALID_APDU_IN_THIS_STATE, "segments of two services");
                return null;
            }
            if (c.sequenceNumber() != tx.expected) {
                // Not the next segment: discarded, and the timer is not restarted.
                int last = tx.expected - 1 & 0xFF;
                int first = last - tx.sinceAck + 1 & 0xFF; // the first segment received since the last Segment-ACK
                boolean duplicate = (c.sequenceNumber() - first & 0xFF) < tx.sinceAck;
                if (duplicate && tx.duplicates < tx.window) {
                    // The requester sent again a segment of this window: no answer, or it sends each next one twice.
                    tx.duplicates++;
                    return null;
                }
                // A gap, a segment of an earlier window, or too many duplicates: name the last segment received in
                // order. The requester starts a new window after that segment.
                acknowledge(key, true, last, tx.window);
                tx.sinceAck = 0;
                tx.duplicates = 0;
                return null;
            }
            if (++tx.segments > maxSegments || c.parameters().length > DeviceObject.MAX_APDU) {
                end(key, tx);
                abort(key, AbortReason.BUFFER_OVERFLOW, "segmented request beyond the bound");
                return null;
            }
            tx.append(c.parameters());
            tx.expected = c.sequenceNumber() + 1 & 0xFF;
            tx.sinceAck++;
            boolean last = !c.moreFollows();
            if (tx.segments == 1 || last || tx.sinceAck >= tx.window) {
                acknowledge(key, false, c.sequenceNumber(), tx.window);
                tx.sinceAck = 0;
                tx.duplicates = 0;
            }
            if (last) {
                Apdu.ConfirmedRequest whole = new Apdu.ConfirmedRequest(false, false, c.segmentedResponseAccepted(),
                        tx.first.maxSegmentsCode(), tx.first.maxApduCode(), c.invokeId(), 0, 0, c.serviceChoice(),
                        Arrays.copyOf(tx.buffer, tx.length));
                end(key, tx);
                return whole;
            }
            restart(key, tx);
            return null;
        }
    }

    /** An Abort from the requester ends its transaction. */
    void onAbort(BACnetAddress peer, int invokeId) {
        synchronized (lock) {
            Key key = new Key(peer, invokeId);
            Tx tx = active.get(key);
            if (tx != null) {
                end(key, tx);
            }
        }
    }

    void close() {
        synchronized (lock) {
            Map.copyOf(active).forEach(this::end);
        }
    }

    private Tx open(Key key, Apdu.ConfirmedRequest c) {
        int proposed = c.proposedWindowSize();
        if (proposed < 1 || proposed > 127) {
            abort(key, AbortReason.WINDOW_SIZE_OUT_OF_RANGE, "window size " + proposed);
            return null;
        }
        if (active.size() >= maxTotal || perPeer.getOrDefault(key.peer(), 0) >= maxPerPeer) {
            abort(key, AbortReason.OUT_OF_RESOURCES, "too many segmented requests");
            return null;
        }
        Tx tx = new Tx(c, Math.min(proposed, maxWindow));
        active.put(key, tx);
        perPeer.merge(key.peer(), 1, Integer::sum);
        return tx;
    }

    private void restart(Key key, Tx tx) {
        if (tx.timer != null) {
            tx.timer.cancel(false);
        }
        long mine = ++tx.timerGeneration;
        try {
            tx.timer = scheduler.schedule(() -> expire(key, tx, mine), wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            end(key, tx); // shutting down
        }
    }

    private void expire(Key key, Tx tx, long timer) {
        synchronized (lock) {
            if (active.get(key) != tx || timer != tx.timerGeneration) {
                return;
            }
            end(key, tx);
            abort(key, AbortReason.TSM_TIMEOUT, "segmented request stalled");
        }
    }

    private void end(Key key, Tx tx) {
        if (active.remove(key) == tx) {
            perPeer.computeIfPresent(key.peer(), (k, n) -> n <= 1 ? null : n - 1);
        }
        if (tx.timer != null) {
            tx.timer.cancel(false);
        }
        Arrays.fill(tx.buffer, (byte) 0);
    }

    private void acknowledge(Key key, boolean negative, int sequence, int window) {
        output.acknowledge(key.peer(), Frames.unicast(key.peer(), false,
                new Apdu.SegmentAck(negative, true, key.invokeId(), sequence, window)));
    }

    private void abort(Key key, AbortReason reason, String why) {
        output.abort(key.peer(), Frames.unicast(key.peer(), false,
                new Apdu.Abort(true, key.invokeId(), (int) reason.value())), why);
    }
}
