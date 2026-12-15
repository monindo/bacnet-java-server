package com.monindo.protocol.bacnet.server.internal;

import java.util.Optional;
import java.time.LocalTime;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.type.SubscribeCOVPropertyMultipleRequest;
import com.monindo.protocol.bacnet.type.SubscribeCOVPropertyMultipleError;
import com.monindo.protocol.bacnet.type.FailedCOVSubscription;
import com.monindo.protocol.bacnet.type.COVNotificationValue;
import com.monindo.protocol.bacnet.type.COVNotificationMultipleRequest;
import com.monindo.protocol.bacnet.type.COVNotification;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.apdu.CovCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyValue;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.EncodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.transport.Link;
import com.monindo.protocol.bacnet.Segmentation;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.tsm.TsmEvents;
import java.util.List;
import java.util.function.Supplier;
import com.monindo.protocol.bacnet.tsm.TsmEvents;

/**
 * COV: subscriptions (request workers) and the notifications the server initiates.
 */
final class CovHandler extends ServiceHandler {

    private final DefaultBACnetNode node;
    private final Supplier<Link> link;
    private final Outbox outbox;
    private final Supplier<CommunicationState> communication;
    private final TsmEvents tsmEvents;
    private final CovEngine cov;

    CovHandler(ServerContext context, DefaultBACnetNode node, Supplier<Link> link, Outbox outbox,
               Supplier<CommunicationState> communication, TsmEvents tsmEvents) {
        super(context);
        this.node = node;
        this.link = link;
        this.outbox = outbox;
        this.communication = communication;
        this.tsmEvents = tsmEvents;
        this.cov = new CovEngine(database, limits, new CovEngine.Notifier() {
            @Override
            public void notify(BACnetAddress subscriber, boolean confirmed, long processId, ObjectIdentifier object,
                               long timeRemaining, List<PropertyValue> values) {
                sendNotification(subscriber, confirmed, processId, object, timeRemaining, values);
            }

            @Override
            public void notifyMultiple(BACnetAddress subscriber, boolean confirmed, long processId,
                                       ObjectIdentifier object, long timeRemaining, List<PropertyValue> values,
                                       boolean timestamped) {
                sendMultiple(subscriber, confirmed, processId, object, timeRemaining, values, timestamped);
            }
        }, System::nanoTime);
    }

    /** The subscriptions. */
    CovEngine engine() {
        return cov;
    }

    /** SubscribeCOV and SubscribeCOVProperty; the initial notification follows the answer. */
    Answer subscribe(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int service = c.serviceChoice();
        int invokeId = c.invokeId();
        CovCodec.SubscribeRequest req = service == ServiceChoice.SUBSCRIBE_COV
                ? CovCodec.decodeSubscribeCov(c.parameters(), decodeLimits)
                : CovCodec.decodeSubscribeCovProperty(c.parameters(), decodeLimits);
        BACnetError err = cov.subscribe(source, req);
        if (err != null) {
            return error(invokeId, service, err);
        }
        diagnostics.emit(Kind.COV_SUBSCRIPTION, source, (req.cancellation() ? "cancelled " : "accepted ")
                + req.object());
        Runnable after = req.cancellation() ? null : () -> cov.sendInitial(source, req);
        return new Answer(new Apdu.SimpleAck(invokeId, service), null, after);
    }

    /** SubscribeCOVPropertyMultiple; the initial notifications follow the answer. */
    Answer subscribeMultiple(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        SubscribeCOVPropertyMultipleRequest req =
                ServiceCodec.decode(SubscribeCOVPropertyMultipleRequest.TYPE, c.parameters(), decodeLimits);
        CovEngine.Refusal refusal = cov.subscribeMultiple(source, req);
        if (refusal != null) {
            SubscribeCOVPropertyMultipleError error = new SubscribeCOVPropertyMultipleError(
                    Optional.of(refusal.error()), Optional.of(new FailedCOVSubscription(refusal.object(),
                            refusal.property(), refusal.error())));
            return Answer.of(new Apdu.Error(c.invokeId(), c.serviceChoice(),
                    ServiceCodec.encode(SubscribeCOVPropertyMultipleError.TYPE, error, 128)));
        }
        diagnostics.emit(Kind.COV_SUBSCRIPTION, source, "multiple subscription of process "
                + req.subscriberProcessIdentifier());
        return new Answer(new Apdu.SimpleAck(c.invokeId(), c.serviceChoice()), null,
                () -> cov.sendInitialMultiple(source, req));
    }

