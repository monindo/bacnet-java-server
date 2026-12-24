package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.BACnetServer.IAmReply;
import com.monindo.protocol.bacnet.apdu.DiscoveryCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.apdu.ServiceCodec;
import com.monindo.protocol.bacnet.type.WhoAmIRequest;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.util.function.Supplier;

/**
 * Who-Is / I-Am and Who-Has / I-Have (receive thread), under the I-Am rate limit.
 */
final class DiscoveryHandler extends ServiceHandler {

    private final Outbox outbox;
    private final Supplier<CommunicationState> communication;
    private final RateLimiter iAmLimiter;

    DiscoveryHandler(ServerContext context, Outbox outbox, Supplier<CommunicationState> communication, RateLimiter iAmLimiter) {
        super(context);
        this.outbox = outbox;
        this.communication = communication;
        this.iAmLimiter = iAmLimiter;
    }

    boolean inRange(java.util.OptionalLong low, java.util.OptionalLong high) {
        if (low.isEmpty()) {
            return true;
        }
        int instance = config.identity().instance();
        return instance >= low.getAsLong() && instance <= high.getAsLong(); // inclusive
    }

    void onWhoIs(BACnetAddress source, DiscoveryCodec.WhoIs whoIs) {
        if (!inRange(whoIs.low(), whoIs.high())) {
            return;
        }
        if (!iAmLimiter.tryAcquire()) {
            drop(Kind.RATE_LIMITED, source, "I-Am rate limit");
            return;
        }
        announce(source, new Apdu.UnconfirmedRequest(ServiceChoice.I_AM, iAmParameters()));
    }

    void onWhoHas(BACnetAddress source, DiscoveryCodec.WhoHas whoHas) {
        if (!inRange(whoHas.low(), whoHas.high())) {
            return;
        }
        ObjectIdentifier found;
        String name;
        if (whoHas.object() != null) {
            found = database.contains(whoHas.object()) ? database.resolve(whoHas.object()) : null;
            name = found != null ? database.nameOf(found) : null;
        } else {
            name = whoHas.name().text();
            found = name != null ? database.findByName(name) : null;
        }
        if (found == null || name == null) {
            return;
        }
        if (communication.get() != CommunicationState.ENABLED) {
            return; // I-Have is not sent while initiation is disabled
        }
        if (!iAmLimiter.tryAcquire()) {
            drop(Kind.RATE_LIMITED, source, "I-Have rate limit");
            return;
        }
        byte[] params = DiscoveryCodec.encodeIHave(database.deviceIdentifier(), found,
                BACnetValue.CharacterString.of(name));
        announce(source, new Apdu.UnconfirmedRequest(ServiceChoice.I_HAVE, params));
    }

    byte[] iAmParameters() {
        return DiscoveryCodec.encodeIAm(database.deviceIdentifier(), DeviceObject.MAX_APDU,
                DeviceObject.segmentation(config.limits()), config.identity().vendorId());
    }

    /** Sends an I-Am or I-Have so that the requester receives it. */
    void announce(BACnetAddress requester, Apdu.UnconfirmedRequest apdu) {
        stats.iAmSent.increment();
        if (config.iAmReply() == IAmReply.UNICAST || requester.isRemote()) {
            outbox.send(requester, Frames.unicast(requester, false, apdu));
        } else {
            outbox.sendToLocalNetwork(Frames.broadcast(false, apdu));
        }
    }

    void broadcastIAm() {
        stats.iAmSent.increment();
        // a virtual device announces itself to the whole internetwork: its local network is inside the gateway
        outbox.sendToLocalNetwork(Frames.broadcast(globalAnnouncements(),
                new Apdu.UnconfirmedRequest(ServiceChoice.I_AM, iAmParameters())));
    }

    void broadcastWhoAmI(String serialNumber) {
        WhoAmIRequest request = new WhoAmIRequest(config.identity().vendorId(),
                BACnetValue.CharacterString.of(config.identity().modelName()), BACnetValue.CharacterString.of(serialNumber));
        outbox.sendToLocalNetwork(Frames.broadcast(false, new Apdu.UnconfirmedRequest(ServiceChoice.WHO_AM_I,
                ServiceCodec.encode(WhoAmIRequest.TYPE, request, DeviceObject.MAX_APDU))));
    }

    void broadcastYouAre(YouAreRequest request) {
        outbox.sendToLocalNetwork(Frames.broadcast(false, new Apdu.UnconfirmedRequest(ServiceChoice.YOU_ARE,
                ServiceCodec.encode(YouAreRequest.TYPE, request, DeviceObject.MAX_APDU))));
    }

    private void drop(Kind kind, BACnetAddress peer, String detail) {
        stats.datagramsDropped.increment();
        diagnostics.emit(kind, peer, detail);
    }
}
