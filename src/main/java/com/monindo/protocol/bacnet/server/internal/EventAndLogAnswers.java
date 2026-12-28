package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.AlarmEventCodec;
import com.monindo.protocol.bacnet.apdu.RangeCodec;
import com.monindo.protocol.bacnet.AlarmSummary;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EnrollmentFilter;
import com.monindo.protocol.bacnet.EnrollmentSummary;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.EventInformation;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.EventSummary;
import com.monindo.protocol.bacnet.EventTransitions;
import com.monindo.protocol.bacnet.NotifyType;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyReference;
import com.monindo.protocol.bacnet.ReadRangeResult;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.type.LogData;
import com.monindo.protocol.bacnet.type.LogDatum;
import com.monindo.protocol.bacnet.type.LogMultipleDatum;
import com.monindo.protocol.bacnet.type.LogMultipleRecord;
import com.monindo.protocol.bacnet.type.LogStatus;
import com.monindo.protocol.bacnet.type.StatusFlags;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The answers of ReadRange (on the Log_Buffer of a Trend Log or an Event Log), GetEventInformation, GetAlarmSummary and
 * GetEnrollmentSummary, built from the object database's state. ReadRange and GetEventInformation are trimmed to the
 * octets the requester can receive (its max-APDU and accepted segments): the items that do not fit are left out and
 * more-items or more-events is set, so the requester asks for the rest. At least one item is kept when any is
 * selected; if even that one does not fit, the delivery path refuses the answer with an Abort as for any long answer.
 */
final class EventAndLogAnswers {

    /** Room for the largest item-count and first-sequence-number encodings above those of the empty answer. */
    private static final int READ_RANGE_MARGIN = 10;
    private static final int SIZE_CAPACITY = 1 << 20;

    private EventAndLogAnswers() {
    }

    // ---- ReadRange ----------------------------------------------------------------------------------------------

    /**
     * The fields of a BACnetLogRecord: {@code [0] timestamp}, {@code [1] log-datum} and the optional
     * {@code [2] status-flags} of the logged object. A Trend Log Multiple has a BACnetLogMultipleRecord:
     * {@code [0] timestamp} and {@code [1] log-data}. A log status has the same octets in both.
     */
    static List<BACnetValue> logRecord(TrendLogObject.LogRecord r) {
        if (r.kind() == TrendLogObject.Kind.MEMBERS) {
            return ((BACnetValue.ValueList) LogMultipleRecord.TYPE.encode(new LogMultipleRecord(
                    ServerValues.dateTimeOf(r.time()), new LogData.OfLogData(((BACnetValue.ValueList) r.datum())
                            .values().stream().map(EventAndLogAnswers::memberDatum).toList())))).values();
        }
        LogDatum datum = switch (r.kind()) {
            case STATUS -> new LogDatum.OfLogStatus(logStatus((BACnetValue.BitString) r.datum()));
            case MEMBERS -> throw new IllegalStateException("encoded above");
            case FAILURE -> new LogDatum.OfFailure(new BACnetError(r.errorClass(), r.errorCode()));
            case DATA -> switch (r.datum()) {
                case BACnetValue.Bool b -> new LogDatum.OfBooleanValue(b.value());
                case BACnetValue.Real f -> new LogDatum.OfRealValue(f.value());
                case BACnetValue.Enumerated e -> new LogDatum.OfEnumeratedValue(e.value());
                case BACnetValue.Unsigned u -> new LogDatum.OfUnsignedValue(u.value());
                case BACnetValue.Signed s -> new LogDatum.OfIntegerValue(s.value());
                case BACnetValue.BitString bits -> new LogDatum.OfBitstringValue(bits);
                default -> new LogDatum.OfNullValue(); // the only other datum a log accepts
            };
        };
        return ((BACnetValue.ValueList) com.monindo.protocol.bacnet.type.LogRecord.TYPE.encode(
                new com.monindo.protocol.bacnet.type.LogRecord(ServerValues.dateTimeOf(r.time()), datum,
                        Optional.ofNullable(r.statusFlags()).map(EventAndLogAnswers::statusFlags)))).values();
    }

