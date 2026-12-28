package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.FileWritePolicy;
import com.monindo.protocol.bacnet.server.RemoteFileWrite;
import com.monindo.protocol.bacnet.server.WriteHandler;
import com.monindo.protocol.bacnet.server.WritePolicy;
import com.monindo.protocol.bacnet.apdu.PropertyCodec;
import com.monindo.protocol.bacnet.apdu.RangeCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ReadRangeResult;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * ReadProperty, ReadPropertyMultiple, WriteProperty, WritePropertyMultiple and ReadRange (request workers).
 */
final class PropertyHandler extends ServiceHandler {

    PropertyHandler(ServerContext context) {
        super(context);
    }


    /** ReadProperty. */
    Answer readProperty(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int service = c.serviceChoice();
        int invokeId = c.invokeId();
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        PropertyCodec.ReadRequest req = PropertyCodec.decodeReadProperty(c.parameters(), decodeLimits);
        try {
            BACnetValue value = database.read(req.object(), req.reference());
            ObjectIdentifier echoed = database.resolve(req.object());
            return new Answer(null, PropertyCodec.encodeReadPropertyAck(echoed, req.reference(), value,
                    capacity), null);
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
    }

    /** ReadPropertyMultiple. */
    Answer readPropertyMultiple(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        List<PropertyCodec.ObjectReads> specs = PropertyCodec.decodeReadPropertyMultiple(c.parameters(),
                decodeLimits);
        List<PropertyCodec.ObjectResults> results = database.readMultiple(specs);
        return new Answer(null, PropertyCodec.encodeReadPropertyMultipleAck(results, capacity), null);
    }

    /** WriteProperty. */
    Answer writeProperty(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int service = c.serviceChoice();
        int invokeId = c.invokeId();
        PropertyCodec.WriteRequest req = PropertyCodec.decodeWriteProperty(c.parameters(), decodeLimits);
        if (persistence != null) {
            return store(source, c, List.of(req), (error, i) -> error(invokeId, service, error));
        }
        BACnetError err = write(source, req);
        return err == null ? Answer.of(new Apdu.SimpleAck(invokeId, service)) : error(invokeId, service, err);
    }

    /** WritePropertyMultiple. */
    Answer writePropertyMultiple(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int service = c.serviceChoice();
        int invokeId = c.invokeId();
        List<PropertyCodec.WriteRequest> reqs = PropertyCodec.decodeWritePropertyMultiple(c.parameters(),
                decodeLimits);
        if (persistence != null) {
            return store(source, c, reqs, (error, i) -> Answer.of(new Apdu.Error(invokeId, service,
                    PropertyCodec.encodeWritePropertyMultipleError(error, reqs.get(i).object(),
                            reqs.get(i).reference()))));
        }
        for (PropertyCodec.WriteRequest req : reqs) {
            BACnetError err = write(source, req);
            if (err != null) {
                // stop at the first failure; earlier writes stay.
                return Answer.of(new Apdu.Error(invokeId, service,
                        PropertyCodec.encodeWritePropertyMultipleError(err, req.object(), req.reference())));
            }
        }
        return Answer.of(new Apdu.SimpleAck(invokeId, service));
    }

    /** ReadRange. */
    Answer readRange(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int service = c.serviceChoice();
        int invokeId = c.invokeId();
        int capacity = limits.maxSegmentsPerResponse() * DeviceObject.MAX_APDU;
        RangeCodec.ReadRangeRequest req = RangeCodec.decodeReadRange(c.parameters(), decodeLimits);
        try {
            RecordBuffer.Selection<? extends RecordBuffer.Entry> selection = database.logs().readRange(req.object(), req.property(),
                    req.range());
            ReadRangeResult result = EventAndLogAnswers.readRange(req.object(), req.property(), selection,
                    answerBudget(c));
            return new Answer(null, RangeCodec.encodeReadRangeAck(result, capacity), null);
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
    }

    /**
     * A write and the verdicts on it before it is applied: why the policy refused it, or {@code null}; the error of the
     * property model's check or of the write handler, or {@code null}. Both are {@code null} without a handler, or
     * when the handler accepted the write.
     */
    private record Checked(RemoteWrite write, long priority, String what, String refused, BACnetError error) {

        boolean permitted() {
            return refused == null && error == null;
        }
    }

    /**
     * One write from the network: policy first, then, with a write handler, the property model's check on a copy and
     * the handler, then the property model's checks as it is applied. {@code null} on success.
     */
    private BACnetError write(BACnetAddress source, PropertyCodec.WriteRequest req) {
        Checked checked = check(source, req);
        return checked.permitted() ? apply(checked) : failure(checked);
    }

    /** The error of a write that was not applied; a refusal of the policy is counted and reported here. */
    private BACnetError failure(Checked checked) {
        return checked.refused() != null ? deny(checked) : checked.error();
    }

    private Checked check(BACnetAddress source, PropertyCodec.WriteRequest req) {
        ObjectIdentifier object = database.resolve(req.object());
        Priority priority = req.priority() >= 1 && req.priority() <= 16 ? Priority.of((int) req.priority()) : null;
        RemoteWrite w = new RemoteWrite(Instant.now(), source, object, req.reference(), req.value(), priority,
                requester(source));
        WritePolicy policy = config.access().writePolicy();
        String refused = refusal(policy::permits, w, "write policy", policy == WritePolicy.denyAll(), source,
                w.requester() != null);
        if (refused == null && isFileSize(w)) {
            // A shorter file loses content: whoever may not write the content may not do this either.
            FileWritePolicy files = config.access().fileWritePolicy();
            refused = refusal(files::permits, shortened(w), "file-write policy", files == FileWritePolicy.denyAll(),
                    source, w.requester() != null);
        }
        if (refused == null) {
            refused = refusedTarget(w);
        }
        String what = object + " " + req.reference().property().name()
                + (priority != null ? " @" + priority.level() : "");
        WriteHandler handler = config.access().writeHandler();
        BACnetError error = refused == null && handler != null ? handled(handler, w, req.priority(), what) : null;
        return new Checked(w, req.priority(), what, refused, error);
    }

    /**
     * Asks the write handler about a permitted write, after the property model's check on a private copy. The worker
     * waits for the handler, up to the limit. {@code null} when the write may be applied, else the error to answer.
     */
    private BACnetError handled(WriteHandler handler, RemoteWrite w, long priority, String what) {
        try {
            if (!database.trial(w.object(), w.property(), w.value(), priority)) {
                return null; // no private copy: applied as without a handler
            }
        } catch (PropertyException e) {
            return e.error(); // the model refuses it: the handler never sees it
        }
        Optional<BACnetError> outcome;
        try {
            CompletionStage<Optional<BACnetError>> stage = handler.handle(w);
            if (stage == null) {
                stats.listenerFailures.increment();
                return refusedByHandler(w, what, "the write handler returned no stage", HANDLER_FAILED);
            }
            outcome = stage.toCompletableFuture().get(limits.maxWriteHandlerTime().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return refusedByHandler(w, what, "the write handler did not finish in time", HANDLER_FAILED);
        } catch (ExecutionException | CancellationException e) {
            return refusedByHandler(w, what, "the write handler failed", HANDLER_FAILED);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the server is closing
            return refusedByHandler(w, what, "the server closed while the write handler worked", HANDLER_FAILED);
        } catch (RuntimeException e) {
            stats.listenerFailures.increment();
            return refusedByHandler(w, what, "the write handler threw " + e.getClass().getSimpleName(),
                    HANDLER_FAILED);
        }
        if (outcome == null) {
            stats.listenerFailures.increment();
            return refusedByHandler(w, what, "the write handler gave no outcome", HANDLER_FAILED);
        }
        return outcome.map(error -> refusedByHandler(w, what, "refused by the write handler", error)).orElse(null);
    }

    private BACnetError refusedByHandler(RemoteWrite w, String what, String reason, BACnetError error) {
        stats.writesDenied.increment();
        diagnostics.emit(Kind.WRITE_DENIED, w.peer(), what + ": " + reason);
        return error;
    }

    private BACnetError deny(Checked checked) {
        stats.writesDenied.increment();
        diagnostics.emit(Kind.WRITE_DENIED, checked.write().peer(), checked.what() + ": " + checked.refused());
        return new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
    }

    private static boolean isFileSize(RemoteWrite w) {
        return w.object().type().equals(ObjectType.FILE) && w.property().property().equals(PropertyIdentifier.FILE_SIZE);
    }

    /** A write of File_Size as a file write: no data, at the new end of the file. */
    private static RemoteFileWrite shortened(RemoteWrite w) {
        long size = w.value() instanceof BACnetValue.Unsigned u ? u.value() : 0;
        return new RemoteFileWrite(w.time(), w.peer(), w.object(), size, new BACnetValue.OctetString(new byte[0]),
                w.requester());
    }

    private BACnetError apply(Checked checked) {
        RemoteWrite w = checked.write();
        try {
            database.write(w.object(), w.property(), w.value(), checked.priority());
        } catch (PropertyException e) {
            return e.error();
        }
        accepted(checked);
        return null;
    }

    private void accepted(Checked checked) {
        stats.writesAccepted.increment();
        diagnostics.emit(Kind.WRITE_ACCEPTED, checked.write().peer(), checked.what());
        Consumer<RemoteWrite> listener = config.access().writeListener();
        if (listener != null) {
            callback(() -> listener.accept(checked.write()));
        }
        Consumer<RemoteFileWrite> files = config.access().fileWriteListener();
        if (files != null && isFileSize(checked.write())) {
            callback(() -> files.accept(shortened(checked.write())));
        }
    }

    /**
     * The writes of a request on a server with a state store. The successful prefix is committed as one batch, then
     * answered as without a store; a failed commit applies nothing and names the first element. A write to the Network
     * Port, which is not stored, ends the batch before it: the writes after it make another batch.
     *
     * @param refusal the answer for an error on the element of that index
     */
    private Answer store(BACnetAddress source, Apdu.ConfirmedRequest c, List<PropertyCodec.WriteRequest> reqs,
                         BiFunction<BACnetError, Integer, Answer> refusal) {
        Answer ack = Answer.of(new Apdu.SimpleAck(c.invokeId(), c.serviceChoice()));
        // The policy is asked before the store is taken, so that a slow policy delays no other peer's write.
        List<Checked> checked = new ArrayList<>(reqs.size());
        for (PropertyCodec.WriteRequest req : reqs) {
            Checked one = check(source, req);
            checked.add(one);
            if (!one.permitted()) {
                break;
            }
        }
        int[] next = {0};
        while (next[0] < checked.size()) {
            int from = next[0];
            Checked first = checked.get(from);
            if (!first.permitted()) {
                return refusal.apply(failure(first), from);
            }
            if (database.isNetworkPort(first.write().object())) {
                BACnetError error = apply(first);
                if (error != null) {
                    return refusal.apply(error, from);
                }
                next[0] = from + 1;
                continue;
            }
            Answer answer = persistence.execute(source, c, () -> refusal.apply(DEVICE_BUSY, from), tx -> {
                int k = from;
                BACnetError failed = null;
                for (; k < checked.size() && checked.get(k).permitted()
                        && !database.isNetworkPort(checked.get(k).write().object()); k++) {
                    RemoteWrite w = checked.get(k).write();
                    try {
                        tx.write(w.object(), w.property(), w.value(), checked.get(k).priority());
                    } catch (PropertyException e) {
                        failed = e.error();
                        break;
                    }
                }
                int end = k;
                BACnetError error = failed;
                return (committed, late) -> {
                    if (!committed) {
                        return refusal.apply(STORE_FAILED, from);
                    }
                    checked.subList(from, end).forEach(this::accepted);
                    if (error != null) {
                        return refusal.apply(error, end);
                    }
                    if (end == reqs.size()) {
                        return ack;
                    }
                    if (late) {
                        return refusal.apply(checked.get(end).permitted() ? DEVICE_BUSY : failure(checked.get(end)),
                                end);
                    }
                    next[0] = end;
                    return null;
                };
            });
            if (answer != null) {
                return answer;
            }
        }
        return ack;
    }
}
