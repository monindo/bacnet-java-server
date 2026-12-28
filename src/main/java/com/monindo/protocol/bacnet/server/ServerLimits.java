package com.monindo.protocol.bacnet.server;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * The limits of a {@link BACnetServer}: request workers, queues, rates, subscriptions, segmentation, decoders and
 * storage. Each limit has a default that suits a gateway with a few thousand points on one BACnet/IP network; change
 * one only for a known reason. The rate limits protect the network too: an answer can go to a forged source.
 *
 * {@snippet class=JavadocSnippetsTest region=server-limits}
 *
 * <p>Instances are immutable and thread-safe.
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
    private final Duration maxWriteHandlerTime;
    private final int maxRecipientsPerClass;
    private final int maxPendingNotifications;
    private final int maxNotificationsPerSecond;
    private final int maxScheduleEntries;
    private final int maxScheduleTargets;
    private final int maxLogMembers;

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
        this.maxWriteHandlerTime = b.maxWriteHandlerTime;
        this.maxRecipientsPerClass = b.maxRecipientsPerClass;
        this.maxPendingNotifications = b.maxPendingNotifications;
        this.maxNotificationsPerSecond = b.maxNotificationsPerSecond;
        this.maxScheduleEntries = b.maxScheduleEntries;
        this.maxScheduleTargets = b.maxScheduleTargets;
        this.maxLogMembers = b.maxLogMembers;
    }

    /**
     * The default limits.
     *
     * @return the limits with all defaults
     */
    public static ServerLimits defaults() {
        return builder().build();
    }

    /**
     * Makes a builder, with all defaults.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * The number of request workers: confirmed requests that the server executes at the same time. A request that calls
     * the application (a write, a device management action, an object creation, a file write, an acknowledgement) runs
     * in order for its peer, and such requests never take all workers: a slow policy does not delay the reads. With 1,
     * the requests run one after the other, in the order of reception.
     *
     * @return 1 to 64; default 4
     */
    public int maxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    /**
     * The largest number of objects in the server, without the Device object.
     *
     * @return 1 to 100000; default 10000
     */
    public int maxObjects() {
        return maxObjects;
    }

    /**
     * The largest number of confirmed requests that wait for a request worker. The server drops and counts the others;
     * the client sends them again.
     *
     * @return 1 to 100000; default 256
     */
    public int maxQueuedRequests() {
        return maxQueuedRequests;
    }

    /**
     * The largest number of confirmed requests that the server accepts in one second, from all peers. The server drops
     * the others.
     *
     * @return 1 to 1000000; default 1000
     */
    public int maxRequestsPerSecond() {
        return maxRequestsPerSecond;
    }

    /**
     * The largest number of Reject, Abort and BVLC-NAK answers in one second. These answers go to a source that can be
     * forged, so a limit prevents a reflection attack.
     *
     * @return 1 to 100000; default 20
     */
    public int maxErrorRepliesPerSecond() {
        return maxErrorRepliesPerSecond;
    }

    /**
     * The largest number of I-Am and I-Have answers in one second. The limit prevents a reflection attack with Who-Is.
     *
     * @return 1 to 100000; default 10
     */
    public int maxIAmPerSecond() {
        return maxIAmPerSecond;
    }

    /**
     * The largest number of COV subscriptions at the same time. On a server with its own node, it also sets the queue
     * of confirmed notifications: 4096, or this number if it is larger.
     *
     * @return 0 to 100000; default 256
     */
    public int maxCovSubscriptions() {
        return maxCovSubscriptions;
    }

    /**
     * The largest number of COV subscriptions for one IP address of a subscriber.
     *
     * @return 0 to 100000; default 32
     */
    public int maxCovSubscriptionsPerPeer() {
        return maxCovSubscriptionsPerPeer;
    }

    /**
     * The longest lifetime of a COV subscription. A longer request gets the error SERVICES, VALUE_OUT_OF_RANGE.
     *
     * @return 8 h to 30 days; default 24 h
     */
    public Duration maxCovLifetime() {
        return maxCovLifetime;
    }

    /**
     * The largest number of segments of one segmented answer. The server aborts a longer answer with BUFFER_OVERFLOW.
     *
     * @return 2, 4, 8, 16, 32 or 64; default 64
     */
    public int maxSegmentsPerResponse() {
        return maxSegmentsPerResponse;
    }

    /**
     * The largest number of segmented answers that the server sends at the same time, to all peers. Over the limit, the
     * request gets an Abort.
     *
     * @return 0 to 10000; default 16
     */
    public int maxSegmentedResponses() {
        return maxSegmentedResponses;
    }

    /**
     * The largest number of segmented answers that the server sends at the same time to one peer.
     *
     * @return 0 to 10000; default 4
     */
    public int maxSegmentedResponsesPerPeer() {
        return maxSegmentedResponsesPerPeer;
    }

    /**
     * The largest number of segmented requests that the server receives at the same time, from all peers. Over the
     * limit, the request gets an Abort.
     *
     * @return 0 to 10000; 0 refuses all segmented requests; default 16
     */
    public int maxSegmentedRequests() {
        return maxSegmentedRequests;
    }

    /**
     * The largest number of segmented requests that the server receives at the same time from one peer.
     *
     * @return 1 to 10000; default 4
     */
    public int maxSegmentedRequestsPerPeer() {
        return maxSegmentedRequestsPerPeer;
    }

    /**
     * The largest number of segments of one request: the Max_Segments_Accepted of the server.
     *
     * @return 2, 4, 8, 16, 32 or 64; default 64
     */
    public int maxSegmentsPerRequest() {
        return maxSegmentsPerRequest;
    }

    /**
     * The largest number of elements of a list property after an AddListElement.
     *
     * @return 1 to 100000; default 1000
     */
    public int maxListElements() {
        return maxListElements;
    }

    /**
     * The window that the server proposes when it sends segments: the number of segments that it sends before it waits
     * for an acknowledgment.
     *
     * @return 1 to 127; default 16
     */
    public int proposedWindowSize() {
        return proposedWindowSize;
    }

    /**
     * The number of answers that the server keeps, to answer a request that a client sends again without executing it
     * again.
     *
     * @return 0 to 100000; default 512
     */
    public int duplicateCacheSize() {
        return duplicateCacheSize;
    }

    /**
     * The deepest nesting of constructed values that the server decodes in a request.
     *
     * @return 1 to 256; default 32
     */
    public int maxNestingDepth() {
        return maxNestingDepth;
    }

    /**
     * The largest number of values that the server decodes from one request.
     *
     * @return 1 to 1000000; default 10000
     */
    public int maxDecodedValues() {
        return maxDecodedValues;
    }

    /**
     * The largest number of diagnostic events of one kind in one second.
     *
     * @return 1 to 1000000; default 10
     */
    public int maxDiagnosticEventsPerSecond() {
        return maxDiagnosticEventsPerSecond;
    }

    /**
     * The largest File object, in octets: the largest {@link LocalObject.Builder#maxFileSize(int)} that the server
     * accepts, and so the largest size to which an AtomicWriteFile can grow a file.
     *
     * @return 0 to 64 MiB; default 1 MiB
     */
    public int maxFileSize() {
        return maxFileSize;
    }

    /**
     * The largest buffer of a log object, in records: the largest {@link LocalObject.Builder#bufferSize(int)} that the
     * server accepts.
     *
     * @return 1 to 1000000; default 10000
     */
    public int maxLogBufferSize() {
        return maxLogBufferSize;
    }

    /**
     * The shortest Log_Interval of a polled Trend Log, in seconds. The server cannot poll faster than its tick of one
     * second, and each polled log costs one read of each of its properties in each interval.
     *
     * @return 1 to 86400; default 1
     */
    public int minLogIntervalSeconds() {
        return minLogIntervalSeconds;
    }

    /**
     * The longest time that a {@link StateStore#commit(StateBatch)} can take before its request stays without an
     * answer, and the longest time that a request waits for the commit before it. Below the usual APDU timeout of 3 s.
     * Without a state store, it has no effect.
     *
     * @return 100 ms to 60 s; default 2 s
     */
    public Duration stateCommitTimeout() {
        return stateCommitTimeout;
    }

    /**
     * The longest time that a request worker waits for the {@link WriteHandler} of one write. When it is over, the
     * server answers device / operational-problem and never applies that write. Below the usual APDU timeout of 3 s.
     * Without a write handler, it has no effect.
     *
     * @return 100 ms to 60 s; default 2 s
     */
    public Duration maxWriteHandlerTime() {
        return maxWriteHandlerTime;
    }

    /**
     * The largest number of recipients in the Recipient_List of one Notification Class object. The same number bounds
     * each of the two recipient lists of a Notification Forwarder object, and each of the two lists of a
     * {@link TimeMaster}.
     *
     * @return 1 to 1000; default 32
     */
    public int maxRecipientsPerClass() {
        return maxRecipientsPerClass;
    }

    /**
     * The largest number of event notifications that wait to be sent, for all recipients. Above it, the server drops the
     * oldest one. The notifications that a Notification Forwarder passes on for other devices have a separate bound of
     * the same size.
     *
     * @return 1 to 100000; default 1000
     */
    public int maxPendingNotifications() {
        return maxPendingNotifications;
    }

    /**
     * The largest number of event notifications that the server sends each second to one recipient. Above it, the
     * notifications wait.
     *
     * @return 1 to 10000; default 20
     */
    public int maxNotificationsPerSecond() {
        return maxNotificationsPerSecond;
    }

    /**
     * The largest size of one schedule: the time values and the special events of a Schedule object together, or the
     * entries in the Date_List of a Calendar object. A larger write is refused with
     * resources/no-space-to-write-property.
     *
     * @return 7 to 100000; default 1000
     */
    public int maxScheduleEntries() {
        return maxScheduleEntries;
    }

    /**
     * The largest number of members in the List_Of_Object_Property_References of one Schedule object. A longer list is
     * refused with resources/no-space-to-write-property.
     *
     * @return 1 to 1000; default 32
     */
    public int maxScheduleTargets() {
        return maxScheduleTargets;
    }

    /**
     * The largest number of members of one Trend Log Multiple object. A longer list is refused with
     * resources/no-space-to-write-property. With {@link #maxLogBufferSize()} it bounds the memory of a log: each record
     * holds one entry for each member.
     *
     * @return 1 to 1000; default 32
     */
    public int maxLogMembers() {
        return maxLogMembers;
    }

    /** The builder of {@link ServerLimits}; it starts from the defaults. Each method checks its argument. */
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
        private Duration maxWriteHandlerTime = Duration.ofSeconds(2);
        private int maxRecipientsPerClass = 32;
        private int maxPendingNotifications = 1_000;
        private int maxNotificationsPerSecond = 20;
        private int maxScheduleEntries = 1_000;
        private int maxScheduleTargets = 32;
        private int maxLogMembers = 32;

        private Builder() {
        }

        /**
         * Sets the largest number of objects in the server, without the Device object. Default 10000.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxObjects(int n) {
            this.maxObjects = range(n, 1, 100_000, "objects");
            return this;
        }

        /**
         * Sets the largest number of confirmed requests that wait for a request worker. The server drops and counts the
         * others; the client sends them again. Default 256.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxQueuedRequests(int n) {
            this.maxQueuedRequests = range(n, 1, 100_000, "queued requests");
            return this;
        }

        /**
         * Sets the largest number of confirmed requests that the server accepts in one second, from all peers. The
         * server drops the others. Default 1000.
         *
         * @param n 1 to 1000000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxRequestsPerSecond(int n) {
            this.maxRequestsPerSecond = range(n, 1, 1_000_000, "requests per second");
            return this;
        }

        /**
         * Sets the largest number of Reject, Abort and BVLC-NAK answers in one second. These answers go to a source
         * that can be forged, so a limit prevents a reflection attack. Default 20.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxErrorRepliesPerSecond(int n) {
            this.maxErrorRepliesPerSecond = range(n, 1, 100_000, "error replies per second");
            return this;
        }

        /**
         * Sets the largest number of I-Am and I-Have answers in one second. The limit prevents a reflection attack with
         * Who-Is. Default 10.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxIAmPerSecond(int n) {
            this.maxIAmPerSecond = range(n, 1, 100_000, "I-Am per second");
            return this;
        }

        /**
         * Sets the largest number of COV subscriptions at the same time. On a server with its own node, it also sets
         * the queue of confirmed notifications: 4096, or this number if it is larger. Default 256.
         *
         * @param n 0 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxCovSubscriptions(int n) {
            this.maxCovSubscriptions = range(n, 0, 100_000, "COV subscriptions");
            return this;
        }

        /**
         * Sets the largest number of COV subscriptions for one IP address of a subscriber. Default 32.
         *
         * @param n 0 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxCovSubscriptionsPerPeer(int n) {
            this.maxCovSubscriptionsPerPeer = range(n, 0, 100_000, "COV subscriptions per peer");
            return this;
        }

        /**
         * Sets the longest lifetime of a COV subscription. Default 24 h.
         *
         * @param d 8 h, the shortest that devices accept, to 30 days
         * @return this builder
         * @throws IllegalArgumentException if {@code d} is out of range
         */
        public Builder maxCovLifetime(Duration d) {
            Objects.requireNonNull(d, "duration");
            if (d.compareTo(Duration.ofHours(8)) < 0 || d.compareTo(Duration.ofDays(30)) > 0) {
                throw new IllegalArgumentException("COV lifetime limit must be between 8 h and 30 days");
            }
            this.maxCovLifetime = d;
            return this;
        }

        /**
         * Sets the largest number of segments of one segmented answer. The server aborts a longer answer with
         * BUFFER_OVERFLOW. Default 64.
         *
         * @param n 2, 4, 8, 16, 32 or 64
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentsPerResponse(int n) {
            if (!SEGMENT_COUNTS.contains(n)) {
                throw new IllegalArgumentException("segments per response must be 2, 4, 8, 16, 32 or 64: " + n);
            }
            this.maxSegmentsPerResponse = n;
            return this;
        }

        /**
         * Sets the largest number of segmented answers that the server sends at the same time, to all peers. Over the
         * limit, the request gets an Abort. Default 16.
         *
         * @param n 0 to 10000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentedResponses(int n) {
            this.maxSegmentedResponses = range(n, 0, 10_000, "segmented responses");
            return this;
        }

        /**
         * Sets the largest number of segmented answers that the server sends at the same time to one peer. Default 4.
         *
         * @param n 0 to 10000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentedResponsesPerPeer(int n) {
            this.maxSegmentedResponsesPerPeer = range(n, 0, 10_000, "segmented responses per peer");
            return this;
        }

        /**
         * Sets the largest number of segmented requests that the server receives at the same time, from all peers. Over
         * the limit, the request gets an Abort. Default 16.
         *
         * @param n 0 to 10000; 0 refuses all segmented requests
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentedRequests(int n) {
            this.maxSegmentedRequests = range(n, 0, 10_000, "segmented requests");
            return this;
        }

        /**
         * Sets the largest number of segmented requests that the server receives at the same time from one peer.
         * Default 4.
         *
         * @param n 1 to 10000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentedRequestsPerPeer(int n) {
            this.maxSegmentedRequestsPerPeer = range(n, 1, 10_000, "segmented requests per peer");
            return this;
        }

        /**
         * Sets the largest number of segments of one request: the Max_Segments_Accepted of the server. Default 64.
         *
         * @param n 2, 4, 8, 16, 32 or 64
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxSegmentsPerRequest(int n) {
            if (!SEGMENT_COUNTS.contains(n)) {
                throw new IllegalArgumentException("segments per request must be 2, 4, 8, 16, 32 or 64: " + n);
            }
            this.maxSegmentsPerRequest = n;
            return this;
        }

        /**
         * Sets the largest number of elements of a list property after an AddListElement. Default 1000.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxListElements(int n) {
            this.maxListElements = range(n, 1, 100_000, "list elements");
            return this;
        }

        /**
         * Sets the window that the server proposes when it sends segments: the number of segments that it sends before
         * it waits for an acknowledgment. Default 16.
         *
         * @param n 1 to 127
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder proposedWindowSize(int n) {
            this.proposedWindowSize = range(n, 1, 127, "window size");
            return this;
        }

        /**
         * Sets the number of answers that the server keeps, to answer a request that a client sends again without
         * executing it again. Default 512.
         *
         * @param n 0 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder duplicateCacheSize(int n) {
            this.duplicateCacheSize = range(n, 0, 100_000, "duplicate cache size");
            return this;
        }

        /**
         * Sets the deepest nesting of constructed values that the server decodes in a request. Default 32.
         *
         * @param n 1 to 256
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxNestingDepth(int n) {
            this.maxNestingDepth = range(n, 1, 256, "nesting depth");
            return this;
        }

        /**
         * Sets the largest number of values that the server decodes from one request. Default 10000.
         *
         * @param n 1 to 1000000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxDecodedValues(int n) {
            this.maxDecodedValues = range(n, 1, 1_000_000, "decoded values");
            return this;
        }

        /**
         * Sets the largest number of diagnostic events of one kind in one second. Default 10.
         *
         * @param n 1 to 1000000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxDiagnosticEventsPerSecond(int n) {
            this.maxDiagnosticEventsPerSecond = range(n, 1, 1_000_000, "diagnostic events per second");
            return this;
        }

        /**
         * Sets the largest File object, in octets: the largest {@link LocalObject.Builder#maxFileSize(int)} that the
         * server accepts, and so the largest size to which an AtomicWriteFile can grow a file. Default 1 MiB.
         *
         * @param octets 0 to 64 MiB
         * @return this builder
         * @throws IllegalArgumentException if {@code octets} is out of range
         */
        public Builder maxFileSize(int octets) {
            this.maxFileSize = range(octets, 0, 64 << 20, "file size");
            return this;
        }

        /**
         * Sets the largest buffer of a log object, in records: the largest {@link LocalObject.Builder#bufferSize(int)}
         * that the server accepts. Default 10000.
         *
         * @param records 1 to 1000000
         * @return this builder
         * @throws IllegalArgumentException if {@code records} is out of range
         */
        public Builder maxLogBufferSize(int records) {
            this.maxLogBufferSize = range(records, 1, 1_000_000, "log buffer size");
            return this;
        }

        /**
         * Sets the shortest Log_Interval of a polled Trend Log, in seconds. The server cannot poll faster than its tick
         * of one second, and each polled log costs one read of each of its properties in each interval. Default 1.
         *
         * @param seconds 1 to 86400
         * @return this builder
         * @throws IllegalArgumentException if {@code seconds} is out of range
         */
        public Builder minLogIntervalSeconds(int seconds) {
            this.minLogIntervalSeconds = range(seconds, 1, 86_400, "minimum log interval");
            return this;
        }

        /**
         * Sets the number of request workers; see {@link ServerLimits#maxConcurrentRequests()}. Default 4.
         *
         * @param n 1 to 64
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxConcurrentRequests(int n) {
            this.maxConcurrentRequests = range(n, 1, 64, "concurrent requests");
            return this;
        }

        /**
         * Sets the longest time of a commit of the state store; see {@link ServerLimits#stateCommitTimeout()}. Default
         * 2 s.
         *
         * @param d 100 ms to 60 s
         * @return this builder
         * @throws IllegalArgumentException if {@code d} is out of range
         */
        public Builder stateCommitTimeout(Duration d) {
            Objects.requireNonNull(d, "duration");
            if (d.compareTo(Duration.ofMillis(100)) < 0 || d.compareTo(Duration.ofSeconds(60)) > 0) {
                throw new IllegalArgumentException("state commit timeout must be between 100 ms and 60 s");
            }
            this.stateCommitTimeout = d;
            return this;
        }

        /**
         * Sets the longest wait for the write handler; see {@link ServerLimits#maxWriteHandlerTime()}. Default 2 s.
         *
         * @param d 100 ms to 60 s
         * @return this builder
         * @throws IllegalArgumentException if {@code d} is out of range
         */
        public Builder maxWriteHandlerTime(Duration d) {
            Objects.requireNonNull(d, "duration");
            if (d.compareTo(Duration.ofMillis(100)) < 0 || d.compareTo(Duration.ofSeconds(60)) > 0) {
                throw new IllegalArgumentException("write handler timeout must be between 100 ms and 60 s");
            }
            this.maxWriteHandlerTime = d;
            return this;
        }

        /**
         * Makes the limits.
         *
         * @return the limits
         */
        public ServerLimits build() {
            return new ServerLimits(this);
        }

        /**
         * Sets the largest number of recipients in the Recipient_List of one Notification Class object, in each of the
         * two recipient lists of a Notification Forwarder object, and in each of the two lists of a {@link TimeMaster}.
         * Default 32.
         *
         * @param n 1 to 1000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxRecipientsPerClass(int n) {
            this.maxRecipientsPerClass = range(n, 1, 1_000, "recipients per class");
            return this;
        }

        /**
         * Sets the largest number of event notifications that wait to be sent, for all recipients. Above it, the server drops the
         * oldest one. The notifications that a Notification Forwarder passes on for other devices have a separate
         * bound of the same size. Default 1000.
         *
         * @param n 1 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxPendingNotifications(int n) {
            this.maxPendingNotifications = range(n, 1, 100_000, "pending notifications");
            return this;
        }

        /**
         * Sets the largest number of event notifications that the server sends each second to one recipient. Above it, the
         * notifications wait. Default 20.
         *
         * @param n 1 to 10000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxNotificationsPerSecond(int n) {
            this.maxNotificationsPerSecond = range(n, 1, 10_000, "notifications per second");
            return this;
        }

        /**
         * Sets the largest size of one schedule: the time values and the special events of a Schedule object together,
         * or the entries in the Date_List of a Calendar object. Default 1000.
         *
         * @param n 7 to 100000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxScheduleEntries(int n) {
            this.maxScheduleEntries = range(n, 7, 100_000, "schedule entries");
            return this;
        }

        /**
         * Sets the largest number of members in the List_Of_Object_Property_References of one Schedule object. Default
         * 32.
         *
         * @param n 1 to 1000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxScheduleTargets(int n) {
            this.maxScheduleTargets = range(n, 1, 1_000, "schedule targets");
            return this;
        }

        /**
         * Sets the largest number of members of one Trend Log Multiple object. Default 32.
         *
         * @param n 1 to 1000
         * @return this builder
         * @throws IllegalArgumentException if {@code n} is out of range
         */
        public Builder maxLogMembers(int n) {
            this.maxLogMembers = range(n, 1, 1_000, "log members");
            return this;
        }

        private static int range(int value, int min, int max, String what) {
            if (value < min || value > max) {
                throw new IllegalArgumentException(what + " out of range " + min + ".." + max + ": " + value);
            }
            return value;
        }
    }
}