    /** The entry of one member in a record of a Trend Log Multiple. */
    private static LogMultipleDatum memberDatum(BACnetValue entry) {
        return switch (entry) {
            case BACnetValue.Bool b -> new LogMultipleDatum.OfBooleanValue(b.value());
            case BACnetValue.Real f -> new LogMultipleDatum.OfRealValue(f.value());
            case BACnetValue.Enumerated e -> new LogMultipleDatum.OfEnumeratedValue(e.value());
            case BACnetValue.Unsigned u -> new LogMultipleDatum.OfUnsignedValue(u.value());
            case BACnetValue.Signed s -> new LogMultipleDatum.OfIntegerValue(s.value());
            case BACnetValue.BitString bits -> new LogMultipleDatum.OfBitstringValue(bits);
            case BACnetValue.Constructed error -> new LogMultipleDatum.OfFailure(new BACnetError(
                    ErrorClass.of(((BACnetValue.Enumerated) error.values().get(0)).value()),
                    ErrorCode.of(((BACnetValue.Enumerated) error.values().get(1)).value())));
            default -> new LogMultipleDatum.OfNullValue(); // the only other datum a log accepts
        };
    }

    private static LogStatus logStatus(BACnetValue.BitString bits) {
        return new LogStatus(bits.get(0), bits.get(1), bits.get(2));
    }

    private static StatusFlags statusFlags(BACnetValue.BitString bits) {
        return new StatusFlags(bits.get(0), bits.get(1), bits.get(2), bits.get(3));
    }

    /**
     * The ReadRange-ACK of a selection, trimmed to {@code budget} octets of parameters. Reading forwards (or the whole
     * list) keeps the oldest records selected; reading backwards keeps the newest, those next to the reference.
     */
    static ReadRangeResult readRange(ObjectIdentifier object, PropertyReference property,
                                     RecordBuffer.Selection<? extends RecordBuffer.Entry> selection, int budget) {
        List<? extends RecordBuffer.Entry> records = selection.records();
        int n = records.size();
        if (n == 0) {
            return new ReadRangeResult(object, property, false, false, false, 0, List.of(), OptionalLong.empty());
        }
        ReadRangeResult empty = new ReadRangeResult(object, property, false, false, false, 0, List.of(),
                OptionalLong.empty());
        int used = RangeCodec.encodeReadRangeAck(empty, SIZE_CAPACITY).length + READ_RANGE_MARGIN;
        List<List<BACnetValue>> items = new ArrayList<>(); // only as many as the answer can hold
        for (int i = 0; i < n; i++) {
            List<BACnetValue> item = records.get(selection.backwards() ? n - 1 - i : i).encoded();
            int size = encodedSize(item);
            if (!items.isEmpty() && used + size > budget) {
                break;
            }
            used += size;
            items.add(item);
        }
        int kept = items.size();
        if (selection.backwards()) {
            Collections.reverse(items);
        }
        int from = selection.backwards() ? n - kept : 0;
        List<BACnetValue> data = new ArrayList<>();
        for (List<BACnetValue> item : items) {
            data.addAll(item);
        }
        int firstIndex = selection.firstIndex() + from;
        OptionalLong firstSequence = selection.withSequenceNumber()
                ? OptionalLong.of(records.get(from).sequence()) : OptionalLong.empty();
        return new ReadRangeResult(object, property, firstIndex == 0,
                firstIndex + kept == selection.bufferCount(), kept < n, kept, data, firstSequence);
    }

    private static int encodedSize(List<BACnetValue> values) {
        ByteWriter w = new ByteWriter(SIZE_CAPACITY);
        for (BACnetValue v : values) {
            ValueCodec.encode(w, v);
        }
        return w.toByteArray().length;
    }

    // ---- GetEventInformation -----------------------------------------------------------------------------------

