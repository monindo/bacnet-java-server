package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.type.WriteGroupLayout;
import com.monindo.protocol.bacnet.apdu.WriteGroupCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.server.RemoteRequest;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.type.AuditLogQueryAck;
import com.monindo.protocol.bacnet.type.AuditLogQueryRequest;
import com.monindo.protocol.bacnet.type.AuditNotificationRequest;
import com.monindo.protocol.bacnet.type.AuthRequest;
import com.monindo.protocol.bacnet.type.AuthResponse;
import com.monindo.protocol.bacnet.type.Datatype;
import com.monindo.protocol.bacnet.type.LifeSafetyOperationRequest;
import com.monindo.protocol.bacnet.type.PrivateTransfer;
import com.monindo.protocol.bacnet.type.PrivateTransferError;
import com.monindo.protocol.bacnet.type.TextMessage;
import com.monindo.protocol.bacnet.type.WriteGroupRequest;
import com.monindo.protocol.bacnet.type.WhoAmIRequest;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * PrivateTransfer, TextMessage, LifeSafetyOperation, WriteGroup, You-Are, the audit services and AuthRequest: the
 * server decodes them and the application decides. Without a handler the service is not executed.
 */
final class MessageHandler extends ServiceHandler {

    private final ServiceHandlers handlers;
    private final RateLimiter unconfirmed;

    MessageHandler(ServerContext context) {
        super(context);
        this.handlers = context.config().handlers();
        this.unconfirmed = new RateLimiter(limits.maxRequestsPerSecond());
    }

