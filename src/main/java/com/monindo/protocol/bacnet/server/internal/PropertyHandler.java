package com.monindo.protocol.bacnet.server.internal;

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
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.server.RemoteWrite;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
            TrendLogObject.Selection selection = database.logs().readRange(req.object(), req.property(),
                    req.range());
            ReadRangeResult result = EventAndLogAnswers.readRange(req.object(), req.property(), selection,
                    answerBudget(c));
            return new Answer(null, RangeCodec.encodeReadRangeAck(result, capacity), null);
        } catch (PropertyException e) {
            return error(invokeId, service, e.error());
        }
    }

    /** A write and the policy's verdict on it: why it refused, or {@code null}. */
    private record Checked(RemoteWrite write, long priority, String what, String refused) {

        boolean permitted() {
            return refused == null;
        }
    }

    /** One write from the network: policy first, then the property model's checks. {@code null} on success. */
    private BACnetError write(BACnetAddress source, PropertyCodec.WriteRequest req) {
        Checked checked = check(source, req);
        return checked.permitted() ? apply(checked) : deny(checked);
    }

    private Checked check(BACnetAddress source, PropertyCodec.WriteRequest req) {
        ObjectIdentifier object = database.resolve(req.object());
        Priority priority = req.priority() >= 1 && req.priority() <= 16 ? Priority.of((int) req.priority()) : null;
        RemoteWrite w = new RemoteWrite(Instant.now(), source, object, req.reference(), req.value(), priority,
                requester(source));
        WritePolicy policy = config.writePolicy();
        String refused = refusal(policy::permits, w, "write policy", policy == WritePolicy.denyAll(), source,
                w.requester() != null);
        String what = object + " " + req.reference().property().name()
                + (priority != null ? " @" + priority.level() : "");
        return new Checked(w, req.priority(), what, refused);
    }

    private BACnetError deny(Checked checked) {
        stats.writesDenied.increment();
        diagnostics.emit(Kind.WRITE_DENIED, checked.write().peer(), checked.what() + ": " + checked.refused());
        return new BACnetError(ErrorClass.SECURITY, ErrorCode.WRITE_ACCESS_DENIED);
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
        Consumer<RemoteWrite> listener = config.writeListener();
        if (listener != null) {
            callback(() -> listener.accept(checked.write()));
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
                return refusal.apply(deny(first), from);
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
                        return refusal.apply(checked.get(end).permitted() ? DEVICE_BUSY : deny(checked.get(end)), end);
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
