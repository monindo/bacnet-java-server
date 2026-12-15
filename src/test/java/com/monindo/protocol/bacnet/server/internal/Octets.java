package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** The content octets of context-tagged primitives, for expected values. */
final class Octets {

    private Octets() {
    }

    static byte[] real(float value) {
        return ByteBuffer.allocate(4).putFloat(value).array();
    }

    static byte[] unsigned(long value) {
        byte[] b = BigInteger.valueOf(value).toByteArray();
        return b.length > 1 && b[0] == 0 ? Arrays.copyOfRange(b, 1, b.length) : b;
    }

    static byte[] objectIdentifier(ObjectIdentifier id) {
        return ByteBuffer.allocate(4).putInt(id.encoded()).array();
    }

    static byte[] bitString(BACnetValue.BitString bits) {
        int octets = (bits.length() + 7) / 8;
        byte[] out = new byte[octets + 1];
        out[0] = (byte) (octets * 8 - bits.length());
        for (int i = 0; i < bits.length(); i++) {
            if (bits.get(i)) {
                out[1 + i / 8] |= (byte) (0x80 >>> (i % 8));
            }
        }
        return out;
    }
}
