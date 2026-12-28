package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.RangeSpec;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The Log_Buffer of a Trend Log or an Event Log: records with a sequence number, which is Total_Record_Count when the
 * record was added (1 to 4294967295, then 1 again). The log object decides when a record is added or removed.
 * Accessed under the {@link ObjectDatabase} lock.
 */
final class RecordBuffer<R extends RecordBuffer.Entry> {

    private static final long UNSIGNED32_MAX = 0xFFFF_FFFFL;

    /** One record of a log. */
    interface Entry {
        long sequence();

        LocalDateTime time();

        /** The fields of the record, as ReadRange returns them. */
        List<BACnetValue> encoded();
    }

    /** The records a ReadRange selects, oldest first, and their position in the buffer. */
    record Selection<E extends Entry>(List<E> records, int firstIndex, int bufferCount, boolean withSequenceNumber,
                     boolean backwards) {
    }

    private final ArrayDeque<R> records;
    private long total;

    RecordBuffer(int size) {
        this.records = new ArrayDeque<>(Math.min(size, 1_024));
    }

    RecordBuffer(RecordBuffer<R> o) {
        this.records = new ArrayDeque<>(o.records);
        this.total = o.total;
    }

    int size() {
        return records.size();
    }

    /** Total_Record_Count. */
    long total() {
        return total;
    }

    /** Counts one more record: its sequence number. */
    long next() {
        total = total >= UNSIGNED32_MAX ? 1 : total + 1;
        return total;
    }

    void add(R entry) {
        records.addLast(entry);
    }

    void removeOldest() {
        records.removeFirst();
    }

    void clear() {
        records.clear();
    }

    /** The records, oldest first. */
    List<R> all() {
        return List.copyOf(records);
    }

    /** Takes the place of the records and of Total_Record_Count. */
    void restore(List<R> entries, long totalRecordCount) {
        records.clear();
        records.addAll(entries);
        total = totalRecordCount;
    }

    /** The part of the buffer from {@code from} to before {@code to}. */
    private record Slice(int from, int to) {
        static final Slice NONE = new Slice(0, 0);
    }

    /**
     * The records a ReadRange range selects (before any size limit), oldest first. By position the reference is a
     * 1-based index; by sequence number the record with that number must be in the buffer; by time the records after
     * (positive count) or before (negative count) the reference are taken. A reference that selects nothing gives an
     * empty selection.
     *
     * @throws PropertyException services / parameter-out-of-range for a by-time reference that is not a fully
     *                           specified date and time
     */
    Selection<R> select(RangeSpec range) throws PropertyException {
        List<R> all = new ArrayList<>(records);
        Slice s;
        boolean withSequence = true;
        boolean backwards = false;
        switch (range) {
            case RangeSpec.All ignored -> {
                s = new Slice(0, all.size());
                withSequence = false;
            }
            case RangeSpec.ByPosition r -> {
                backwards = r.count() < 0;
                boolean inside = r.referenceIndex() >= 1 && r.referenceIndex() <= all.size();
                backwards &= inside;
                s = slice(all.size(), inside ? (int) r.referenceIndex() - 1 : -1, r.count());
                withSequence = false;
            }
            case RangeSpec.BySequenceNumber r -> {
                backwards = r.count() < 0;
                s = slice(all.size(), indexOf(all, r.referenceSequenceNumber()), r.count());
            }
            case RangeSpec.ByTime r -> {
                LocalDateTime reference = ServerValues.localDateTime(r.date(), r.time());
                if (reference == null) {
                    throw new PropertyException(ErrorClass.SERVICES, ErrorCode.PARAMETER_OUT_OF_RANGE);
                }
                backwards = r.count() < 0;
                s = slice(all.size(), backwards ? lastBefore(all, reference) : firstAfter(all, reference), r.count());
            }
        }
        return new Selection<>(List.copyOf(all.subList(s.from(), s.to())), s.from(), all.size(), withSequence, backwards);
    }

    /** {@code count} records from the reference on, or up to it when the count is negative. */
    private static Slice slice(int size, int reference, int count) {
        if (reference < 0) {
            return Slice.NONE;
        }
        return count < 0 ? new Slice(Math.max(0, reference + count + 1), reference + 1)
                : new Slice(reference, (int) Math.min(size, (long) reference + count));
    }

    private static int indexOf(List<? extends Entry> all, long sequence) {
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).sequence() == sequence) {
                return i;
            }
        }
        return -1;
    }

    private static int firstAfter(List<? extends Entry> all, LocalDateTime reference) {
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).time().isAfter(reference)) {
                return i;
            }
        }
        return -1;
    }

    private static int lastBefore(List<? extends Entry> all, LocalDateTime reference) {
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).time().isBefore(reference)) {
                return i;
            }
        }
        return -1;
    }
}
