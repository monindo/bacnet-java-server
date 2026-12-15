package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.transport.Link;
import com.monindo.protocol.bacnet.tsm.Frames;
import java.io.IOException;
import java.util.function.Supplier;

/**
 * What the server sends: errors and NAKs go under a rate limit. Every datagram is counted.
 */
final class Outbox {

    private final Supplier<Link> link;
    private final Counters stats;
    private final Diagnostics diagnostics;
    private final RateLimiter errorLimiter;

    Outbox(Supplier<Link> link, Counters stats, Diagnostics diagnostics, RateLimiter errorLimiter) {
        this.link = link;
        this.stats = stats;
        this.diagnostics = diagnostics;
        this.errorLimiter = errorLimiter;
    }

    void send(BACnetAddress to, byte[] datagram) {
        Link t = link.get();
        if (t == null || to == null) {
            return;
        }
        try {
            t.send(datagram, to);
            stats.datagramsSent.increment();
        } catch (IOException e) {
            stats.networkErrors.increment();
            diagnostics.emit(Kind.NETWORK_ERROR, to, "send failed: " + e.getClass().getSimpleName());
        }
    }

    void sendToLocalNetwork(byte[] datagram) {
        Link t = link.get();
        if (t == null) {
            return;
        }
        try {
            t.broadcast(datagram);
            stats.datagramsSent.increment();
        } catch (IOException e) {
            stats.networkErrors.increment();
            diagnostics.emit(Kind.NETWORK_ERROR, null, "broadcast failed: " + e.getClass().getSimpleName());
        }
    }

    void sendLimited(byte[] datagram, BACnetAddress to) {
        if (!errorLimiter.tryAcquire()) {
            stats.datagramsDropped.increment();
            diagnostics.emit(Kind.RATE_LIMITED, to, "error reply rate limit");
            return;
        }
        send(to, datagram);
    }

    void reply(BACnetAddress to, Apdu apdu, boolean limited) {
        byte[] datagram = Frames.unicast(to, false, apdu);
        if (limited) {
            sendLimited(datagram, to);
        } else {
            send(to, datagram);
        }
    }
}
