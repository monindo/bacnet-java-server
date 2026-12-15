package com.monindo.protocol.bacnet.server;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * Every resource bound of a {@link BACnetServer}. Defaults suit a
 * gateway exposing a few thousand points on one BACnet/IP network.
 * Immutable; use {@link #builder()}.
 */
public final class ServerLimits {

    private static final Set<Integer> SEGMENT_COUNTS = Set.of(2, 4, 8, 16, 32, 64);

    private final int maxObjects;
    private final int maxQueuedRequests;
    private final int maxRequestsPerSecond;
    private final int maxErrorRepliesPerSecond;
    private final int maxIAmPerSecond;
    private final int maxCovSubscriptions;
    private final int maxCovSubscriptionsPerPeer;
    private final Duration maxCovLifetime;
    private final int maxSegmentsPerResponse;
    private final int maxSegmentedResponses;
    private final int maxSegmentedResponsesPerPeer;
    private final int maxSegmentedRequests;
    private final int maxSegmentedRequestsPerPeer;
    private final int maxSegmentsPerRequest;
    private final int proposedWindowSize;
    private final int maxListElements;
    private final int duplicateCacheSize;
    private final int maxNestingDepth;
    private final int maxDecodedValues;
    private final int maxDiagnosticEventsPerSecond;
    private final int maxFileSize;
    private final int maxLogBufferSize;
    private final int minLogIntervalSeconds;
    private final int maxConcurrentRequests;
    private final Duration stateCommitTimeout;

    private ServerLimits(Builder b) {
        this.maxObjects = b.maxObjects;
        this.maxQueuedRequests = b.maxQueuedRequests;
        this.maxRequestsPerSecond = b.maxRequestsPerSecond;
        this.maxErrorRepliesPerSecond = b.maxErrorRepliesPerSecond;
        this.maxIAmPerSecond = b.maxIAmPerSecond;
        this.maxCovSubscriptions = b.maxCovSubscriptions;
        this.maxCovSubscriptionsPerPeer = b.maxCovSubscriptionsPerPeer;
        this.maxCovLifetime = b.maxCovLifetime;
        this.maxSegmentsPerResponse = b.maxSegmentsPerResponse;
        this.maxSegmentedResponses = b.maxSegmentedResponses;
        this.maxSegmentedResponsesPerPeer = b.maxSegmentedResponsesPerPeer;
        this.maxSegmentedRequests = b.maxSegmentedRequests;
        this.maxSegmentedRequestsPerPeer = b.maxSegmentedRequestsPerPeer;
        this.maxSegmentsPerRequest = b.maxSegmentsPerRequest;
        this.proposedWindowSize = b.proposedWindowSize;
        this.maxListElements = b.maxListElements;
        this.duplicateCacheSize = b.duplicateCacheSize;
        this.maxNestingDepth = b.maxNestingDepth;
        this.maxDecodedValues = b.maxDecodedValues;
        this.maxDiagnosticEventsPerSecond = b.maxDiagnosticEventsPerSecond;
        this.maxFileSize = b.maxFileSize;
        this.maxLogBufferSize = b.maxLogBufferSize;
        this.minLogIntervalSeconds = b.minLogIntervalSeconds;
        this.maxConcurrentRequests = b.maxConcurrentRequests;
        this.stateCommitTimeout = b.stateCommitTimeout;
    }

    /** The defaults. */
    public static ServerLimits defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Confirmed requests executed at once. */
    public int maxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    /** Objects the database holds, the Device object excluded. Default 10 000. */
    public int maxObjects() {
        return maxObjects;
    }

    /**
     * Confirmed requests waiting for a request worker. Beyond it a request is dropped and counted (the client
     * retries). Default 256.
     */
    public int maxQueuedRequests() {
        return maxQueuedRequests;
    }

    /** Confirmed requests accepted per second over all peers; the excess is dropped. Default 1000. */
    public int maxRequestsPerSecond() {
        return maxRequestsPerSecond;
    }

    /**
     * Reject, Abort and BVLC-NAK replies per second. They answer traffic that may come from a forged source, so they
     * are rate-limited against reflection. Default 20.
     */
    public int maxErrorRepliesPerSecond() {
        return maxErrorRepliesPerSecond;
    }

    /** I-Am and I-Have answers per second (against Who-Is reflection). Default 10. */
    public int maxIAmPerSecond() {
        return maxIAmPerSecond;
    }

    /**
     * COV subscriptions held at once. Default 256. It also sizes the queue of confirmed notifications on a server
     * with its own node: 4096 waiting notifications, or this number when it is larger.
     */
    public int maxCovSubscriptions() {
        return maxCovSubscriptions;
    }

    /** COV subscriptions held for one subscriber IP address. Default 32. */
    public int maxCovSubscriptionsPerPeer() {
        return maxCovSubscriptionsPerPeer;
    }

    /** Longest subscription lifetime accepted; longer requests get SERVICES / VALUE_OUT_OF_RANGE. Default 24 h. */
    public Duration maxCovLifetime() {
        return maxCovLifetime;
    }

    /** Most segments in one segmented response (2..64); a longer answer is aborted with BUFFER_OVERFLOW. Default 64. */
    public int maxSegmentsPerResponse() {
        return maxSegmentsPerResponse;
    }

    /** Segmented responses in progress at once over all peers; beyond it the request gets Abort. Default 16. */
    public int maxSegmentedResponses() {
        return maxSegmentedResponses;
    }

    /** Segmented responses in progress at once for one peer. Default 4. */
    public int maxSegmentedResponsesPerPeer() {
        return maxSegmentedResponsesPerPeer;
    }

    /**
     * Segmented requests being received at once over all peers; beyond it the request gets Abort. Default 16; 0 turns
     * the reception of segmented requests off.
     */
    public int maxSegmentedRequests() {
        return maxSegmentedRequests;
    }

    /** Segmented requests being received at once from one peer. Default 4. */
    public int maxSegmentedRequestsPerPeer() {
        return maxSegmentedRequestsPerPeer;
    }

    /** Segments accepted in one request (Max_Segments_Accepted). Default 64. */
    public int maxSegmentsPerRequest() {
        return maxSegmentsPerRequest;
    }

    /** Elements a list property may hold after AddListElement. Default 1000. */
    public int maxListElements() {
        return maxListElements;
    }

    /** Window size proposed when sending segments (1..127). Default 16. */
    public int proposedWindowSize() {
        return proposedWindowSize;
    }

    /** Responses kept to answer retransmitted requests without executing them again. Default 512. */
    public int duplicateCacheSize() {
        return duplicateCacheSize;
    }

    /** Deepest nesting of opening tags accepted in a request. Default 32. */
    public int maxNestingDepth() {
        return maxNestingDepth;
    }

    /** Most values decoded from one request. Default 10 000. */
    public int maxDecodedValues() {
        return maxDecodedValues;
    }

    /** Diagnostic events delivered per kind and second. Default 10. */
    public int maxDiagnosticEventsPerSecond() {
        return maxDiagnosticEventsPerSecond;
    }

    /**
     * Largest File object, in octets: the largest {@code LocalObject.Builder#maxFileSize} a server accepts, and so the
     * most an AtomicWriteFile can grow one file to. Default 1 MiB.
     */
    public int maxFileSize() {
        return maxFileSize;
    }

    /**
     * Largest Trend Log buffer, in records: the largest {@code LocalObject.Builder#bufferSize} a server accepts.
     * Default 10 000.
     */
    public int maxLogBufferSize() {
        return maxLogBufferSize;
    }

    /**
     * Shortest Log_Interval of a polled Trend Log, in seconds: the server's one-second tick cannot poll faster, and
     * every polled log costs one read of a local property per interval. Default 1.
     */
    public int minLogIntervalSeconds() {
        return minLogIntervalSeconds;
    }

    /**
     * Longest a {@link StateStore#commit(StateBatch)} may take before its request is left without an answer, and
     * longest a request waits for the commit before it. Default 2 s, below the usual APDU timeout of 3 s. Without a
     * state store it has no effect.
     */
    public Duration stateCommitTimeout() {
        return stateCommitTimeout;
    }

    /** Builder of {@link ServerLimits}; starts from the defaults. */
    public static final class Builder {
        private int maxObjects = 10_000;
        private int maxQueuedRequests = 256;
        private int maxRequestsPerSecond = 1_000;
        private int maxErrorRepliesPerSecond = 20;
        private int maxIAmPerSecond = 10;
        private int maxCovSubscriptions = 256;
        private int maxCovSubscriptionsPerPeer = 32;
        private Duration maxCovLifetime = Duration.ofHours(24);
        private int maxSegmentsPerResponse = 64;
        private int maxSegmentedResponses = 16;
        private int maxSegmentedResponsesPerPeer = 4;
        private int maxSegmentedRequests = 16;
        private int maxSegmentedRequestsPerPeer = 4;
        private int maxSegmentsPerRequest = 64;
        private int proposedWindowSize = 16;
        private int maxListElements = 1_000;
        private int duplicateCacheSize = 512;
        private int maxNestingDepth = 32;
        private int maxDecodedValues = 10_000;
        private int maxDiagnosticEventsPerSecond = 10;
        private int maxFileSize = 1 << 20;
        private int maxLogBufferSize = 10_000;
        private int minLogIntervalSeconds = 1;
        private int maxConcurrentRequests = 4;
        private Duration stateCommitTimeout = Duration.ofSeconds(2);

        private Builder() {
        }

        public Builder maxObjects(int n) {
            this.maxObjects = range(n, 1, 100_000, "objects");
            return this;
        }

        public Builder maxQueuedRequests(int n) {
            this.maxQueuedRequests = range(n, 1, 100_000, "queued requests");
            return this;
        }

        public Builder maxRequestsPerSecond(int n) {
            this.maxRequestsPerSecond = range(n, 1, 1_000_000, "requests per second");
            return this;
        }

        public Builder maxErrorRepliesPerSecond(int n) {
            this.maxErrorRepliesPerSecond = range(n, 1, 100_000, "error replies per second");
            return this;
        }

        public Builder maxIAmPerSecond(int n) {
            this.maxIAmPerSecond = range(n, 1, 100_000, "I-Am per second");
            return this;
        }

        public Builder maxCovSubscriptions(int n) {
            this.maxCovSubscriptions = range(n, 0, 100_000, "COV subscriptions");
            return this;
        }

        public Builder maxCovSubscriptionsPerPeer(int n) {
            this.maxCovSubscriptionsPerPeer = range(n, 0, 100_000, "COV subscriptions per peer");
            return this;
        }

        /** 8 h (the minimum that executing devices accept) up to 30 days. */
        public Builder maxCovLifetime(Duration d) {
            Objects.requireNonNull(d, "duration");
            if (d.compareTo(Duration.ofHours(8)) < 0 || d.compareTo(Duration.ofDays(30)) > 0) {
                throw new IllegalArgumentException("COV lifetime limit must be between 8 h and 30 days");
            }
            this.maxCovLifetime = d;
            return this;
        }

        /** 2, 4, 8, 16, 32 or 64. */
        public Builder maxSegmentsPerResponse(int n) {
            if (!SEGMENT_COUNTS.contains(n)) {
                throw new IllegalArgumentException("segments per response must be 2, 4, 8, 16, 32 or 64: " + n);
            }
            this.maxSegmentsPerResponse = n;
            return this;
        }

        public Builder maxSegmentedResponses(int n) {
            this.maxSegmentedResponses = range(n, 0, 10_000, "segmented responses");
            return this;
        }

        public Builder maxSegmentedResponsesPerPeer(int n) {
            this.maxSegmentedResponsesPerPeer = range(n, 0, 10_000, "segmented responses per peer");
            return this;
        }

        /** 0 turns the reception of segmented requests off. */
        public Builder maxSegmentedRequests(int n) {
            this.maxSegmentedRequests = range(n, 0, 10_000, "segmented requests");
            return this;
        }

        public Builder maxSegmentedRequestsPerPeer(int n) {
            this.maxSegmentedRequestsPerPeer = range(n, 1, 10_000, "segmented requests per peer");
            return this;
        }

        /** 2, 4, 8, 16, 32 or 64. */
        public Builder maxSegmentsPerRequest(int n) {
            if (!SEGMENT_COUNTS.contains(n)) {
                throw new IllegalArgumentException("segments per request must be 2, 4, 8, 16, 32 or 64: " + n);
            }
            this.maxSegmentsPerRequest = n;
            return this;
        }

        public Builder maxListElements(int n) {
            this.maxListElements = range(n, 1, 100_000, "list elements");
            return this;
        }

        public Builder proposedWindowSize(int n) {
            this.proposedWindowSize = range(n, 1, 127, "window size");
            return this;
        }

        public Builder duplicateCacheSize(int n) {
            this.duplicateCacheSize = range(n, 0, 100_000, "duplicate cache size");
            return this;
        }

        public Builder maxNestingDepth(int n) {
            this.maxNestingDepth = range(n, 1, 256, "nesting depth");
            return this;
        }

        public Builder maxDecodedValues(int n) {
            this.maxDecodedValues = range(n, 1, 1_000_000, "decoded values");
            return this;
        }

        public Builder maxDiagnosticEventsPerSecond(int n) {
            this.maxDiagnosticEventsPerSecond = range(n, 1, 1_000_000, "diagnostic events per second");
            return this;
        }

        /** 0..64 MiB. */
        public Builder maxFileSize(int octets) {
            this.maxFileSize = range(octets, 0, 64 << 20, "file size");
            return this;
        }

        public Builder maxLogBufferSize(int records) {
            this.maxLogBufferSize = range(records, 1, 1_000_000, "log buffer size");
            return this;
        }

        /** 1..86400 seconds. */
        public Builder minLogIntervalSeconds(int seconds) {
            this.minLogIntervalSeconds = range(seconds, 1, 86_400, "minimum log interval");
            return this;
        }

        /**
         * Confirmed requests executed at once, 1..64, default 4. A request that calls application code (a write, a
         * device management action, an object creation, a file write, an acknowledgement) runs in order for its peer,
         * and such requests never take every worker: a slow policy does not delay reads. With 1, requests run one
         * after the other in the order received.
         */
        public Builder maxConcurrentRequests(int n) {
            this.maxConcurrentRequests = range(n, 1, 64, "concurrent requests");
            return this;
        }

        /** 100 ms..60 s. */
        public Builder stateCommitTimeout(Duration d) {
            Objects.requireNonNull(d, "duration");
            if (d.compareTo(Duration.ofMillis(100)) < 0 || d.compareTo(Duration.ofSeconds(60)) > 0) {
                throw new IllegalArgumentException("state commit timeout must be between 100 ms and 60 s");
            }
            this.stateCommitTimeout = d;
            return this;
        }

        public ServerLimits build() {
            return new ServerLimits(this);
        }

        private static int range(int value, int min, int max, String what) {
            if (value < min || value > max) {
                throw new IllegalArgumentException(what + " out of range " + min + ".." + max + ": " + value);
            }
            return value;
        }
    }
}
