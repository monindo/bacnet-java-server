package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.ListElementPolicy;
import com.monindo.protocol.bacnet.server.RemoteRequest;
import com.monindo.protocol.bacnet.type.AuditLogQueryAck;
import com.monindo.protocol.bacnet.type.AuditLogQueryRequest;
import com.monindo.protocol.bacnet.type.AuditNotificationRequest;
import com.monindo.protocol.bacnet.type.AuthRequest;
import com.monindo.protocol.bacnet.type.AuthResponse;
import com.monindo.protocol.bacnet.type.LifeSafetyOperationRequest;
import com.monindo.protocol.bacnet.type.PrivateTransfer;
import com.monindo.protocol.bacnet.type.TextMessage;
import com.monindo.protocol.bacnet.type.WhoAmIRequest;
import com.monindo.protocol.bacnet.type.WriteGroupRequest;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * What the application installed for the services the server only executes on its behalf. Every member but the list
 * policy is {@code null} when the application installed nothing: the service is then not executed.
 */
public record ServiceHandlers(
        ListElementPolicy listElements,
        Function<RemoteRequest<PrivateTransfer>, Optional<PrivateTransfer>> privateTransfer,
        Predicate<RemoteRequest<TextMessage>> textMessage,
        Predicate<RemoteRequest<LifeSafetyOperationRequest>> lifeSafety,
        Consumer<RemoteRequest<WriteGroupRequest>> writeGroup,
        boolean acceptNonStandardWriteGroup,
        Consumer<RemoteRequest<YouAreRequest>> youAre,
        Consumer<RemoteRequest<WhoAmIRequest>> whoAmI,
        Predicate<RemoteRequest<AuditNotificationRequest>> auditNotification,
        Function<RemoteRequest<AuditLogQueryRequest>, Optional<AuditLogQueryAck>> auditLogQuery,
        Function<RemoteRequest<AuthRequest>, Optional<AuthResponse>> authRequest) {

    /** BACnetServicesSupported positions of the services these handlers execute. */
    int[] services() {
        List<Integer> bits = new ArrayList<>();
        if (privateTransfer != null) {
            bits.add(18);
            bits.add(30);
        }
        if (textMessage != null) {
            bits.add(19);
            bits.add(31);
        }
        if (lifeSafety != null) {
            bits.add(37);
        }
        if (writeGroup != null) {
            bits.add(40);
        }
        if (auditNotification != null) {
            bits.add(44);
            bits.add(46);
        }
        if (auditLogQuery != null) {
            bits.add(45);
        }
        if (whoAmI != null) {
            bits.add(47);
        }
        if (youAre != null) {
            bits.add(48);
        }
        if (authRequest != null) {
            bits.add(49);
        }
        return bits.stream().mapToInt(Integer::intValue).toArray();
    }
}
