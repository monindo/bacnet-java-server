package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.kb.Requirement;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The duplicate-request cache: verdicts, bounds, and the overwriting of the parameters it holds, which may carry a
 * DeviceCommunicationControl or ReinitializeDevice password (SEC-SECRET-001, R-19).
 */
class ResponseCacheTest {

    private static final long WINDOW = 1_000;
    private static final BACnetAddress PEER = BACnetAddress.ip(InetAddress.getLoopbackAddress(), 47808);
    private static final BACnetAddress OTHER = BACnetAddress.ip(InetAddress.getLoopbackAddress(), 47809);

    private static byte[] params(int seed) {
        return new byte[] {(byte) seed, (byte) (seed + 1), (byte) (seed + 2)};
    }

    private static boolean zeroed(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    @Test
    @Requirement("SEC-SRV-005")
    void verdicts() {
        ResponseCache cache = new ResponseCache(4, WINDOW);
        assertThat(cache.check(PEER, 1, 17, params(1), 0).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(PEER, 1, 17, params(1), 1).verdict()).isEqualTo(ResponseCache.Verdict.IN_PROGRESS);
        cache.complete(PEER, 1, new byte[] {9}, false);
        ResponseCache.Lookup replay = cache.check(PEER, 1, 17, params(1), 2);
        assertThat(replay.verdict()).isEqualTo(ResponseCache.Verdict.REPLAY);
        assertThat(replay.answer()).containsExactly(9);
        // Another service, other parameters, another peer, or past the window: a new request.
        assertThat(cache.check(PEER, 1, 20, params(1), 3).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(PEER, 1, 20, params(5), 4).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(OTHER, 1, 20, params(5), 5).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(OTHER, 1, 20, params(5), 5 + WINDOW).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        // A segmented answer is not kept: a duplicate is refused, with the answer's length to choose the Abort.
        cache.completeSegmented(OTHER, 1, 2_000);
        ResponseCache.Lookup segmented = cache.check(OTHER, 1, 20, params(5), 6 + WINDOW);
        assertThat(segmented.verdict()).isEqualTo(ResponseCache.Verdict.SEGMENTED);
        assertThat(segmented.segmentedLength()).isEqualTo(2_000);
        assertThat(segmented.answer()).isNull();
        // When the caller may execute it twice, it is new once, then in progress like any new request.
        assertThat(cache.check(OTHER, 1, 20, params(5), 6 + WINDOW, true).verdict())
                .isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(cache.check(OTHER, 1, 20, params(5), 6 + WINDOW, true).verdict())
                .isEqualTo(ResponseCache.Verdict.IN_PROGRESS);
        // Before the answer is recorded, a duplicate is in progress.
        cache.check(PEER, 9, 12, params(9), 7 + WINDOW);
        assertThat(cache.check(PEER, 9, 12, params(9), 8 + WINDOW).verdict())
                .isEqualTo(ResponseCache.Verdict.IN_PROGRESS);
        // Disabled cache.
        ResponseCache none = new ResponseCache(0, WINDOW);
        assertThat(none.check(PEER, 1, 17, params(1), 0).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        none.complete(PEER, 1, new byte[] {9}, false);
        assertThat(none.check(PEER, 1, 17, params(1), 1).verdict()).isEqualTo(ResponseCache.Verdict.NEW);
        assertThat(none.size()).isZero();
    }

    @Test
    @Requirement({"SEC-SRV-004", "SEC-SRV-005"})
    void aReplayedAnswerSaysWhetherItIsAnError() {
        ResponseCache cache = new ResponseCache(4, WINDOW);
        cache.check(PEER, 1, 12, params(1), 0);
        cache.complete(PEER, 1, new byte[] {1}, false);
        cache.check(PEER, 2, 12, params(2), 0);
        cache.complete(PEER, 2, new byte[] {2}, true);
        ResponseCache.Lookup ack = cache.check(PEER, 1, 12, params(1), 1);
        ResponseCache.Lookup reject = cache.check(PEER, 2, 12, params(2), 1);
        assertThat(ack.verdict()).isEqualTo(ResponseCache.Verdict.REPLAY);
        assertThat(ack.error()).isFalse();
        assertThat(reject.verdict()).isEqualTo(ResponseCache.Verdict.REPLAY);
        assertThat(reject.error()).isTrue();
        assertThat(cache.check(PEER, 3, 12, params(3), 1).error()).isFalse();
    }

    @Test
    @Requirement("SEC-SECRET-001")
    void theCallersParametersAreCopiedAndLeftAlone() {
        ResponseCache cache = new ResponseCache(4, WINDOW);
        byte[] mine = params(1);
        cache.check(PEER, 1, 17, mine, 0);
        cache.clear();
        assertThat(mine).containsExactly(1, 2, 3);
    }

    @Test
    @Requirement({"SEC-SECRET-001", "SEC-SRV-004"})
    void everyWayOutOfTheCacheOverwritesTheParameters() {
        ResponseCache cache = new ResponseCache(2, WINDOW);

        // Evicted by capacity: the oldest goes.
        cache.check(PEER, 1, 17, params(1), 0);
        byte[] evicted = cache.heldParameters().get(0);
        cache.check(PEER, 2, 17, params(4), 1);
        cache.check(PEER, 3, 17, params(7), 2);
        assertThat(cache.size()).isEqualTo(2);
        assertThat(zeroed(evicted)).isTrue();

        // Replaced: the same invoke id with other parameters.
        byte[] replaced = cache.heldParameters().get(0);
        assertThat(zeroed(replaced)).isFalse();
        cache.check(PEER, 2, 17, params(10), 3);
        assertThat(zeroed(replaced)).isTrue();

        // Forgotten (not executed).
        List<byte[]> held = cache.heldParameters();
        cache.forget(PEER, 3);
        assertThat(zeroed(held.get(0))).isTrue();
        assertThat(cache.size()).isEqualTo(1);

        // Expired: removed by the periodic sweep, not before.
        byte[] expiring = cache.heldParameters().get(0);
        cache.sweep(3 + WINDOW - 1);
        assertThat(cache.size()).isEqualTo(1);
        assertThat(zeroed(expiring)).isFalse();
        cache.sweep(3 + WINDOW);
        assertThat(cache.size()).isZero();
        assertThat(zeroed(expiring)).isTrue();

        // Expired, removed by the next request.
        cache.check(PEER, 4, 17, params(13), 10_000);
        byte[] old = cache.heldParameters().get(0);
        cache.check(OTHER, 1, 12, params(16), 10_000 + WINDOW);
        assertThat(zeroed(old)).isTrue();
        assertThat(cache.size()).isEqualTo(1);

        // Closed.
        byte[] last = cache.heldParameters().get(0);
        cache.clear();
        assertThat(cache.size()).isZero();
        assertThat(zeroed(last)).isTrue();
    }
}
