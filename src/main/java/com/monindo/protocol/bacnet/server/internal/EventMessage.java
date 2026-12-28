package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.apdu.AlarmEventCodec;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.EncodeException;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.type.NotificationParameters;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * The parameters of one event notification: of the server's own, or of one that it received. All octets after the
 * process identifier stay as they are, so what the server passes on is what it received.
 */
final class EventMessage {

    /** The most octets of parameters that one unsegmented request of this server carries. */
    static final int MAX_LENGTH = DeviceObject.MAX_APDU - 4;
    private static final int MAX_PROCESS_LENGTH = 5;

    private final AlarmEventCodec.EventNotificationData data;
    private final byte[] rest;
    /** The object whose buffer-ready event this is, or {@code null}: only for a notification of the server's own. */
    private final ObjectIdentifier fullLog;

    private EventMessage(AlarmEventCodec.EventNotificationData data, byte[] rest, ObjectIdentifier fullLog) {
        this.data = data;
        this.rest = rest;
        this.fullLog = fullLog;
    }

    /**
     * A transition or an acknowledgement of an object of the server. An acknowledgement has no Ack Required, From State
     * or event values.
     *
     * @throws EncodeException when the notification does not fit in one APDU
     */
    static EventMessage own(ObjectIdentifier device, EventTransition t, int priority, boolean ackRequired) {
        boolean ack = t.acknowledgement();
        AlarmEventCodec.EventNotificationData data = new AlarmEventCodec.EventNotificationData(0, device, t.object(),
                t.stamp(), t.notificationClass(), priority, t.eventType(), null, t.notifyType(),
                ack ? null : ackRequired, t.from(), t.to(), ack || t.values() == null ? null : eventValues(t.values()));
        byte[] encoded = AlarmEventCodec.encodeEventNotification(data, MAX_LENGTH - MAX_PROCESS_LENGTH + 2);
        return new EventMessage(data, Arrays.copyOfRange(encoded, 2, encoded.length),
                t.values() instanceof NotificationParameters.OfBufferReady b
                        ? b.value().bufferProperty().objectIdentifier() : null);
    }

    private static List<BACnetValue> eventValues(NotificationParameters values) {
        BACnetValue encoded = NotificationParameters.TYPE.encode(values);
        return encoded instanceof BACnetValue.ValueList l ? l.values() : List.of(encoded);
    }

    /** A notification from the network, whose parameters are checked. */
    static EventMessage received(byte[] parameters, DecodeLimits limits) throws DecodeException {
        AlarmEventCodec.EventNotificationData data = AlarmEventCodec.decodeEventNotification(parameters, limits);
        int length = parameters[0] & 0x07; // of the process identifier: 1 to 4 octets in every valid request
        if ((parameters[0] & 0xF8) != 0x08 || length > 4) {
            throw new DecodeException(RejectReason.INVALID_TAG, "process-identifier");
        }
        return new EventMessage(data, Arrays.copyOfRange(parameters, 1 + length, parameters.length), null);
    }

    long processIdentifier() {
        return data.processId();
    }

    ObjectIdentifier initiatingDevice() {
        return data.initiatingDevice();
    }

    ObjectIdentifier eventObject() {
        return data.eventObject();
    }

    EventState toState() {
        return data.toState();
    }

    int priority() {
        return data.priority();
    }

    /** Whether this event says that the log {@code log} filled up. */
    boolean tellsAbout(ObjectIdentifier log) {
        return log.equals(fullLog);
    }

    /** The parameters with another process identifier: nothing else changes. */
    byte[] parameters(long processIdentifier) {
        ByteWriter w = new ByteWriter(MAX_PROCESS_LENGTH);
        ValueCodec.writeContextUnsigned(w, 0, processIdentifier);
        byte[] process = w.toByteArray();
        byte[] out = Arrays.copyOf(process, process.length + rest.length);
        System.arraycopy(rest, 0, out, process.length, rest.length);
        return out;
    }

    /** Stands for the whole content, with the process identifier. */
    String digest() {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(parameters(data.processId())));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the runtime", e);
        }
    }

    /** Whether the parameters can be sent on, whatever process identifier they get. */
    boolean fits() {
        return rest.length + MAX_PROCESS_LENGTH <= MAX_LENGTH;
    }
}