    /**
     * GetEventInformation: the objects with event reporting whose state is not normal or that have an
     * unacknowledged transition, in Object_List order, after {@code lastReceived} (from the start when it is
     * {@code null} or no longer served), as many as fit in {@code budget} octets; more-events when some were left out.
     */
    static EventInformation eventInformation(List<ObjectDatabase.EventView> views, ObjectIdentifier lastReceived,
                                             int budget) {
        int start = 0;
        if (lastReceived != null) {
            for (int i = 0; i < views.size(); i++) {
                if (views.get(i).object().equals(lastReceived)) {
                    start = i + 1;
                    break;
                }
            }
        }
        List<EventSummary> candidates = new ArrayList<>();
        for (ObjectDatabase.EventView v : views.subList(start, views.size())) {
            if (!v.state().equals(EventState.NORMAL) || !v.acked().equals(EventTransitions.ALL)) {
                candidates.add(new EventSummary(v.object(), v.state(), v.acked(), v.stamps(),
                        v.reporting().notifyType(), v.reporting().eventEnable(), v.reporting().priorities()));
            }
        }
        int emptySize = AlarmEventCodec.encodeGetEventInformationAck(new EventInformation(List.of(), true),
                SIZE_CAPACITY).length;
        int used = emptySize;
        List<EventSummary> kept = new ArrayList<>();
        for (EventSummary s : candidates) {
            int size = summarySize(s, emptySize);
            if (!kept.isEmpty() && used + size > budget) {
                break;
            }
            used += size;
            kept.add(s);
        }
        return new EventInformation(kept, kept.size() < candidates.size());
    }

    private static int summarySize(EventSummary s, int emptySize) {
        return AlarmEventCodec.encodeGetEventInformationAck(new EventInformation(List.of(s), true),
                SIZE_CAPACITY).length - emptySize;
    }

    // ---- GetAlarmSummary / GetEnrollmentSummary ------------------------------------------------------------------

    /** GetAlarmSummary: the objects reporting alarms (Notify_Type alarm) whose state is not normal. */
    static List<AlarmSummary> alarmSummary(List<ObjectDatabase.EventView> views) {
        List<AlarmSummary> out = new ArrayList<>();
        for (ObjectDatabase.EventView v : views) {
            if (v.reporting().notifyType().equals(NotifyType.ALARM) && !v.state().equals(EventState.NORMAL)) {
                out.add(new AlarmSummary(v.object(), v.state(), v.acked()));
            }
        }
        return out;
    }

    /**
     * GetEnrollmentSummary: the objects with event reporting that pass every filter given. A recipient
     * filter compares the recipient and the process identifier with the destinations of the Notification Class of the
     * object. The priority of an enrollment is the one of the transition to its current state.
     */
    static List<EnrollmentSummary> enrollmentSummary(List<ObjectDatabase.EventView> views, EnrollmentFilter f) {
        List<EnrollmentSummary> out = new ArrayList<>();
        for (ObjectDatabase.EventView v : views) {
            boolean allAcked = v.acked().equals(EventTransitions.ALL);
            boolean ackOk = switch (f.acknowledgment()) {
                case ALL -> true;
                case ACKED -> allAcked;
                case NOT_ACKED -> !allAcked;
            };
            int priority = v.reporting().priorities().get(EventStateMachine.transition(v.state())).intValue();
            if (!ackOk || !notifies(v, f.recipient()) || !stateMatches(f.eventState(), v.state())
                    || (f.eventType() != null && !f.eventType().equals(v.reporting().eventType()))
                    || (f.priority() != null && (priority < f.priority().min() || priority > f.priority().max()))
                    || (f.notificationClass().isPresent()
                    && f.notificationClass().getAsLong() != v.reporting().notificationClass())) {
                continue;
            }
            out.add(new EnrollmentSummary(v.object(), v.reporting().eventType(), v.state(), priority,
                    OptionalLong.of(v.reporting().notificationClass())));
        }
        return out;
    }

    /** Whether the object notifies {@code wanted}, or {@code wanted} is {@code null}. */
    private static boolean notifies(ObjectDatabase.EventView v, EnrollmentFilter.RecipientProcess wanted) {
        if (wanted == null) {
            return true;
        }
        Recipient recipient = switch (wanted.recipient()) {
            case EnrollmentFilter.Recipient.Device d -> new Recipient.OfDevice(d.device());
            case EnrollmentFilter.Recipient.Address a -> new Recipient.OfAddress(new Address(a.network(), a.mac()));
        };
        return v.recipients().stream().anyMatch(d -> d.processIdentifier() == wanted.processId()
                && d.recipient().equals(recipient));
    }

    private static boolean stateMatches(EnrollmentFilter.EventStateFilter filter, EventState state) {
        if (filter == null) {
            return true;
        }
        boolean normal = state.equals(EventState.NORMAL);
        boolean fault = state.equals(EventState.FAULT);
        return switch (filter) {
            case ALL -> true;
            case NORMAL -> normal;
            case FAULT -> fault;
            case OFFNORMAL -> !normal && !fault;
            case ACTIVE -> !normal;
        };
    }
}
