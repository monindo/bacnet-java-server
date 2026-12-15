package com.monindo.protocol.bacnet.server.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.ObjectType;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.TimeStamp;
import com.monindo.protocol.bacnet.codec.ByteWriter;
import com.monindo.protocol.bacnet.codec.ValueCodec;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScHostPort;
import com.monindo.protocol.bacnet.transport.sc.ScPeerStatus;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The exact octets of the constructed values the server builds (Network Port, time stamps, log records). */
class ServerValuesTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 13, 10, 20, 30, 450_000_000);
    private static final long AT_MILLIS = AT.toInstant(ZoneOffset.UTC).toEpochMilli();
    private static final byte[] VMAC = {1, 2, 3, 4, 5, 6};
    private static final byte[] UUID = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final ScHostPort IP_PEER = new ScHostPort(null, new byte[] {10, 0, 0, 7}, 47808);
    private static final ScHostPort NAMED_PEER = new ScHostPort("hub.example", null, 443);

    private static String hex(BACnetValue... values) {
        ByteWriter w = new ByteWriter(1024);
        for (BACnetValue v : values) {
            ValueCodec.encode(w, v);
        }
        return HexFormat.of().formatHex(w.toByteArray());
    }

    private static ScConnectionStatus status(int state, int errorCode, String details) {
        return new ScConnectionStatus(state, AT_MILLIS, ScConnectionStatus.NEVER, errorCode, details);
    }

    @Test
    void hubConnection() {
        assertThat(hex(ScPortValues.hubConnection(
                status(ScConnectionStatus.CONNECTED, ScConnectionStatus.NO_ERROR, ""), ZoneOffset.UTC)))
                .isEqualTo("09011ea47e0c0d07b40a141e2d1f2ea4ffffffffb4ffffffff2f");
        assertThat(hex(ScPortValues.hubConnection(
                status(ScConnectionStatus.FAILED_TO_CONNECT, 188, "TLS"), ZoneOffset.UTC)))
                .isEqualTo("09031ea47e0c0d07b40a141e2d1f2ea4ffffffffb4ffffffff2f3e910791bc3f4c00544c53");
    }

    @Test
    void hubFunctionConnection() {
        assertThat(hex(ScPortValues.hubFunctionConnection(new ScPeerStatus(
                status(ScConnectionStatus.CONNECTED, ScConnectionStatus.NO_ERROR, ""), null, IP_PEER, VMAC, UUID),
                ZoneOffset.UTC)))
                .isEqualTo("09011ea47e0c0d07b40a141e2d1f2ea4ffffffffb4ffffffff2f3e0e1c0a0000070f1abac03f4d06"
                        + "0102030405065d10000102030405060708090a0b0c0d0e0f");
        assertThat(hex(ScPortValues.hubFunctionConnection(new ScPeerStatus(
                status(ScConnectionStatus.DISCONNECTED_WITH_ERRORS, 201, "certificate"), null, NAMED_PEER, null,
                null), ZoneOffset.UTC)))
                .isEqualTo("09021ea47e0c0d07b40a141e2d1f2ea4ffffffffb4ffffffff2f3e0e2d0c006875622e6578616d70"
                        + "6c650f1a01bb3f4d060000000000005d10000000000000000000000000000000006e910491c96f7d"
                        + "0c006365727469666963617465");
    }

    @Test
    void directConnection() {
        assertThat(hex(ScPortValues.directConnection(new ScPeerStatus(
                status(ScConnectionStatus.CONNECTED, ScConnectionStatus.NO_ERROR, ""), null, null, null, null),
                ZoneOffset.UTC)))
                .isEqualTo("090019012ea47e0c0d07b40a141e2d2f3ea4ffffffffb4ffffffff3f");
        assertThat(hex(ScPortValues.directConnection(new ScPeerStatus(
                status(ScConnectionStatus.FAILED_TO_CONNECT, 194, "refused"), "wss://10.0.0.7:47808", IP_PEER, VMAC,
                UUID), ZoneOffset.UTC)))
                .isEqualTo("0d15007773733a2f2f31302e302e302e373a343738303819032ea47e0c0d07b40a141e2d2f3ea4ff"
                        + "ffffffb4ffffffff3f4e0e1c0a0000070f1abac04f5d060102030405066d10000102030405060708"
                        + "090a0b0c0d0e0f7e910791c27f8d080072656675736564");
    }

    @Test
    void failedRequest() {
        assertThat(hex(ScPortValues.failedRequest(
                new ScFailedRequest(AT_MILLIS, NAMED_PEER, VMAC, UUID, 184, "bad certificate"), ZoneOffset.UTC)))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e0e2d0c006875622e6578616d706c650f1a01bb1f2d060102030405"
                        + "063d10000102030405060708090a0b0c0d0e0f4e910791b84f5d1000626164206365727469666963"
                        + "617465");
        assertThat(hex(ScPortValues.failedRequest(
                new ScFailedRequest(AT_MILLIS, IP_PEER, null, null, 201, ""), ZoneOffset.UTC)))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e0e1c0a0000070f1abac01f4e910491c94f");
    }

    @Test
    void health() {
        assertThat(hex(ScPortValues.health(AT_MILLIS, ErrorClass.OBJECT.value(), ErrorCode.SUCCESS.value(), -1, null,
                ZoneOffset.UTC)))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e910191541f");
        assertThat(hex(ScPortValues.health(AT_MILLIS, ErrorClass.PROPERTY.value(),
                ErrorCode.VALUE_OUT_OF_RANGE.value(), PropertyIdentifier.SC_HEARTBEAT_TIMEOUT.value(), "too low",
                ZoneOffset.UTC)))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e910291251f2b4000133d0800746f6f206c6f77");
    }

    @Test
    void dateTimesAndTimeStamps() {
        assertThat(hex(ServerValues.dateTime(AT))).isEqualTo("a47e0c0d07b40a141e2d");
        assertThat(hex(ServerValues.optionalDateTime(null))).isEqualTo("a4ffffffffb4ffffffff");
        assertThat(hex(ServerValues.timeStampValue(new TimeStamp.OfTime(ServerValues.time(AT))))).isEqualTo("0c0a141e2d");
        assertThat(hex(ServerValues.timeStampValue(new TimeStamp.OfSequenceNumber(300)))).isEqualTo("1a012c");
        assertThat(hex(ServerValues.timeStampValue(ServerValues.stamp(AT)))).isEqualTo("2ea47e0c0d07b40a141e2d2f");
        assertThat(hex(ServerValues.timeStampValue(ServerValues.UNSPECIFIED_STAMP))).isEqualTo("2ea4ffffffffb4ffffffff2f");
    }

    private static String record(TrendLogObject.Kind kind, BACnetValue datum, BACnetValue.BitString flags,
                                 ErrorClass errorClass, ErrorCode errorCode) {
        List<BACnetValue> item = EventAndLogAnswers.logRecord(
                new TrendLogObject.LogRecord(1, AT, kind, datum, flags, errorClass, errorCode));
        return hex(item.toArray(BACnetValue[]::new));
    }

    private static String data(BACnetValue datum) {
        return record(TrendLogObject.Kind.DATA, datum, null, null, null);
    }

    @Test
    void logRecords() {
        BACnetValue.BitString flags = new BACnetValue.BitString(true, false, false, true);
        assertThat(data(new BACnetValue.Bool(true))).isEqualTo("0ea47e0c0d07b40a141e2d0f1e19011f");
        assertThat(data(new BACnetValue.Real(21.5f))).isEqualTo("0ea47e0c0d07b40a141e2d0f1e2c41ac00001f");
        assertThat(data(new BACnetValue.Enumerated(3))).isEqualTo("0ea47e0c0d07b40a141e2d0f1e39031f");
        assertThat(data(new BACnetValue.Unsigned(70_000))).isEqualTo("0ea47e0c0d07b40a141e2d0f1e4b0111701f");
        assertThat(data(new BACnetValue.Signed(-129))).isEqualTo("0ea47e0c0d07b40a141e2d0f1e5aff7f1f");
        assertThat(data(new BACnetValue.BitString(true, false, true, false, true, false, true, false, true)))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e6b07aa801f");
        assertThat(data(BACnetValue.Null.INSTANCE)).isEqualTo("0ea47e0c0d07b40a141e2d0f1e781f");
        assertThat(record(TrendLogObject.Kind.STATUS, new BACnetValue.BitString(false, true, false), null, null, null))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e0a05401f");
        assertThat(record(TrendLogObject.Kind.FAILURE, null, flags, ErrorClass.PROPERTY, ErrorCode.UNKNOWN_PROPERTY))
                .isEqualTo("0ea47e0c0d07b40a141e2d0f1e8e910291208f1f2a0490");
    }

    @Test
    void logDeviceObjectProperty() {
        TrendLogObject log = new TrendLogObject(LocalObject.trendLog(1, "log")
                .logDeviceObjectProperty(ObjectIdentifier.of(ObjectType.ANALOG_INPUT, 1),
                        PropertyIdentifier.PRESENT_VALUE)
                .build());
        assertThat(hex(log.read(PropertyIdentifier.LOG_DEVICE_OBJECT_PROPERTY))).isEqualTo("0c000000011955");
    }
}
