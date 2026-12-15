package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.ErrorCodec;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ApduCodec;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.concurrent.Executor;

/**
 * What every service handler shares: the server's parts, application callbacks and answers.
 */
abstract class ServiceHandler {

    static final BACnetError SERVICE_REQUEST_DENIED = new BACnetError(ErrorClass.SERVICES,
            ErrorCode.SERVICE_REQUEST_DENIED);
    /** The store is busy or stalled: nothing of the request was executed. */
    static final BACnetError DEVICE_BUSY = new BACnetError(ErrorClass.DEVICE, ErrorCode.DEVICE_BUSY);
    /** The store failed: nothing of the request was applied. */
    static final BACnetError STORE_FAILED = new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM);
    /** ComplexACK header without segmentation: PDU type, invoke id, service choice. */
    static final int COMPLEX_ACK_HEADER = 3;

    protected final ServerConfig config;
    protected final ServerLimits limits;
    protected final DecodeLimits decodeLimits;
    protected final ObjectDatabase database;
    protected final Counters stats;
    protected final Diagnostics diagnostics;
    private final Executor callbackExecutor;
    /** {@code null} without a state store: changes are then applied directly. */
    protected final StatePersistence persistence;

    ServiceHandler(ServerContext context) {
        this.config = context.config();
        this.limits = context.config().limits();
        this.decodeLimits = context.decodeLimits();
        this.database = context.database();
        this.stats = context.stats();
        this.diagnostics = context.diagnostics();
        this.callbackExecutor = context.callbackExecutor();
        this.persistence = context.persistence();
    }

    /** Runs application code on the callback executor, isolating its failures. */
    void callback(Runnable task) {
        try {
            callbackExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    stats.listenerFailures.increment();
                }
            });
        } catch (RejectedExecutionException e) {
            stats.eventsSuppressed.increment();
        }
    }

    /** Runs a policy on a request worker; an exception is a refusal. */
    <T> boolean permits(Predicate<T> policy, T request) {
        try {
            return policy.test(request);
        } catch (RuntimeException e) {
            stats.listenerFailures.increment();
            return false;
        }
    }

    /** Error PDU echoing the request's invoke id and service choice. */
    static Answer error(int invokeId, int service, BACnetError error) {
        return Answer.of(new Apdu.Error(invokeId, service, ErrorCodec.encodeError(error)));
    }

    /**
     * The octets of ComplexACK parameters the requester of {@code c} can receive: one APDU, or as many segments as both
     * sides accept. ReadRange, AtomicReadFile and GetEventInformation stay within it.
     */
    int answerBudget(Apdu.ConfirmedRequest c) {
        int maxApdu = maxApdu(c);
        int single = maxApdu - COMPLEX_ACK_HEADER;
        if (!c.segmentedResponseAccepted()) {
            return single;
        }
        int peerMax = ApduCodec.maxSegments(c.maxSegmentsCode());
        int allowed = Math.min(limits.maxSegmentsPerResponse(), peerMax == 0 ? Integer.MAX_VALUE : peerMax);
        return Math.max(single, allowed * (maxApdu - SegmentSender.SEGMENT_HEADER));
    }

    static int maxApdu(Apdu.ConfirmedRequest c) {
        return Math.min(DeviceObject.MAX_APDU, Math.max(50, ApduCodec.maxApduOctets(c.maxApduCode())));
    }
}