    private void sendMultiple(BACnetAddress subscriber, boolean confirmed, long processId, ObjectIdentifier object,
                              long timeRemaining, List<PropertyValue> values, boolean timestamped) {
        if (link.get() == null || communication.get() != CommunicationState.ENABLED) {
            return;
        }
        LocalTime now = LocalTime.now();
        Optional<BACnetValue.Time> time = timestamped
                ? Optional.of(new BACnetValue.Time(now.getHour(), now.getMinute(), now.getSecond(),
                        now.getNano() / 10_000_000))
                : Optional.empty();
        List<COVNotificationValue> notified = values.stream().map(v -> new COVNotificationValue(
                v.reference().property(), v.reference().arrayIndex().isPresent()
                        ? Optional.of(v.reference().arrayIndex().getAsLong()) : Optional.empty(),
                v.value(), time)).toList();
        byte[] params;
        try {
            params = ServiceCodec.encode(COVNotificationMultipleRequest.TYPE, new COVNotificationMultipleRequest(
                    processId, database.deviceIdentifier(), timeRemaining, Optional.empty(),
                    List.of(new COVNotification(object, notified))), DeviceObject.MAX_APDU - 4);
        } catch (EncodeException e) {
            stats.covNotificationsFailed.increment();
            diagnostics.emit(Kind.COV_SUBSCRIPTION, subscriber, "notification too long for " + object);
            return;
        }
        deliver(subscriber, confirmed, ServiceChoice.UNCONFIRMED_COV_NOTIFICATION_MULTIPLE,
                ServiceChoice.CONFIRMED_COV_NOTIFICATION_MULTIPLE, object, params);
    }

    void sendNotification(BACnetAddress subscriber, boolean confirmed, long processId,
                                  ObjectIdentifier object, long timeRemaining, List<PropertyValue> values) {
        if (link.get() == null) {
            return;
        }
        if (communication.get() != CommunicationState.ENABLED) {
            return; // no COV notification while initiation is disabled
        }
        byte[] params;
        try {
            params = CovCodec.encodeCovNotification(processId, database.deviceIdentifier(), object, timeRemaining,
                    values, DeviceObject.MAX_APDU - 4);
        } catch (EncodeException e) {
            stats.covNotificationsFailed.increment();
            diagnostics.emit(Kind.COV_SUBSCRIPTION, subscriber, "notification too long for " + object);
            return;
        }
        deliver(subscriber, confirmed, ServiceChoice.UNCONFIRMED_COV_NOTIFICATION,
                ServiceChoice.CONFIRMED_COV_NOTIFICATION, object, params);
    }

    private void deliver(BACnetAddress subscriber, boolean confirmed, int unconfirmedService, int confirmedService,
                         ObjectIdentifier object, byte[] params) {
        stats.covNotificationsSent.increment();
        if (!confirmed) {
            outbox.send(subscriber, Frames.unicast(subscriber, false,
                    new Apdu.UnconfirmedRequest(unconfirmedService, params)));
            return;
        }
        node.submit(subscriber, confirmedService, params, DeviceObject.MAX_APDU,
                        Segmentation.UNKNOWN, false, tsmEvents)
                .whenComplete((ack, failure) -> {
                    if (failure != null) {
                        stats.covNotificationsFailed.increment();
                        diagnostics.emit(Kind.COV_SUBSCRIPTION, subscriber, "confirmed notification for " + object
                                + " not acknowledged: " + failure.getClass().getSimpleName());
                    }
                });
    }
}
