package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.kb.Requirement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The order and the bounds of request execution. */
class RequestSchedulerTest {

    private static final BACnetAddress PEER_A = BACnetAddress.link(new byte[] {1});
    private static final BACnetAddress PEER_B = BACnetAddress.link(new byte[] {2});
    private static final BACnetAddress PEER_C = BACnetAddress.link(new byte[] {3});

    private final List<String> done = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private RequestScheduler scheduler;

    @AfterEach
    void stop() {
        release.countDown();
        scheduler.stop();
    }

    private void start(int capacity, int workers) {
        scheduler = new RequestScheduler(capacity, workers);
        assertThat(scheduler.start(Thread::new)).isTrue();
    }

    private Runnable job(String name, CountDownLatch ran) {
        return () -> {
            done.add(name);
            ran.countDown();
        };
    }

    private Runnable blocked(String name, CountDownLatch entered) {
        return () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            done.add(name);
        };
    }

    @Test
    @Requirement("REQ-CALL-001")
    void requestsThatCallTheApplicationRunInOrderPerPeerAndLeaveAWorkerForReads() throws Exception {
        start(100, 3);
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch later = new CountDownLatch(3);
        assertThat(scheduler.offer(PEER_A, true, blocked("a1", entered))).isTrue();
        scheduler.offer(PEER_A, true, job("a2", later));
        scheduler.offer(PEER_B, true, blocked("b1", entered));
        scheduler.offer(PEER_C, true, job("c1", later));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        scheduler.offer(PEER_A, false, job("read", read));

        assertThat(read.await(2, TimeUnit.SECONDS)).isTrue(); // two writes block, the third worker reads
        assertThat(done).containsExactly("read");
        scheduler.offer(PEER_A, true, job("a3", later));
        release.countDown();
        assertThat(later.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(done.stream().filter(n -> n.startsWith("a"))).containsExactly("a1", "a2", "a3");
    }

    @Test
    void oneWorkerKeepsTheOrderReceived() throws Exception {
        start(100, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(3);
        scheduler.offer(PEER_A, true, blocked("first", entered));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        scheduler.offer(PEER_B, true, job("second", ran));
        scheduler.offer(PEER_C, false, job("third", ran));
        scheduler.offer(PEER_A, true, job("fourth", ran));
        release.countDown();
        assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(done).containsExactly("first", "second", "third", "fourth");
    }

    @Test
    @Requirement("REQ-CALL-001")
    void theQueueIsBounded() throws Exception {
        start(2, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(2);
        scheduler.offer(PEER_A, false, blocked("running", entered));
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(scheduler.offer(PEER_A, false, job("1", ran))).isTrue();
        assertThat(scheduler.offer(PEER_B, true, job("2", ran))).isTrue();
        assertThat(scheduler.offer(PEER_C, false, job("3", ran))).isFalse();
        scheduler.stop();
        assertThat(scheduler.offer(PEER_C, false, job("4", ran))).isFalse();
        assertThat(done).doesNotContain("1", "2", "3", "4");
    }

    @Test
    void aFactoryWithoutThreadsStartsNothing() {
        scheduler = new RequestScheduler(1, 2);
        assertThat(scheduler.start(r -> null)).isFalse();
    }
}
