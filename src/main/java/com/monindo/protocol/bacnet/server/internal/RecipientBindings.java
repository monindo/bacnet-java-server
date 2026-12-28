package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.DiscoveryCodec;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.network.Npdu;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Where the recipients are: the address of a device (Who-Is, I-Am) and the router of a remote network
 * (Who-Is-Router-To-Network, I-Am-Router-To-Network).
 *
 * <p>Nothing in these answers is authenticated. So an answer counts only for a device or a network that a
 * notification needs, and only while the server asks: when it has no address, when the address is old, or when the
 * recipient did not acknowledge. An announcement at any other time does not move the notifications to another host.
 * Thread-safe; it sends nothing while it holds its lock.
 */
final class RecipientBindings {

    private static final long REFRESH_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final long ASK_AGAIN_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** Entries nobody used for this time go. */
    private static final long FORGET_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final int QUESTIONS_PER_SECOND = 10;

    /** A device (its instance) or a network (its number). */
    private record Key(boolean device, long number) {
    }

    private static final class Entry {
        BACnetAddress address;
        long learned;
        long used;
        long asked;
        /** The server waits for an answer: the next one counts. */
        boolean asking = true;
        boolean everAsked;
    }

    private final Map<Key, Entry> entries = new HashMap<>();
    private final RecipientAddresses addresses;
    private final Outbox outbox;
    private final Diagnostics diagnostics;
    private final boolean everyNetwork;
    private final RateLimiter questions = new RateLimiter(QUESTIONS_PER_SECOND);

    /** @param everyNetwork Who-Is goes to every network: the local network of a virtual device is in the gateway */
    RecipientBindings(RecipientAddresses addresses, Outbox outbox, Diagnostics diagnostics, boolean everyNetwork) {
        this.addresses = addresses;
        this.outbox = outbox;
        this.diagnostics = diagnostics;
        this.everyNetwork = everyNetwork;
    }

    /** The address of a recipient that is not a broadcast, or {@code null} when it is not known yet: {@link #ask}. */
    BACnetAddress address(Recipient recipient, long now) {
        if (recipient instanceof Recipient.OfAddress a && addresses.isLocal(a.value())) {
            return addresses.local(a.value().macAddress().octets());
        }
        BACnetAddress found;
        synchronized (this) {
            Entry e = entries.computeIfAbsent(key(recipient), k -> new Entry());
            e.used = now;
            if (e.address != null && now - e.learned > REFRESH_NANOS) {
                e.asking = true; // the old address still serves meanwhile
            }
            found = e.address;
        }
        if (found == null || recipient instanceof Recipient.OfDevice) {
            return found;
        }
        Address a = ((Recipient.OfAddress) recipient).value();
        return BACnetAddress.remote(found, (int) a.networkNumber(), a.macAddress().octets());
    }

    private static Key key(Recipient recipient) {
        return recipient instanceof Recipient.OfDevice d ? new Key(true, d.value().instance())
                : new Key(false, ((Recipient.OfAddress) recipient).value().networkNumber());
    }

    /** Asks for the address of a recipient when the server waits for one, at most every two seconds. */
    void ask(Recipient recipient, long now) {
        if (recipient instanceof Recipient.OfAddress a && addresses.isLocal(a.value())) {
            return;
        }
        Key key = key(recipient);
        synchronized (this) {
            Entry e = entries.get(key);
            if (e == null || !e.asking || e.everAsked && now - e.asked < ASK_AGAIN_NANOS || !questions.tryAcquire()) {
                return;
            }
            e.asked = now;
            e.everAsked = true;
        }
        int number = (int) key.number();
        outbox.sendToLocalNetwork(key.device()
                ? Frames.broadcast(everyNetwork, new Apdu.UnconfirmedRequest(ServiceChoice.WHO_IS,
                        DiscoveryCodec.encodeWhoIs(number, number)))
                : Frames.networkMessage(Npdu.WHO_IS_ROUTER_TO_NETWORK,
                        new byte[] {(byte) (number >> 8), (byte) number}));
    }

    /** A confirmed notification was not acknowledged: the address may be wrong, so the next answer counts. */
    synchronized void doubt(Recipient recipient) {
        Entry e = entries.get(key(recipient));
        if (e != null) {
            e.asking = true;
        }
    }

    /** I-Am from the network. {@code true} when the server learned an address that it waited for. */
    boolean deviceAnnounced(BACnetAddress source, DiscoveryCodec.IAm iAm) {
        return learn(new Key(true, iAm.device().instance()), source, System.nanoTime());
    }

    /** I-Am-Router-To-Network. {@code true} when the server learned a router that it waited for. */
    boolean routerAnnounced(BACnetAddress router, List<Integer> networks) {
        boolean learned = false;
        if (!router.isRemote()) {
            for (int network : networks) {
                learned |= learn(new Key(false, network), router, System.nanoTime());
            }
        }
        return learned;
    }

    private boolean learn(Key key, BACnetAddress address, long now) {
        BACnetAddress before;
        synchronized (this) {
            Entry e = entries.get(key);
            if (e == null || !e.asking || !e.everAsked) {
                return false;
            }
            before = e.address;
            e.address = address;
            e.learned = now;
            e.asking = false;
        }
        if (before != null && !before.equals(address)) {
            diagnostics.emit(Kind.DEVICE_ADDRESS_CHANGED, address, (key.device() ? "recipient device " : "router of network ")
                    + key.number() + " was at " + before);
        }
        return true;
    }

    synchronized void sweep(long now) {
        entries.values().removeIf(e -> now - e.used > FORGET_NANOS);
    }

    /** For tests: how many devices and networks the server knows or looks for. */
    synchronized int size() {
        return entries.size();
    }
}
