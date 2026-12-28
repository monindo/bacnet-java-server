package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAbortException;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetErrorException;
import com.monindo.protocol.bacnet.BACnetRejectException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.Segmentation;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.tsm.TransactionManager;
import com.monindo.protocol.bacnet.tsm.TsmEvents;
import com.monindo.protocol.bacnet.type.DeviceObjectPropertyReference;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Reads the members of the Trend Log and Trend Log Multiple objects that are on other devices, with ReadProperty.
 *
 * <p>A log has at most one sample here, and a sample ends after {@link #WAIT_NANOS}: a member without an answer then
 * gets a communication error. So a log never waits for a device that is gone, and what waits is bounded by the number of
 * logs and of their members. No request thread and no timer waits for an answer. One lock guards the samples; the lock
 * order is this one, then the database. Nothing is sent, and no sample ends, while the lock is held.
 */
final class LogReader {

    static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_IN_FLIGHT = 16;
    private static final int CAPACITY = DeviceObject.MAX_APDU;

    /** A sample and the entries that are there. Guarded by the reader. */
    private static final class Job {
        final DatabaseLogs.Waiting waiting;
        final long deadline;
        final BACnetValue[] entries;
        final boolean[] sent;
        boolean ended;

        Job(DatabaseLogs.Waiting waiting, long deadline) {
            this.waiting = waiting;
            this.deadline = deadline;
            this.entries = waiting.sample().entries().toArray(BACnetValue[]::new);
            this.sent = new boolean[entries.length];
        }

        DeviceObjectPropertyReference member(int i) {
            return waiting.sample().members().get(i);
        }

        boolean complete() {
            for (BACnetValue e : entries) {
                if (e == null) {
                    return false;
                }
            }
            return true;
        }
    }

    private record Step(Job job, int member, BACnetAddress to) {
    }

    private final DatabaseLogs logs;
    private final DecodeLimits decodeLimits;
    private final DefaultBACnetNode node;
    private final Supplier<CommunicationState> communication;
    private final TsmEvents tsmEvents;
    private final RecipientBindings bindings;
    private final Map<ObjectIdentifier, Job> jobs = new LinkedHashMap<>();
    private int inFlight;
    private boolean closed;

    LogReader(ServerContext context, Supplier<CommunicationState> communication, TsmEvents tsmEvents,
              RecipientBindings bindings) {
        this.logs = context.database().logs();
        this.decodeLimits = context.decodeLimits();
        this.node = context.node();
        this.communication = communication;
        this.tsmEvents = tsmEvents;
        this.bindings = bindings;
    }

    /** A log changed, or went: takes its new sample over, and forgets the one that it does not wait for now. */
    void objectChanged(ObjectIdentifier object) {
        if (!object.type().equals(ObjectType.TREND_LOG) && !object.type().equals(ObjectType.TREND_LOG_MULTIPLE)) {
            return;
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            DatabaseLogs.Waiting waiting = logs.waiting(object);
            Job job = jobs.get(object);
            if (waiting != null && job != null && job.waiting.sample() == waiting.sample()) {
                return;
            }
            if (job != null) {
                job.ended = true;
                jobs.remove(object);
            }
            if (waiting == null) {
                return;
            }
            jobs.put(object, new Job(waiting, System.nanoTime() + WAIT_NANOS));
        }
        run();
    }

    /** Sends what can go now, and ends the samples that are complete or too old. */
    void run() {
        long now = System.nanoTime();
        List<Step> steps = new ArrayList<>();
        List<Recipient> unknown = new ArrayList<>();
        List<Job> ended = new ArrayList<>();
        synchronized (this) {
            for (Job job : List.copyOf(jobs.values())) {
                if (now - job.deadline >= 0) {
                    end(job, ended);
                } else if (communication.get() == CommunicationState.ENABLED) {
                    prepare(job, now, steps, unknown);
                }
            }
        }
        unknown.stream().distinct().forEach(d -> bindings.ask(d, now));
        for (Step step : steps) {
            send(step).whenComplete((ack, failure) -> answered(step, ack, failure));
        }
        finish(ended);
    }

    /** Chooses the reads of a job that can go. Lock held. */
    private void prepare(Job job, long now, List<Step> steps, List<Recipient> unknown) {
        for (int i = 0; i < job.entries.length && inFlight < MAX_IN_FLIGHT; i++) {
            if (job.entries[i] != null || job.sent[i]) {
                continue;
            }
            Recipient device = device(job.member(i));
            BACnetAddress to = bindings.address(device, now);
            unknown.add(device); // asks when there is no address, or an old one
            if (to != null) {
                job.sent[i] = true;
                inFlight++;
                steps.add(new Step(job, i, to));
            }
        }
    }

    /** Fills what is missing. Lock held. */
    private void end(Job job, List<Job> ended) {
        for (int i = 0; i < job.entries.length; i++) {
            if (job.entries[i] == null) {
                job.entries[i] = TrendLogObject.error(ErrorClass.COMMUNICATION,
                        job.sent[i] || communication.get() != CommunicationState.ENABLED ? ErrorCode.TIMEOUT
                                : ErrorCode.UNKNOWN_DEVICE);
            }
        }
        job.ended = true;
        jobs.remove(job.waiting.log(), job);
        ended.add(job);
    }

    private void finish(List<Job> ended) {
        for (Job job : ended) {
            logs.finish(job.waiting, List.of(job.entries)); // nobody writes the entries of an ended job
        }
    }

    private static Recipient device(DeviceObjectPropertyReference member) {
        return new Recipient.OfDevice(member.deviceIdentifier().orElseThrow());
    }

    private static PropertyReference property(DeviceObjectPropertyReference m) {
        return m.propertyArrayIndex().map(i -> PropertyReference.of(m.propertyIdentifier(), i))
                .orElseGet(() -> PropertyReference.of(m.propertyIdentifier()));
    }

    private CompletableFuture<TransactionManager.Ack> send(Step step) {
        DeviceObjectPropertyReference m = step.job().member(step.member());
        try {
            byte[] params = PropertyCodec.encodeReadProperty(m.objectIdentifier(), property(m), CAPACITY);
            return node.submit(step.to(), ServiceChoice.READ_PROPERTY, params, DeviceObject.MAX_APDU,
                    Segmentation.UNKNOWN, false, tsmEvents);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e); // a read is never left under way
        }
    }

    private void answered(Step step, TransactionManager.Ack ack, Throwable failure) {
        DeviceObjectPropertyReference member = step.job().member(step.member());
        BACnetValue entry = failure == null ? value(member, ack.parameters()) : error(failure);
        List<Job> ended = new ArrayList<>();
        synchronized (this) {
            inFlight--;
            if (closed) {
                return;
            }
            if (!step.job().ended) {
                step.job().entries[step.member()] = entry;
                if (step.job().complete()) {
                    end(step.job(), ended);
                }
            }
        }
        if (failure != null && !(failure instanceof BACnetErrorException)
                && !(failure instanceof BACnetRejectException) && !(failure instanceof BACnetAbortException)) {
            bindings.doubt(device(member));
        }
        finish(ended);
        run(); // the reads that waited for this one
    }

    /** The value of an answer, or the error of one that a log cannot hold. */
    private BACnetValue value(DeviceObjectPropertyReference member, byte[] params) {
        try {
            PropertyCodec.ReadPropertyAck ack = PropertyCodec.decodeReadPropertyAck(params, decodeLimits);
            if (!ack.object().equals(member.objectIdentifier())
                    || !ack.property().equals(member.propertyIdentifier())) {
                return TrendLogObject.error(ErrorClass.COMMUNICATION, ErrorCode.OTHER);
            }
            if (ack.values().size() == 1 && DatabaseLogs.isLogDatum(ack.values().get(0))) {
                return ack.values().get(0);
            }
            return TrendLogObject.error(ErrorClass.PROPERTY, ErrorCode.INVALID_DATA_TYPE);
        } catch (DecodeException e) {
            return TrendLogObject.error(ErrorClass.COMMUNICATION, ErrorCode.OTHER);
        }
    }

    private static BACnetValue error(Throwable failure) {
        return switch (failure) {
            case BACnetErrorException e -> TrendLogObject.error(e.error().errorClass(), e.error().errorCode());
            case BACnetRejectException e -> TrendLogObject.error(ErrorClass.COMMUNICATION,
                    ErrorCode.byName("reject-" + e.reason().name()).orElse(ErrorCode.REJECT_OTHER));
            case BACnetAbortException e -> TrendLogObject.error(ErrorClass.COMMUNICATION,
                    ErrorCode.byName("abort-" + e.reason().name()).orElse(ErrorCode.ABORT_OTHER));
            default -> TrendLogObject.error(ErrorClass.COMMUNICATION, ErrorCode.TIMEOUT);
        };
    }

    /** Drops what waits; nothing is read any more. */
    synchronized void close() {
        closed = true;
        jobs.clear();
    }

    /** For tests: the samples that wait for other devices. */
    synchronized int pending() {
        return jobs.size();
    }
}
