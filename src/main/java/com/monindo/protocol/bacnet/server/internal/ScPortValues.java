package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.transport.sc.ScConnectionStatus;
import com.monindo.protocol.bacnet.transport.sc.ScFailedRequest;
import com.monindo.protocol.bacnet.transport.sc.ScHostPort;
import com.monindo.protocol.bacnet.transport.sc.ScPeerStatus;
import com.monindo.protocol.bacnet.type.DateTime;
import com.monindo.protocol.bacnet.type.Health;
import com.monindo.protocol.bacnet.type.HostAddress;
import com.monindo.protocol.bacnet.type.HostNPort;
import com.monindo.protocol.bacnet.type.SCDirectConnection;
import com.monindo.protocol.bacnet.type.SCFailedConnectionRequest;
import com.monindo.protocol.bacnet.type.SCHubConnection;
import com.monindo.protocol.bacnet.type.SCHubFunctionConnection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

/** The values of the Network Port's constructed types (135-2020cc, clause 21), from the status of the transport. */
final class ScPortValues {

    private ScPortValues() {
    }

    /** BACnetSCHubConnection (primary and failover hub connection status). */
    static BACnetValue hubConnection(ScConnectionStatus s, ZoneId zone) {
        Optional<BACnetError> error = error(s);
        return SCHubConnection.TYPE.encode(new SCHubConnection(s.state(), dateTime(s.connectedAtMillis(), zone),
                dateTime(s.disconnectedAtMillis(), zone), error, details(error, s.errorDetails())));
    }

    /** BACnetSCHubFunctionConnection: an unknown VMAC or UUID is all zeros. */
    static BACnetValue hubFunctionConnection(ScPeerStatus p, ZoneId zone) {
        ScConnectionStatus s = p.status();
        Optional<BACnetError> error = error(s);
        return SCHubFunctionConnection.TYPE.encode(new SCHubFunctionConnection(s.state(),
                dateTime(s.connectedAtMillis(), zone), dateTime(s.disconnectedAtMillis(), zone), hostNPort(p.peer()),
                new BACnetValue.OctetString(p.vmac() == null ? new byte[6] : p.vmac()),
                new BACnetValue.OctetString(p.uuid() == null ? new byte[16] : p.uuid()),
                error, details(error, s.errorDetails())));
    }

    /** BACnetSCDirectConnection: the URI is an empty string for an accepted connection (12.56.Y22). */
    static BACnetValue directConnection(ScPeerStatus p, ZoneId zone) {
        ScConnectionStatus s = p.status();
        Optional<BACnetError> error = error(s);
        return SCDirectConnection.TYPE.encode(new SCDirectConnection(
                BACnetValue.CharacterString.of(p.uri() == null ? "" : p.uri()), s.state(),
                dateTime(s.connectedAtMillis(), zone), dateTime(s.disconnectedAtMillis(), zone),
                Optional.ofNullable(p.peer()).map(ScPortValues::hostNPort), octets(p.vmac()), octets(p.uuid()),
                error, details(error, s.errorDetails())));
    }

    /** BACnetSCFailedConnectionRequest: the error is required. */
    static BACnetValue failedRequest(ScFailedRequest r, ZoneId zone) {
        return SCFailedConnectionRequest.TYPE.encode(new SCFailedConnectionRequest(dateTime(r.atMillis(), zone),
                hostNPort(r.peer()), octets(r.vmac()), octets(r.uuid()), bacnetError(r.errorCode()),
                text(r.errorDetails())));
    }

    /**
     * BACnetHealth (Current_Health, Command_Validation_Result). {@code errorClass}/{@code errorCode} of the result,
     * {@code property} (-1 when absent) and {@code details} ({@code null} when absent).
     */
    static BACnetValue health(long atMillis, long errorClass, long errorCode, long property, String details,
                              ZoneId zone) {
        return Health.TYPE.encode(new Health(dateTime(atMillis, zone),
                new BACnetError(ErrorClass.of(errorClass), ErrorCode.of(errorCode)),
                property >= 0 ? Optional.of(PropertyIdentifier.of(property)) : Optional.empty(),
                Optional.ofNullable(details).map(BACnetValue.CharacterString::of)));
    }

    /** The Annex AB codes 0..199 are COMMUNICATION errors; the certificate codes 200..204 are SECURITY errors. */
    static long errorClassOf(int code) {
        return code >= 200 && code <= 204 ? ErrorClass.SECURITY.value() : ErrorClass.COMMUNICATION.value();
    }

    private static BACnetError bacnetError(int code) {
        return new BACnetError(ErrorClass.of(errorClassOf(code)), ErrorCode.of(code));
    }

    /** 12.56.Y21: the error is absent while the state is NOT_CONNECTED or CONNECTED. */
    private static Optional<BACnetError> error(ScConnectionStatus s) {
        return s.errorCode() != ScConnectionStatus.NO_ERROR && s.state() != ScConnectionStatus.NOT_CONNECTED
                && s.state() != ScConnectionStatus.CONNECTED ? Optional.of(bacnetError(s.errorCode()))
                : Optional.empty();
    }

    /** The error details go with the error. */
    private static Optional<BACnetValue.CharacterString> details(Optional<BACnetError> error, String details) {
        return error.isPresent() ? text(details) : Optional.empty();
    }

    private static Optional<BACnetValue.CharacterString> text(String text) {
        return text.isEmpty() ? Optional.empty() : Optional.of(BACnetValue.CharacterString.of(text));
    }

    private static Optional<BACnetValue.OctetString> octets(byte[] octets) {
        return Optional.ofNullable(octets).map(BACnetValue.OctetString::new);
    }

    private static HostNPort hostNPort(ScHostPort peer) {
        HostAddress host = peer.ip() != null
                ? new HostAddress.OfIpAddress(new BACnetValue.OctetString(peer.ip()))
                : new HostAddress.OfName(BACnetValue.CharacterString.of(peer.name()));
        return new HostNPort(host, peer.port());
    }

    /** Every field unspecified for {@code millis} &lt; 0 (never). */
    private static DateTime dateTime(long millis, ZoneId zone) {
        return ServerValues.dateTimeOf(
                millis < 0 ? null : LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone));
    }
}