    Answer privateTransfer(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.privateTransfer() == null) {
            return unrecognized(source, c);
        }
        PrivateTransfer request = ServiceCodec.decode(PrivateTransfer.TYPE, c.parameters(), decodeLimits);
        Optional<PrivateTransfer> result = ask(handlers.privateTransfer(), request(source, true, request));
        if (result.isEmpty()) {
            denied(source, c.serviceChoice(), "vendor " + request.vendorId() + " service " + request.serviceNumber());
            return Answer.of(new Apdu.Error(c.invokeId(), c.serviceChoice(), ServiceCodec.encode(
                    PrivateTransferError.TYPE, new PrivateTransferError(SERVICE_REQUEST_DENIED, request.vendorId(),
                            request.serviceNumber(), Optional.empty()), 64)));
        }
        accepted(source, c.serviceChoice(), "vendor " + request.vendorId() + " service " + request.serviceNumber());
        return complex(c, PrivateTransfer.TYPE, result.get());
    }

    Answer textMessage(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.textMessage() == null) {
            return unrecognized(source, c);
        }
        TextMessage request = ServiceCodec.decode(TextMessage.TYPE, c.parameters(), decodeLimits);
        return decide(source, c, handlers.textMessage(), request, "from " + request.textMessageSourceDevice());
    }

    Answer lifeSafetyOperation(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.lifeSafety() == null) {
            return unrecognized(source, c);
        }
        LifeSafetyOperationRequest request =
                ServiceCodec.decode(LifeSafetyOperationRequest.TYPE, c.parameters(), decodeLimits);
        if (request.objectIdentifier().isPresent() && !database.contains(request.objectIdentifier().get())) {
            return error(c.invokeId(), c.serviceChoice(),
                    new BACnetError(ErrorClass.OBJECT, ErrorCode.UNKNOWN_OBJECT));
        }
        return decide(source, c, handlers.lifeSafety(), request, "operation " + request.request());
    }

    Answer auditNotification(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.auditNotification() == null) {
            return unrecognized(source, c);
        }
        AuditNotificationRequest request =
                ServiceCodec.decode(AuditNotificationRequest.TYPE, c.parameters(), decodeLimits);
        return decide(source, c, handlers.auditNotification(), request,
                request.notifications().size() + " notifications");
    }

    Answer auditLogQuery(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.auditLogQuery() == null) {
            return unrecognized(source, c);
        }
        AuditLogQueryRequest request = ServiceCodec.decode(AuditLogQueryRequest.TYPE, c.parameters(), decodeLimits);
        Optional<AuditLogQueryAck> result = ask(handlers.auditLogQuery(), request(source, true, request));
        if (result.isEmpty()) {
            denied(source, c.serviceChoice(), request.auditLog().toString());
            return error(c.invokeId(), c.serviceChoice(), SERVICE_REQUEST_DENIED);
        }
        accepted(source, c.serviceChoice(), request.auditLog().toString());
        return complex(c, AuditLogQueryAck.TYPE, result.get());
    }

    Answer authRequest(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        if (handlers.authRequest() == null) {
            return unrecognized(source, c);
        }
        AuthRequest request = ServiceCodec.decode(AuthRequest.TYPE, c.parameters(), decodeLimits);
        Optional<AuthResponse> result = ask(handlers.authRequest(), request(source, true, request));
        if (result.isEmpty()) {
            denied(source, c.serviceChoice(), "token request");
            return error(c.invokeId(), c.serviceChoice(), SERVICE_REQUEST_DENIED);
        }
        accepted(source, c.serviceChoice(), "token request");
        return complex(c, AuthResponse.TYPE, result.get());
    }

    /** The unconfirmed services of this handler; {@code false} for any other. */
    boolean onUnconfirmed(BACnetAddress source, Apdu.UnconfirmedRequest u) throws DecodeException {
        byte[] params = u.parameters();
        switch (u.serviceChoice()) {
            case ServiceChoice.UNCONFIRMED_PRIVATE_TRANSFER -> {
                Function<RemoteRequest<PrivateTransfer>, Optional<PrivateTransfer>> h = handlers.privateTransfer();
                tell(source, h == null ? null : r -> h.apply(r), PrivateTransfer.TYPE, params);
            }
            case ServiceChoice.UNCONFIRMED_TEXT_MESSAGE -> {
                Predicate<RemoteRequest<TextMessage>> h = handlers.textMessage();
                tell(source, h == null ? null : r -> h.test(r), TextMessage.TYPE, params);
            }
            case ServiceChoice.UNCONFIRMED_AUDIT_NOTIFICATION -> {
                Predicate<RemoteRequest<AuditNotificationRequest>> h = handlers.auditNotification();
                tell(source, h == null ? null : r -> h.test(r), AuditNotificationRequest.TYPE, params);
            }
            case ServiceChoice.WRITE_GROUP -> writeGroup(source, params);
            case ServiceChoice.YOU_ARE -> youAre(source, params);
            case ServiceChoice.WHO_AM_I -> tell(source, handlers.whoAmI(), WhoAmIRequest.TYPE, params);
            default -> {
                return false;
            }
        }
        return true;
    }

    private void writeGroup(BACnetAddress source, byte[] params) throws DecodeException {
        Consumer<RemoteRequest<WriteGroupRequest>> listener = handlers.writeGroup();
        if (listener == null) {
            return;
        }
        if (!unconfirmed.tryAcquire()) {
            stats.datagramsDropped.increment();
            diagnostics.emit(Kind.RATE_LIMITED, source, "unconfirmed service rate limit");
            return;
        }
        WriteGroupCodec.Decoded decoded = WriteGroupCodec.decode(params, handlers.acceptNonStandardWriteGroup(),
                decodeLimits);
        if (decoded.layout() != WriteGroupLayout.STANDARD) {
            diagnostics.emit(Kind.NON_STANDARD_ENCODING, source, "write-group accepted in a non-standard layout: "
                    + decoded.layout().description());
        }
        RemoteRequest<WriteGroupRequest> request = request(source, false, decoded.request());
        callback(() -> listener.accept(request));
    }

    /** You-Are reaches the application only when it names this vendor and model. */
    private void youAre(BACnetAddress source, byte[] params) throws DecodeException {
        if (handlers.youAre() == null) {
            return;
        }
        YouAreRequest request = ServiceCodec.decode(YouAreRequest.TYPE, params, decodeLimits);
        if (request.vendorId() == config.identity().vendorId() && request.modelName().text().equals(config.identity().modelName())) {
            tell(source, handlers.youAre(), YouAreRequest.TYPE, params);
        }
    }

    private <T> void tell(BACnetAddress source, Consumer<RemoteRequest<T>> handler, Datatype<T> type, byte[] params)
            throws DecodeException {
        if (handler == null) {
            return;
        }
        if (!unconfirmed.tryAcquire()) {
            stats.datagramsDropped.increment();
            diagnostics.emit(Kind.RATE_LIMITED, source, "unconfirmed service rate limit");
            return;
        }
        RemoteRequest<T> request = request(source, false, ServiceCodec.decode(type, params, decodeLimits));
        callback(() -> handler.accept(request));
    }

    private static <T> RemoteRequest<T> request(BACnetAddress source, boolean confirmed, T request) {
        return new RemoteRequest<>(Instant.now(), source, confirmed, request);
    }

    /** Runs a handler that gives the answer; an exception is a refusal. */
    private <T, R> Optional<R> ask(Function<T, Optional<R>> handler, T request) {
        try {
            Optional<R> result = handler.apply(request);
            return result != null ? result : Optional.empty();
        } catch (RuntimeException e) {
            stats.listenerFailures.increment();
            return Optional.empty();
        }
    }

    private <T> Answer decide(BACnetAddress source, Apdu.ConfirmedRequest c, Predicate<RemoteRequest<T>> handler,
                              T request, String what) {
        String refused = refusal(handler, request(source, true, request), "service handler", false, source, true);
        if (refused != null) {
            denied(source, c.serviceChoice(), what + ": " + refused);
            return error(c.invokeId(), c.serviceChoice(), SERVICE_REQUEST_DENIED);
        }
        accepted(source, c.serviceChoice(), what);
        return Answer.of(new Apdu.SimpleAck(c.invokeId(), c.serviceChoice()));
    }

    private <T> Answer complex(Apdu.ConfirmedRequest c, Datatype<T> type, T value) {
        return new Answer(null, ServiceCodec.encode(type, value, answerBudget(c)), null);
    }

    private Answer unrecognized(BACnetAddress source, Apdu.ConfirmedRequest c) {
        diagnostics.emit(Kind.REQUEST_REJECTED, source, "confirmed service "
                + ServiceChoice.confirmedName(c.serviceChoice()));
        return Answer.of(new Apdu.Reject(c.invokeId(), (int) RejectReason.UNRECOGNIZED_SERVICE.value()));
    }

    private void accepted(BACnetAddress source, int service, String what) {
        diagnostics.emit(Kind.SERVICE_ACCEPTED, source, ServiceChoice.confirmedName(service) + " " + what);
    }

    private void denied(BACnetAddress source, int service, String what) {
        diagnostics.emit(Kind.SERVICE_DENIED, source, ServiceChoice.confirmedName(service) + " " + what);
    }
}
