package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.codec.ByteReader;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import java.util.ArrayList;
import java.util.List;

/**
 * The octets of a stored state: a version octet, then BACnet tagged data. Decoding is bounded and fails only with
 * {@link DecodeException}: the store is not trusted.
 */
final class StateCodec {

    static final int VERSION = 1;

    /** What a stored state describes. */
    static final int FIELDS = 0;
    static final int TOMBSTONE = 1;
    static final int CREATED = 2;
    static final int DEVICE = 3;

    /** Context tags of the groups: the creation data of a created object, and one changed field. */
    static final int CREATION_TAG = 1;
    static final int FIELD_TAG = 2;

    /** Octets that the stored records of one Event Log or Trend Log may have: the oldest records over it are not stored. */
    static final int LOG_RECORDS = 1 << 18;

    /** Octets a stored state may have on top of the largest File content. */
    static final int ENTRY_OVERHEAD = 1 << 20;

    private StateCodec() {
    }

    static byte[] encode(int kind, List<BACnetValue> body) {
        // unbounded here: an entry larger than what load accepts is refused before it reaches the store
        ByteWriter w = new ByteWriter(Integer.MAX_VALUE);
        w.u8(VERSION);
        ValueCodec.encode(w, new BACnetValue.Unsigned(kind));
        body.forEach(v -> ValueCodec.encode(w, v));
        return w.toByteArray();
    }

    /** A stored state taken apart. */
    record Entry(int kind, List<BACnetValue> body) {
    }

    static Entry decode(byte[] state, DecodeLimits limits) throws DecodeException {
        ByteReader r = new ByteReader(state);
        if (r.u8() != VERSION) {
            throw invalid("unknown version");
        }
        List<BACnetValue> values = ValueCodec.decodeAll(r, limits);
        if (values.isEmpty() || !(values.get(0) instanceof BACnetValue.Unsigned kind)
                || kind.value() < FIELDS || kind.value() > DEVICE) {
            throw invalid("unknown kind");
        }
        return new Entry((int) kind.value(), new ArrayList<>(values.subList(1, values.size())));
    }

    /** The element {@code i} of a group, of the class expected. */
    static <T extends BACnetValue> T element(List<BACnetValue> values, int i, Class<T> type) throws DecodeException {
        if (i >= values.size() || !type.isInstance(values.get(i))) {
            throw invalid("unexpected content");
        }
        return type.cast(values.get(i));
    }

    static DecodeException invalid(String what) {
        return new DecodeException(com.monindo.protocol.bacnet.RejectReason.INVALID_PARAMETER_DATA_TYPE,
                "stored state: " + what);
    }
}
