package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * An AtomicWriteFile (stream access) received by a {@link BACnetServer} from the network: given to the
 * {@link FileWritePolicy} before it is executed, and to the file-write listener once it was committed. A write of
 * File_Size, which makes a file shorter, comes as a file write without data: {@code startPosition} is the new size.
 *
 * @param time          when the request was received
 * @param peer          the source address of the request (not authenticated on BACnet/IP: it can be forged)
 * @param file          the File object written
 * @param startPosition the position of the first octet: -1 appends; in what the listener receives, where the data
 *                      was actually written
 * @param data          the octets written
 * @param requester     the IP endpoint that sent the request, for the address policies: a local
 *                      BACnet/IP peer, or the original requester behind this device's gateway; {@code null} for
 *                      any other peer
 */
public record RemoteFileWrite(Instant time, BACnetAddress peer, ObjectIdentifier file, long startPosition,
                              BACnetValue.OctetString data, InetSocketAddress requester) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if {@code time}, {@code peer}, {@code file} or {@code data} is {@code null}
     */
    public RemoteFileWrite {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(data, "data");
    }

    /**
     * Makes the request, with the requester that the peer gives: the IP endpoint of a local BACnet/IP peer, none for
     * a routed peer.
     *
     * @param time          when the request was received
     * @param peer          the source address
     * @param file          the File object
     * @param startPosition the first octet written, or -1 to append
     * @param data          the octets
     */
    public RemoteFileWrite(Instant time, BACnetAddress peer, ObjectIdentifier file, long startPosition,
                           BACnetValue.OctetString data) {
        this(time, peer, file, startPosition, data, peer.isRemote() ? null : peer.socketAddress());
    }

    /**
     * The IP endpoint that sent the request (see {@code requester}).
     *
     * @return the endpoint, or empty
     */
    public Optional<InetSocketAddress> optionalRequester() {
        return Optional.ofNullable(requester);
    }
}
