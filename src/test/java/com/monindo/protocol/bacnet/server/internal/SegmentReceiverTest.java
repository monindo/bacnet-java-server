package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.kb.Requirement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The reassembly timer of segmented requests, with timers that the test fires itself. */
class SegmentReceiverTest {

    private static final BACnetAddress PEER = BACnetAddress.link(new byte[] {1});

    private final List<Runnable> timers = new ArrayList<>();
    private final List<Long> delaysMillis = new ArrayList<>();
    private final List<String> aborts = new ArrayList<>();
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            timers.add(command);
            delaysMillis.add(unit.toMillis(delay));
            return super.schedule(() -> { }, 1, TimeUnit.DAYS);
        }
    };
    private final SegmentReceiver receiver = new SegmentReceiver(4, 2, 16, 4, Duration.ofSeconds(2), scheduler,
            new SegmentReceiver.Output() {
                @Override
                public void acknowledge(BACnetAddress to, byte[] datagram) {
                }

                @Override
                public void abort(BACnetAddress to, byte[] datagram, String why) {
                    aborts.add(why);
                }
            });

    @AfterEach
    void close() {
        scheduler.shutdownNow();
    }

    private static Apdu.ConfirmedRequest segment(int sequence, boolean more) {
        return new Apdu.ConfirmedRequest(true, more, true, 4, 5, 9, sequence, 4, 15, new byte[] {(byte) sequence});
    }

    @Test
    @Requirement("REQ-SEG-009")
    void theNextSegmentIsAwaitedForFourSegmentTimeouts() {
        assertThat(receiver.receive(PEER, segment(0, true))).isNull();
        assertThat(receiver.receive(PEER, segment(1, true))).isNull();
        // The segment timeout is 2 s. Each segment in order starts the wait again.
        assertThat(delaysMillis).containsExactly(8000L, 8000L);
        // A segment that is discarded does not: a gap, then a segment that the request already has.
        assertThat(receiver.receive(PEER, segment(3, true))).isNull();
        assertThat(receiver.receive(PEER, segment(1, true))).isNull();
        assertThat(delaysMillis).hasSize(2);
    }

    @Test
    void aTimerThatWasReplacedDoesNotEndTheRequest() {
        assertThat(receiver.receive(PEER, segment(0, true))).isNull();
        assertThat(receiver.receive(PEER, segment(1, true))).isNull();
        timers.get(0).run(); // it had fired just before segment 1 came
        assertThat(aborts).isEmpty();
        assertThat(receiver.receive(PEER, segment(2, false)).parameters()).containsExactly(0, 1, 2);
        assertThat(receiver.active()).isZero();
    }

    @Test
    void theCurrentTimerEndsTheRequest() {
        assertThat(receiver.receive(PEER, segment(0, true))).isNull();
        timers.get(0).run();
        assertThat(aborts).containsExactly("segmented request stalled");
        assertThat(receiver.active()).isZero();
    }
}
