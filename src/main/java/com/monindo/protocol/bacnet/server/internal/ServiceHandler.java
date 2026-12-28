package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.BACnetAddress;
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
    /** The write handler failed, threw or did not finish in time: the write was not applied. */
    static final BACnetError HANDLER_FAILED = new BACnetError(ErrorClass.DEVICE, ErrorCode.OPERATIONAL_PROBLEM);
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
    private final com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode node;

    ServiceHandler(ServerContext context) {
        this.node = context.node();
        this.config = context.config();
        this.limits = context.config().limits();
        this.decodeLimits = context.decodeLimits();
        this.database = context.database();
        this.stats = context.stats();
        this.diagnostics = context.diagnostics();
        this.callbackExecutor = context.callbackExecutor();
        this.persistence = context.persistence();
    }

    /** The IP endpoint that sent a request from {@code peer}, for the address policies, or {@code null}. */
    java.net.InetSocketAddress requester(BACnetAddress peer) {
        return node.requesterAddress(peer);
    }

    /** Whether the server is a virtual device: its announcements go to the whole internetwork. */
    boolean globalAnnouncements() {
        return node.isVirtual();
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

    /**
     * Runs a policy on a request worker; an exception is a refusal. {@code null} when the policy permits the request,
     * else why it refused: the detail of the refusal event.
     *
     * @param name         the policy, as the detail names it, such as "write policy"
     * @param byDefault    whether the policy is {@code denyAll()}, the server's default
     * @param peer         the peer that sent the request
     * @param hasRequester whether the request has a requester address; {@code true} for a policy that has no
     *                     {@code fromAddresses(..)}
     */
    <T> String refusal(Predicate<T> policy, T request, String name, boolean byDefault, BACnetAddress peer,
                       boolean hasRequester) {
        boolean permitted;
        try {
            permitted = policy.test(request);
        } catch (RuntimeException e) {
            stats.listenerFailures.increment();
            return "the " + name + " threw " + e.getClass().getSimpleName();
        }
        if (permitted) {
            return null;
        }
        if (byDefault) {
            return "refused by denyAll(), the default " + name;
        }
        if (!hasRequester) {
            return "refused by the " + name + "; the requester is unknown ("
                    + (peer.isRemote() ? "routed from network " + peer.network() : "not an IP peer")
                    + "), and fromAddresses(..) refuses an unknown requester";
        }
        return "refused by the " + name;
    }

    /**
     * Asks the write policy about each member that a write gives to a Schedule object: the schedule writes it for the
     * requester. {@code null} when the policy permits them all, or when the write is about something else.
     */
    String refusedTarget(RemoteWrite w) {
        WritePolicy policy = config.access().writePolicy();
        for (DatabaseSchedules.Remote t : database.schedules().newTargets(w.object(), w.property().property(),
                w.value())) {
            PropertyIdentifier p = t.target().propertyIdentifier();
            RemoteWrite indirect = new RemoteWrite(w.time(), w.peer(), t.target().objectIdentifier(),
                    t.target().propertyArrayIndex().map(i -> PropertyReference.of(p, i))
                            .orElseGet(() -> PropertyReference.of(p)), t.value(), t.priority(), w.requester());
            String refused = refusal(policy::permits, indirect, "write policy", policy == WritePolicy.denyAll(),
                    w.peer(), w.requester() != null);
            if (refused != null) {
                return "the schedule would write " + t.target().objectIdentifier() + " " + p.name() + ": " + refused;
            }
        }
        return null;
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
